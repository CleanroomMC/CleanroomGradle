/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.task.patch;

import com.cleanroommc.gradle.api.util.IO;
import com.cleanroommc.gradle.api.util.binpatch.BinDelta;
import com.cleanroommc.gradle.api.util.dist.MinecraftPackages;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputDirectory;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Creates one deterministic archive containing the client and server class deltas between two jars at the
 * same naming level. Each side's entries are written under its own prefix, which is what {@link ApplyBinPatches}
 * reads back.
 *
 * <p>Only the nests, a top-level class with its nested classes, that the sources change are shipped: the ones with a
 * source patch, the ones whose members differ from the vanilla jar of that side, and the ones that side does not
 * have yet. Every other vanilla class keeps its vanilla bytes, which is what mods targeting the vanilla or Forge
 * bytecode expect.</p>
 */
@CacheableTask
public abstract class GenerateBinPatches extends DefaultTask {

    private static Map<String, ZipEntry> indexClasses(ZipFile zip) throws IOException {
        var classes = IO.sortedEntries(zip);
        classes.keySet().removeIf(name -> !name.endsWith(".class"));
        return classes;
    }

    private static byte[] concatenate(byte[] first, byte[] second) {
        byte[] result = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }

    private static String nest(String entryName) {
        int dollar = entryName.indexOf('$', entryName.lastIndexOf('/') + 1);
        return entryName.substring(0, dollar < 0 ? entryName.length() - ".class".length() : dollar);
    }

    private static boolean anonymous(String entryName) {
        int dollar = entryName.lastIndexOf('$');
        return dollar >= 0 && Character.isDigit(entryName.charAt(dollar + 1));
    }

    /**
     * Recompiling adds default constructors and renumbers synthetic members.
     * Nothing outside the nest links to either.
     */
    private static Set<String> members(byte[] bytes) {
        var members = new HashSet<String>();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {

                    @Override
                    public FieldVisitor visitField(int access, String name, String descriptor, String signature,
                            Object value) {
                        if ((access & Opcodes.ACC_SYNTHETIC) == 0 && name.indexOf('$') < 0) {
                            members.add(name + ":" + descriptor);
                        }
                        return null;
                    }

                    @Override
                    public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                            String[] exceptions) {
                        if ((access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) == 0
                                && name.indexOf('$') < 0
                                && !name.equals("<clinit>")
                                && !(name.equals("<init>") && descriptor.equals("()V"))) {
                            members.add(name + descriptor);
                        }
                        return null;
                    }

                },
                ClassReader.SKIP_CODE);
        return members;
    }

    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getClientOriginalJar();

    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getClientModifiedJar();

    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getServerOriginalJar();

    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getServerModifiedJar();

    @Input
    public abstract Property<String> getClientPrefix();

    @Input
    public abstract Property<String> getServerPrefix();

    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getObfuscationMappings();

    @InputDirectory
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract DirectoryProperty getSourcePatches();

    @OutputFile
    public abstract RegularFileProperty getBinpatches();

    @TaskAction
    public void generate() {
        Path output = getBinpatches().getAsFile().get().toPath();
        Path mappings = getObfuscationMappings().getAsFile().get().toPath();
        try {
            var packages = MinecraftPackages.read(mappings);
            var patched = patchedClasses(mappings);
            var clientOriginal = getClientOriginalJar().getAsFile().get();
            var clientModified = getClientModifiedJar().getAsFile().get();
            var serverOriginal = getServerOriginalJar().getAsFile().get();
            var serverModified = getServerModifiedJar().getAsFile().get();
            IO.writeZip(output, archive -> {
                generateSide(archive, clientOriginal, clientModified, getClientPrefix().get(), packages, patched);
                generateSide(archive, serverOriginal, serverModified, getServerPrefix().get(), packages, patched);
            });
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to generate binpatches", e);
        }
    }

    private void generateSide(ZipOutputStream archive, File originalJar, File modifiedJar, String prefix,
            Set<String> packages, Set<String> patched) throws IOException {
        int changed = 0;
        int added = 0;
        try (var originalZip = new ZipFile(originalJar); var modifiedZip = new ZipFile(modifiedJar)) {
            var original = indexClasses(originalZip);
            var modified = indexClasses(modifiedZip);
            var vanillaNests = new HashSet<String>();
            original.keySet().forEach(name -> vanillaNests.add(nest(name)));
            var shipped = new HashSet<>(patched);
            for (var entry : modified.entrySet()) {
                String name = entry.getKey();
                String nest = nest(name);
                if (shipped.contains(nest)) {
                    continue;
                }
                var originalEntry = original.get(name);
                if (!vanillaNests.contains(nest)) {
                    // The side annotation stripper keeps some client classes on the server, which vanilla lacks
                    if (name.indexOf('/') < 0 || MinecraftPackages.contains(packages, name)) {
                        shipped.add(nest);
                    }
                } else if (!anonymous(name)
                        && (originalEntry == null
                                || !members(IO.readEntry(originalZip, originalEntry)).equals(members(IO.readEntry(
                                        modifiedZip, entry.getValue()))))) {
                    shipped.add(nest);
                }
            }
            for (var entry : modified.entrySet()) {
                String name = entry.getKey();
                if (!shipped.contains(nest(name))) {
                    continue;
                }
                byte[] revised = IO.readEntry(modifiedZip, entry.getValue());
                var originalEntry = original.get(name);
                if (originalEntry == null) {
                    IO.writeEntry(archive, prefix + name + ".add", revised);
                    added++;
                } else {
                    byte[] base = IO.readEntry(originalZip, originalEntry);
                    if (!Arrays.equals(base, revised)) {
                        IO.writeEntry(archive, prefix + name + ".binpatch", concatenate(IO.sha256(base),
                                        BinDelta.encode(base, revised)));
                        changed++;
                    }
                }
            }
            var removed = new TreeSet<String>();
            for (String name : original.keySet()) {
                if (!modified.containsKey(name) && shipped.contains(nest(name))) {
                    removed.add(name);
                }
            }
            IO.writeEntry(archive, prefix + "META-INF/binpatch-removed.txt", String.join("\n", removed)
                            .getBytes(StandardCharsets.UTF_8));
            getLogger().lifecycle("Binpatches {}: {} changed, {} added, {} removed", prefix, changed, added,
                    removed.size());
        }
    }

    /**
     * Maps the source patches to the classes they patch.
     *
     * @return the obfuscated internal names of the top-level classes with a source patch
     */
    private Set<String> patchedClasses(Path mappings) throws IOException {
        var root = getSourcePatches().getAsFile().get().toPath();
        var sourceNames = new HashSet<String>();
        try (var files = Files.walk(root)) {
            files.map(path -> root.relativize(path).toString().replace(File.separatorChar, '/'))
                    .filter(path -> path.endsWith(".java.patch"))
                    .forEach(path -> sourceNames.add(path.substring(0, path.length() - ".java.patch".length())));
        }
        var patched = new HashSet<String>();
        for (String line : Files.readAllLines(mappings, StandardCharsets.UTF_8)) {
            if (line.isEmpty() || Character.isWhitespace(line.charAt(0))) {
                continue;
            }
            String[] names = line.split(" ", 3);
            if (sourceNames.contains(names[1])) {
                patched.add(names[0]);
            }
        }
        return patched;
    }

}
