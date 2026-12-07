/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.deobf;

import com.cleanroommc.gradle.api.schema.UserdevConfig;
import com.cleanroommc.gradle.api.userdev.AccessTransformers;
import com.cleanroommc.gradle.api.userdev.JarInJar;
import com.cleanroommc.gradle.api.userdev.UserdevArchive;
import com.cleanroommc.gradle.api.util.Execs;
import com.cleanroommc.gradle.api.util.IO;

import org.gradle.api.InvalidUserDataException;
import org.gradle.api.artifacts.transform.CacheableTransform;
import org.gradle.api.artifacts.transform.InputArtifact;
import org.gradle.api.artifacts.transform.InputArtifactDependencies;
import org.gradle.api.artifacts.transform.TransformAction;
import org.gradle.api.artifacts.transform.TransformOutputs;
import org.gradle.api.artifacts.transform.TransformParameters;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.FileSystemLocation;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.CompileClasspath;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.process.ExecOperations;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;
import javax.inject.Inject;

/**
 * Renames a published SRG-named mod jar into this project's MCP names.
 */
@CacheableTransform
public abstract class DeobfuscateJar implements TransformAction<DeobfuscateJar.Parameters> {

    @InputArtifact
    @PathSensitive(PathSensitivity.NAME_ONLY)
    public abstract Provider<FileSystemLocation> getInputArtifact();

    /**
     * The mod's own resolved graph.
     * The renamer needs it to see the type hierarchy a mod inherits from its other dependencies.
     */
    @CompileClasspath
    @InputArtifactDependencies
    public abstract FileCollection getArtifactDependencies();

    @Override
    public void transform(TransformOutputs outputs) {
        var parameters = getParameters();
        var declared = parameters.getMappings().getFiles();
        var mappings = new ArrayList<>(declared.stream().filter(File::isFile).toList());
        var libraries = new ArrayList<>(parameters.getSrgLibraries().getFiles());
        for (var directory : parameters.getUserdevInputs()) {
            mappings.add(new File(directory, UserdevConfig.SRG2MCP));
        }
        if (declared.isEmpty() && mappings.isEmpty()) {
            throw new InvalidUserDataException("deobf() needs MCP mappings, which this project does not build. "
                            + "Declare a Cleanroom userdev dependency, or set cleanroom.mode to 'loader'.");
        }
        if (mappings.stream().noneMatch(File::isFile)) {
            throw new InvalidUserDataException("The MCP mappings have not been written yet: " + declared + ". "
                            + "Run './gradlew prepareDeobf' before importing or refreshing the project in an IDE.");
        }

        var input = getInputArtifact().get().getAsFile();
        var name = input.getName();
        var baseName = name.endsWith(".jar") ? name.substring(0, name.length() - 4) : name;
        var output = outputs.file(baseName + "-deobf.jar");

        getArtifactDependencies().forEach(libraries::add);
        Execs.rename(getExecOperations(), parameters.getRenamerClasspath(), input, mappings, output, libraries);
        accessTransform(output, mappings);
        if (parameters.getJarInJar().get()) {
            nested(input, outputs, baseName + "-deobf" + JarInJar.DEOBF_NESTED_SUFFIX + "/", mappings, libraries);
        }
    }

    @Inject
    protected abstract ExecOperations getExecOperations();

    /**
     * Dev runs pair nested jars with their mod by path, so they are transformed in place here rather than by
     * {@link AccessTransformJar}, which would move the mod away from them.
     */
    private void accessTransform(File jar, List<File> mappings) {
        var ats = getParameters().getAccessTransformers().getFiles();
        try {
            if (!AccessTransformers.targets(ats, jar)) {
                return;
            }
            var work = Files.createTempDirectory("deobf");
            try {
                var transformed = work.resolve("transformed.jar").toFile();
                UserdevArchive.accessTransform(getExecOperations(), getParameters().getAccessTransformerClasspath(),
                        jar, transformed, AccessTransformers.srgToMcp(ats, mappings, work), work.toFile());
                IO.move(transformed.toPath(), jar.toPath());
            } finally {
                IO.deleteDirectory(work);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to access transform " + jar, e);
        }
    }

    /**
     * Extracts the mod's nested jars beside it, so dev runs can hand them to Bedrock as nested sources of the mod.
     * Their metadata files are copied next to them without being outputs, which keeps them off the classpath.
     */
    private void nested(File input, TransformOutputs outputs, String directory, List<File> mappings,
            List<File> libraries) {
        try (var zip = new ZipFile(input)) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                var name = entry.getName();
                if (!name.startsWith(JarInJar.ROOT) || !name.endsWith(".jar")) {
                    continue;
                }
                var output = outputs.file(directory + name.substring(JarInJar.ROOT.length()));
                Files.createDirectories(output.getParentFile().toPath());
                var raw = Files.createTempFile("nested", ".jar");
                try {
                    try (var stream = zip.getInputStream(entry)) {
                        Files.copy(stream, raw, StandardCopyOption.REPLACE_EXISTING);
                    }
                    if (JarInJar.referencesGame(raw.toFile())) {
                        Execs.rename(getExecOperations(), getParameters().getRenamerClasspath(), raw.toFile(), mappings,
                                output, libraries);
                    } else {
                        Files.copy(raw, output.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.delete(raw);
                }
                accessTransform(output, mappings);
                var metadata = zip.getEntry(name + JarInJar.METADATA);
                if (metadata != null) {
                    try (var stream = zip.getInputStream(metadata)) {
                        Files.copy(stream, new File(output.getPath() + JarInJar.METADATA).toPath());
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to extract the nested jars of " + input, e);
        }
    }

    public interface Parameters extends TransformParameters {

        @InputFiles
        @PathSensitive(PathSensitivity.NONE)
        ConfigurableFileCollection getMappings();

        @InputFiles
        @CompileClasspath
        ConfigurableFileCollection getSrgLibraries();

        @InputFiles
        @PathSensitive(PathSensitivity.RELATIVE)
        ConfigurableFileCollection getUserdevInputs();

        @Classpath
        ConfigurableFileCollection getRenamerClasspath();

        /** Applied after renaming, with their SRG member names in MCP, to the jars that hold a class they target. */
        @InputFiles
        @PathSensitive(PathSensitivity.NONE)
        ConfigurableFileCollection getAccessTransformers();

        @Classpath
        ConfigurableFileCollection getAccessTransformerClasspath();

        /** JVM identity rather than its executable path, so cached entries stay relocatable. */
        @Input
        Property<Integer> getJavaLanguageVersion();

        @Input
        Property<String> getJavaVendor();

        @Input
        Property<Boolean> getJarInJar();

    }

}
