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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;

class StripHiddenFromUserdevTest {

    private static final String ANNOTATION = "HideFromUserdev";
    private static final String HIDE = "Lcom/example/" + ANNOTATION + ";";

    @TempDir Path directory;

    private static byte[] kept() {
        var node = new ClassNode();
        node.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "api/Kept", null, "java/lang/Object", null);
        node.fields.add(new FieldNode(Opcodes.ACC_PUBLIC, "open", "I", null, null));
        var secret = new FieldNode(Opcodes.ACC_PUBLIC, "secret", "I", null, null);
        secret.visitAnnotation(HIDE, false);
        node.fields.add(secret);
        node.methods.add(method("<init>", null, false, Opcodes.ALOAD, 0));
        node.methods.add(method("run", null, false, Opcodes.NOP, -1));
        node.methods.add(method("hook", HIDE, true, Opcodes.NOP, -1));
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static MethodNode method(String name, String annotation, boolean visible, int opcode, int local) {
        var method = new MethodNode(Opcodes.ACC_PUBLIC, name, "()V", null, null);
        if (annotation != null) {
            method.visitAnnotation(annotation, visible);
        }
        method.visitCode();
        if (local >= 0) {
            method.visitVarInsn(opcode, local);
            method.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        } else {
            method.visitInsn(opcode);
        }
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(1, 1);
        method.visitEnd();
        return method;
    }

