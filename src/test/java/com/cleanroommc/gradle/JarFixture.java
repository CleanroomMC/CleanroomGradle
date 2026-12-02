/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

public final class JarFixture {

    /** Names {@code net/minecraft/Block#getName} in MCP, as {@code func_1_a} in SRG. */
    public static final String MCP_TO_SRG = "tsrg2 mcp srg\nnet/minecraft/Block net/minecraft/Block\n"
            + "\tgetName ()Ljava/lang/String; func_1_a\n";

    private JarFixture() { }

    public static byte[] jar(Map<String, byte[]> entries, Map<String, String> attributes) throws IOException {
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.forEach(manifest.getMainAttributes()::putValue);
        var buffer = new ByteArrayOutputStream();
        try (var out = new JarOutputStream(buffer, manifest)) {
            for (var entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return buffer.toByteArray();
    }

    public static byte[] classBytes(String name, String superName) {
        var writer = new ClassWriter(0);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name, null, superName, null);
        writer.visitEnd();
        return writer.toByteArray();
    }

    /**
     * A class whose only method makes one static call.
     *
     * @param name       the class's internal name
     * @param owner      the internal name of the class called
     * @param method     the name of the method called
     * @param descriptor the descriptor of the method called
     */
    public static byte[] calling(String name, String owner, String method, String descriptor) {
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        var visitor = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "()V", null, null);
        visitor.visitCode();
        visitor.visitMethodInsn(Opcodes.INVOKESTATIC, owner, method, descriptor, false);
        if (!descriptor.endsWith(")V")) {
            visitor.visitInsn(Opcodes.POP);
        }
        visitor.visitInsn(Opcodes.RETURN);
        visitor.visitMaxs(0, 0);
        visitor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

}
