/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.userdev;

import com.cleanroommc.gradle.api.util.IO;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipFile;

/**
 * Which of the loader's classes and members mods can't compile against. The hiding annotation and
 * {@link #EXPOSED_ANNOTATION} are matched by simple name in any package, and the mark nearest to a class decides:
 * its own, then its outer class's, then its package's, then the packages above.
 */
public final class HiddenApi {

    public static final String EXPOSED_ANNOTATION = "ExposeToUserdev";

    private static final String PACKAGE_INFO = "package-info";
    private static final String CLASS = ".class";

    private final Map<String, byte[]> classes;
    private final String annotation;
    /** By class name, or by package name with a trailing slash. */
    private final Map<String, Mark> marks = new TreeMap<>();
    private final Set<String> hidden = new TreeSet<>();
    private final boolean hidesMembers;

    private HiddenApi(Map<String, byte[]> classes, String annotation) {
        this.classes = classes;
        this.annotation = annotation;
        var members = false;
        for (var entry : classes.entrySet()) {
            var text = new String(entry.getValue(), StandardCharsets.ISO_8859_1);
            if (!text.contains(annotation + ";") && !text.contains(EXPOSED_ANNOTATION + ";")) {
                continue;
            }
            var node = node(entry.getValue(), ClassReader.SKIP_CODE);
            var mark = mark(node);
            if (mark != null) {
                marks.put(node.name.endsWith("/" + PACKAGE_INFO)
                                ? node.name.substring(0, node.name.length() - PACKAGE_INFO.length())
                                : node.name,
                        mark);
            }
            members |= node.fields
                            .stream()
                            .anyMatch(field -> marked(field.visibleAnnotations, field.invisibleAnnotations))
                    || node.methods
                            .stream()
                            .anyMatch(method -> marked(method.visibleAnnotations, method.invisibleAnnotations));
        }
        this.hidesMembers = members;
        if (marks.values().stream().anyMatch(Mark::hides)) {
            for (var name : classes.keySet()) {
                var mark = nearest(name);
                if (mark != null && mark.hides()) {
                    hidden.add(name);
                }
            }
        }
    }

    /**
     * Indexes what {@code annotation} hides in {@code classes}.
     *
     * @param classes every class of the loader and its Minecraft, by internal name
     */
    static HiddenApi of(Map<String, byte[]> classes, String annotation) {
        return new HiddenApi(classes, annotation);
    }

    /**
     * Adds the classes of a jar or a class directory to {@code into}, by internal name.
     */
    static void read(File archive, Map<String, byte[]> into) throws IOException {
        if (archive.isDirectory()) {
            var root = archive.toPath();
            try (var files = Files.walk(root)) {
                for (var file : files.filter(each -> each.toString().endsWith(CLASS)).toList()) {
                    into.put(name(root.relativize(file).toString().replace(File.separatorChar, '/')),
                            Files.readAllBytes(file));
                }
            }
            return;
        }
        try (var zip = new ZipFile(archive)) {
            for (var entry : Collections.list(zip.entries())) {
                if (entry.getName().endsWith(CLASS) && !entry.getName().startsWith("META-INF/")) {
                    into.put(name(entry.getName()), IO.readEntry(zip, entry));
                }
            }
        }
    }