    private static byte[] type(String name, String annotation, boolean visible) {
        var writer = new ClassWriter(0);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        if (annotation != null) {
            writer.visitAnnotation(annotation, visible).visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] type(String name, String signature, String superName, String... interfaces) {
        var writer = new ClassWriter(0);
        var flags = Opcodes.ACC_PUBLIC | (name.endsWith("Face") ? Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT : 0);
        writer.visit(Opcodes.V1_8, flags, name, signature, superName, interfaces);
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static List<String> names(File jar) throws IOException {
        try (var zip = new ZipFile(jar)) {
            return zip.stream().map(ZipEntry::getName).toList();
        }
    }

    private static ClassNode node(File jar, String entry) throws IOException {
        try (var zip = new ZipFile(jar)) {
            var node = new ClassNode();
            new ClassReader(IO.readEntry(zip, zip.getEntry(entry))).accept(node, 0);
            return node;
        }
    }

    @Test
    void stripsMarkedMembersClassesAndPackages() throws IOException {
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put("api/Kept.class", kept());
        entries.put("api/Hidden.class", type("api/Hidden", HIDE, false));
        entries.put("api/Hidden$Inner.class", type("api/Hidden$Inner", null, false));
        entries.put("api/Outer.class", type("api/Outer", null, false));
        entries.put("api/Outer$Secret.class", type("api/Outer$Secret", "Lzone/HideFromUserdev;", true));
        entries.put("api/Outer$Secret$Deep.class", type("api/Outer$Secret$Deep", null, false));
        entries.put("api/Outer$Open.class", type("api/Outer$Open", null, false));
        entries.put("api/Lookalike.class", type("api/Lookalike", "Lcom/example/NotHideFromUserdev;", false));
        entries.put("internal/package-info.class", type("internal/package-info", HIDE, false));
        entries.put("internal/Impl.class", type("internal/Impl", null, false));
        entries.put("internal/sub/More.class", type("internal/sub/More", null, false));
        entries.put("internal/data.txt", "kept".getBytes(StandardCharsets.UTF_8));
        entries.put("internalother/Thing.class", type("internalother/Thing", null, false));
        var input = jar("input.jar", entries);
        var output = this.directory.resolve("output.jar").toFile();

        assertThat(StripHiddenFromUserdev.strip(List.of(input), _ -> output, ANNOTATION)).isTrue();

        assertThat(names(output)).containsExactly("api/Kept.class", "api/Outer.class", "api/Outer$Open.class",
                "api/Lookalike.class", "internal/data.txt", "internalother/Thing.class");
        var stripped = node(output, "api/Kept.class");
        assertThat(stripped.fields).extracting(field -> field.name).containsExactly("open");
        assertThat(stripped.methods).extracting(method -> method.name).containsExactly("<init>", "run");
    }

    @Test
    void leavesAJarWithNothingHiddenAlone() throws IOException {
        var input = jar("input.jar", Map.of("api/Open.class", type("api/Open", null, false)));

        assertThat(StripHiddenFromUserdev.strip(List.of(input),
                _ -> {
                    throw new AssertionError("nothing hidden, yet an output was asked for");
                },
                ANNOTATION)).isFalse();
    }

    @Test
    void stripsSourcesTheSameWay() throws IOException {
        source("api/Kept.java",
                """
                package api;

                import com.example.HideFromUserdev;

                public class Kept {

                    public int open;

                    /** Hidden field. */
                    @HideFromUserdev
                    public int secret;

                    @com.example.HideFromUserdev public int first, second;

                    public void run() { }

                    /**
                     * Hidden hook.
                     */
                    @HideFromUserdev
                    public void hook() {
                        int local = 0;
                    }

                    @HideFromUserdev
                    public static class Secret {
                        public void inside() { }
                    }

                    /* kept comment */
                    @NotHideFromUserdev
                    public void lookalike() { }

                }
                """);
        source("api/Hidden.java", "package api;\n\n@HideFromUserdev\nclass Hidden { }\n");
        source("internal/package-info.java", "@HideFromUserdev\npackage internal;\n");
        source("internal/Impl.java", "package internal;\n\nclass Impl { }\n");
        source("internal/sub/More.java", "package internal.sub;\n\nclass More { }\n");
        source("internalother/Thing.java", "package internalother;\n\nclass Thing { }\n");

        var before = lineOf("api/Kept.java", "lookalike");

        StripHiddenFromUserdev.stripSources(this.directory, ANNOTATION);

        assertThat(lineOf("api/Kept.java", "lookalike")).as("the line debug info points at").isEqualTo(before);
        try (var files = Files.walk(this.directory)) {
            assertThat(files.filter(Files::isRegularFile)
                            .map(file -> this.directory
                                    .relativize(file)
                                    .toString())).containsExactlyInAnyOrder("api/Kept.java",
                    "internalother/Thing.java");
        }
        assertThat(Files.readString(this.directory.resolve("api/Kept.java")).replaceAll("\n{3,}", "\n\n")).isEqualTo("""
                                                                                                                     package api;

                                                                                                                     import com.example.HideFromUserdev;

                                                                                                                     public class Kept {

                                                                                                                         public int open;

                                                                                                                         public void run() { }

                                                                                                                         /* kept comment */
                                                                                                                         @NotHideFromUserdev
                                                                                                                         public void lookalike() { }

                                                                                                                     }
                                                                                                                     """);
    }

    @Test
    void movesKeptClassesOffHiddenOnesAndCarriesTypeArguments() throws IOException {
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put("old/package-info.class", type("old/package-info", HIDE, false));
        entries.put("old/Base.class", type("old/Base", null, "java/lang/Object", "api/Marker", "old/HiddenFace"));
        entries.put("old/HiddenFace.class", type("old/HiddenFace", null, "java/lang/Object", "api/OtherFace"));
        entries.put("old/Generic.class",
                type("old/Generic", "<T:Ljava/lang/Object;>Lold/Base;Lold/TypedFace<TT;>;", "old/Base",
                        "old/TypedFace"));
        entries.put("old/TypedFace.class",
                type("old/TypedFace", "<V:Ljava/lang/Object;>Ljava/lang/Object;Lapi/Holds<TV;>;", "java/lang/Object",
                        "api/Holds"));
        entries.put("api/Marker.class", type("api/Marker", null, false));
        entries.put("api/OtherFace.class", type("api/OtherFace", null, "java/lang/Object"));
        entries.put("api/Holds.class", type("api/Holds", null, false));
        entries.put("api/Child.class", type("api/Child", null, "old/Base"));
        entries.put("api/Grandchild.class", type("api/Grandchild", null, "api/Child"));
        entries.put("api/Deep.class",
                type("api/Deep", "<E:Ljava/lang/Object;>Lold/Generic<Ljava/util/List<TE;>;>;", "old/Generic"));
        var users = new ClassNode();
        users.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "api/Users", null, "old/Base", null);
        users.fields.add(new FieldNode(Opcodes.ACC_PUBLIC, "base", "Lold/Base;", null, null));
        users.fields.add(new FieldNode(Opcodes.ACC_PUBLIC, "list", "Ljava/util/List;", "Ljava/util/List<Lold/Base;>;",
                null));
        users.fields.add(new FieldNode(Opcodes.ACC_PUBLIC, "open", "I", null, null));
        users.visitAnnotation("Lold/Base;", true);
        users.visitAnnotation("Lapi/Marker;", true);
        var writer = new ClassWriter(0);
        users.accept(writer);
        entries.put("api/Users.class", writer.toByteArray());
        var input = jar("input.jar", entries);
        var output = this.directory.resolve("output.jar").toFile();

        assertThat(StripHiddenFromUserdev.strip(List.of(input), _ -> output, ANNOTATION)).isTrue();

        assertThat(names(output)).noneMatch(name -> name.startsWith("old/"));
        var child = node(output, "api/Child.class");
        assertThat(child.superName).isEqualTo("java/lang/Object");
        assertThat(child.interfaces).containsExactly("api/Marker", "api/OtherFace");
        assertThat(node(output, "api/Grandchild.class").superName).isEqualTo("api/Child");
        var deep = node(output, "api/Deep.class");
        assertThat(deep.superName).isEqualTo("java/lang/Object");
        assertThat(deep.interfaces).containsExactly("api/Holds", "api/Marker", "api/OtherFace");
        assertThat(deep.signature).isEqualTo("<E:Ljava/lang/Object;>Ljava/lang/Object;Lapi/Holds<Ljava/util/List<TE;>;>;Lapi/Marker;Lapi/OtherFace;");
        var stripped = node(output, "api/Users.class");
        assertThat(stripped.fields).extracting(field -> field.name).containsExactly("open");
        assertThat(stripped.visibleAnnotations)
                .extracting(annotation -> annotation.desc)
                .containsExactly("Lapi/Marker;");
    }

    @Test
    void movesKeptSourcesOffHiddenOnes() throws IOException {
        source("old/package-info.java", "@HideFromUserdev\npackage old;\n");
        source("old/Base.java", "package old;\n\npublic class Base implements api.Marker { }\n");
        source("old/Generic.java",
                "package old;\n\nimport api.Holds;\n\npublic class Generic<T> extends Base implements Holds<T> { }\n");
        source("api/Marker.java", "package api;\n\npublic interface Marker { }\n");
        source("api/Holds.java", "package api;\n\npublic interface Holds<V> { }\n");
        source("api/Child.java", "package api;\n\nimport old.Base;\n\npublic class Child extends Base { }\n");
        source("api/Deep.java",
                """
                package api;

                import java.util.List;
                import old.*;

                public class Deep<E> extends Generic<List<E>> implements Comparable<Deep<E>> {

                    public static class Nested extends old.Base { }

                }
                """);

        StripHiddenFromUserdev.stripSources(this.directory, ANNOTATION);

        try (var files = Files.walk(this.directory.resolve("old"))) {
            assertThat(files.filter(Files::isRegularFile)).isEmpty();
        }
        assertThat(Files.readString(
                this.directory.resolve("api/Child.java"))).isEqualTo("package api;\n\nimport old.Base;\n\n"
                        + "public class Child implements api.Marker { }\n");
        assertThat(Files.readString(this.directory.resolve("api/Deep.java"))).isEqualTo("""
                                                                                        package api;

                                                                                        import java.util.List;
                                                                                        import old.*;

                                                                                        public class Deep<E> implements Comparable<Deep<E>>, api.Holds<java.util.List<E>>, api.Marker {

                                                                                            public static class Nested implements api.Marker { }

                                                                                        }
                                                                                        """);
    }

    @Test
    void exposedSourcesStayInAHiddenPackage() throws IOException {
        source("old/package-info.java", "@HideFromUserdev\npackage old;\n");
        source("old/Side.java", "package old;\n\n@ExposeToUserdev\npublic enum Side { CLIENT }\n");
        source("old/Gone.java", "package old;\n\npublic class Gone { }\n");
        source("old/seen/package-info.java", "@ExposeToUserdev\npackage old.seen;\n");
        source("old/seen/Seen.java", "package old.seen;\n\npublic class Seen extends old.Gone { }\n");

        StripHiddenFromUserdev.stripSources(this.directory, ANNOTATION);

        assertThat(this.directory.resolve("old/Side.java")).exists();
        assertThat(this.directory.resolve("old/Gone.java")).doesNotExist();
        assertThat(this.directory.resolve("old/seen/Seen.java")).hasContent("package old.seen;\n\n"
                        + "public class Seen { }\n");
    }

    private int lineOf(String file, String text) throws IOException {
        var source = Files.readString(this.directory.resolve(file));
        return source.substring(0, source.indexOf(text)).split("\n", -1).length;
    }

    private void source(String name, String content) throws IOException {
        var file = this.directory.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private File jar(String name, Map<String, byte[]> entries) throws IOException {
        var file = this.directory.resolve(name).toFile();
        try (var out = IO.zipOut(file)) {
            for (var entry : entries.entrySet()) {
                IO.writeEntry(out, entry.getKey(), entry.getValue());
            }
        }
        return file;
    }

}