    static ClassNode node(byte[] bytes, int options) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, options);
        return node;
    }

    static String name(String entry) {
        return entry.substring(0, entry.length() - CLASS.length());
    }

    private static String annotationName(AnnotationNode node) {
        var start = Math.max(node.desc.lastIndexOf('/'), 0);
        return node.desc.substring(start + 1, node.desc.length() - 1);
    }

    boolean isEmpty() {
        return hidden.isEmpty() && !hidesMembers;
    }

    boolean hides(String internalName) {
        return hidden.contains(internalName);
    }

    boolean owns(String internalName) {
        return classes.containsKey(internalName);
    }

    String annotation() {
        return annotation;
    }

    Map<String, Mark> marks() {
        return marks;
    }

    Set<String> hidden() {
        return hidden;
    }

    /**
     * Returns whether the hiding annotation is on a field or method with these annotations.
     */
    boolean marked(List<AnnotationNode> visible, List<AnnotationNode> invisible) {
        return find(visible, annotation) != null || find(invisible, annotation) != null;
    }

    /**
     * A loader class without its code, or null when the loader has none of this name.
     */
    ClassNode load(String internalName) {
        var bytes = classes.get(internalName);
        return bytes == null ? null : node(bytes, ClassReader.SKIP_CODE);
    }

    /**
     * Writes what {@link #of} needs to hide the same from other jars: the marks, the hidden classes and the visible
     * interfaces, all without code.
     */
    void writeIndex(File jar) throws IOException {
        try (var out = IO.zipOut(jar)) {
            for (var entry : classes.entrySet()) {
                var name = entry.getKey();
                var isInterface = (new ClassReader(entry.getValue()).getAccess() & Opcodes.ACC_INTERFACE) != 0;
                var marksPackage = name.endsWith("/" + PACKAGE_INFO)
                        && marks.containsKey(name.substring(0, name.length() - PACKAGE_INFO.length()));
                if (!isInterface
                        && !marksPackage
                        && !hidden.contains(name)
                        && !marks.containsKey(name)
                        && !descends(name)) {
                    continue;
                }
                var writer = new ClassWriter(0);
                new ClassReader(entry.getValue()).accept(writer, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
                IO.writeEntry(out, name + CLASS, writer.toByteArray());
            }
        }
    }

    /**
     * The replacement a marked field or method names, empty when it names none.
     */
    String replacement(List<AnnotationNode> visible, List<AnnotationNode> invisible) {
        var node = find(visible, annotation);
        node = node == null ? find(invisible, annotation) : node;
        return node == null ? "" : Mark.replacement(node);
    }

    private boolean descends(String name) {
        for (var bytes = classes.get(name); bytes != null;) {
            var reader = new ClassReader(bytes);
            if (reader.getSuperName() == null) {
                return false;
            }
            if (hides(reader.getSuperName()) || Arrays.stream(reader.getInterfaces()).anyMatch(this::hides)) {
                return true;
            }
            bytes = classes.get(reader.getSuperName());
        }
        return false;
    }

    private Mark nearest(String name) {
        for (var current = name;; current = current.substring(0, current.lastIndexOf('$'))) {
            var mark = marks.get(current);
            if (mark != null) {
                return mark;
            }
            if (current.lastIndexOf('$') <= current.lastIndexOf('/') + 1) {
                break;
            }
        }
        for (var slash = name.lastIndexOf('/'); slash > 0; slash = name.lastIndexOf('/', slash - 1)) {
            var mark = marks.get(name.substring(0, slash + 1));
            if (mark != null) {
                return mark;
            }
        }
        return null;
    }

    private Mark mark(ClassNode node) {
        var hides = find(node.visibleAnnotations, annotation);
        if (hides == null) {
            hides = find(node.invisibleAnnotations, annotation);
        }
        if (hides != null) {
            return new Mark(true, Mark.replacement(hides));
        }
        return find(node.visibleAnnotations, EXPOSED_ANNOTATION) != null
                || find(node.invisibleAnnotations, EXPOSED_ANNOTATION) != null
                ? new Mark(false, "")
                : null;
    }

    private AnnotationNode find(List<AnnotationNode> annotations, String simpleName) {
        if (annotations != null) {
            for (var node : annotations) {
                if (annotationName(node).equals(simpleName)) {
                    return node;
                }
            }
        }
        return null;
    }

    record Mark(boolean hides, String replacement) {

        static String replacement(AnnotationNode node) {
            if (node.values != null) {
                var index = node.values.indexOf("replacement");
                if (index >= 0) {
                    return (String) node.values.get(index + 1);
                }
            }
            return "";
        }

    }

}
