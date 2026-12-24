/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.util.sas;

import com.cleanroommc.gradle.api.util.IO;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.signature.SignatureReader;
import org.objectweb.asm.signature.SignatureVisitor;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;

import net.minecraftforge.fml.relauncher.Side;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.zip.ZipFile;

/**
 * In-process, deterministic handling of legacy Forge {@code @SideOnly} metadata.
 */
public final class SideOnlyHandler {

    public static final String SIDE_ONLY_DESCRIPTOR = "Lnet/minecraftforge/fml/relauncher/SideOnly;";
    private static final String MANIFEST = "META-INF/MANIFEST.MF";

    private SideOnlyHandler() { }

    public static List<SasLine> readSas(Collection<Path> files) throws IOException {
        var sortedFiles = files.stream().map(Path::toAbsolutePath).sorted().toList();
        var result = new ArrayList<SasLine>();
        for (var file : sortedFiles) {
            if (!Files.isRegularFile(file)) {
                continue;
            }
            for (var raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                var parsed = parseLine(raw);
                if (parsed != null) {
                    result.add(parsed);
                }
            }
        }
        return result;
    }

    public static SasLine parseLine(String raw) {
        var generated = raw.startsWith("\t");
        var commentAt = raw.indexOf('#');
        var comment = commentAt < 0 ? "" : raw.substring(commentAt + 1).strip();
        var value = (commentAt < 0 ? raw : raw.substring(0, commentAt)).strip();
        if (value.isEmpty()) {
            return null;
        }

        var splitAt = firstWhitespace(value);
        var owner = (splitAt < 0 ? value : value.substring(0, splitAt)).replace('.', '/');
        var member = splitAt < 0 ? "" : value.substring(splitAt).strip();
        if (member.isEmpty()) {
            return new SasLine(new Target(TargetKind.CLASS, owner, "", ""), comment, generated);
        }

        var descriptorAt = member.indexOf('(');
        if (descriptorAt < 0) {
            if (member.chars().anyMatch(Character::isWhitespace)) {
                throw new IllegalArgumentException("Invalid SAS field target: " + raw);
            }
            return new SasLine(new Target(TargetKind.FIELD, owner, member, ""), comment, generated);
        }

        var name = member.substring(0, descriptorAt).strip();
        var descriptor = member.substring(descriptorAt).replace(" ", "").replace("\t", "");
        if (name.isEmpty()) {
            throw new IllegalArgumentException("Invalid SAS method target: " + raw);
        }
        try {
            Type.getMethodType(descriptor);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Invalid SAS method descriptor in: " + raw, exception);
        }
        return new SasLine(new Target(TargetKind.METHOD, owner, name, descriptor), comment, generated);
    }

    public static TransformResult applySas(Path input, Path output, Collection<Path> sasFiles) throws IOException {
        var targets = new HashSet<Target>();
        readSas(sasFiles).forEach(line -> targets.add(line.target()));
        return applySas(input, output, targets);
    }

    public static TransformResult applySas(Path input, Path output, Set<Target> targets) throws IOException {
        var entries = readArchive(input);
        var found = new HashSet<Target>();
        var annotationsRemoved = 0;

        for (var entry : entries.entrySet()) {
            if (!entry.getKey().endsWith(".class")) {
                continue;
            }
            var node = readClass(entry.getValue());
            var modified = false;
            var classTarget = new Target(TargetKind.CLASS, node.name, "", "");
            if (targets.contains(classTarget)
                    && removeSideOnly(node.visibleAnnotations, node.invisibleAnnotations) > 0) {
                found.add(classTarget);
                annotationsRemoved++;
                modified = true;
            }
            for (var field : node.fields) {
                var target = new Target(TargetKind.FIELD, node.name, field.name, "");
                if (targets.contains(target)
                        && removeSideOnly(field.visibleAnnotations, field.invisibleAnnotations) > 0) {
                    found.add(target);
                    annotationsRemoved++;
                    modified = true;
                }
            }
            for (var method : node.methods) {
                var target = new Target(TargetKind.METHOD, node.name, method.name, method.desc);
                if (targets.contains(target)
                        && removeSideOnly(method.visibleAnnotations, method.invisibleAnnotations) > 0) {
                    found.add(target);
                    annotationsRemoved++;
                    modified = true;
                }
            }
            if (modified) {
                entries.put(entry.getKey(), writeClass(node));
            }
        }

        var missing = new TreeSet<>(targets);
        missing.removeAll(found);
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("SAS targets did not resolve to legacy @SideOnly annotations:\n  "
                            + String.join("\n  ", missing.stream().map(Target::format).toList()));
        }

        writeArchive(output, entries);
        return new TransformResult(0, 0, 0, annotationsRemoved);
    }

    public static TransformResult strip(Path input, Path output, Side targetSide, boolean validateReferences)
            throws IOException {
        return strip(input, output, targetSide, validateReferences, Set.of());
    }

    public static TransformResult strip(Path input, Path output, Side targetSide, boolean validateReferences,
            Collection<String> validatedPrefixes) throws IOException {
        var entries = readArchive(input);
        var classes = new TreeMap<String, ClassNode>();
        for (var entry : entries.entrySet()) {
            if (entry.getKey().endsWith(".class")) {
                var node = readClass(entry.getValue());
                classes.put(node.name, node);
            }
        }
        var removedClasses = new HashSet<String>();
        for (var node : classes.values()) {
            var side = sideOf(node.visibleAnnotations, node.invisibleAnnotations);
            if (side != null && side != targetSide) {
                removedClasses.add(node.name);
            }
        }
        addInnerClassesOfRemoved(classes.keySet(), removedClasses);
        var unreferenced = unreachableInnerClasses(classes, removedClasses);
        var fieldsRemoved = 0;
        var methodsRemoved = 0;
        var annotationsRemoved = 0;
        var removedFields = new HashSet<MemberKey>();
        var removedMethods = new HashSet<MemberKey>();
        for (var node : classes.values()) {
            if (removedClasses.contains(node.name)) {
                continue;
            }
            annotationsRemoved += removeSideOnly(node.visibleAnnotations, node.invisibleAnnotations);
            var fieldIterator = node.fields.iterator();
            while (fieldIterator.hasNext()) {
                var field = fieldIterator.next();
                var side = sideOf(field.visibleAnnotations, field.invisibleAnnotations);
                if (side != null && side != targetSide) {
                    removedFields.add(new MemberKey(node.name, field.name, field.desc));
                    fieldIterator.remove();
                    fieldsRemoved++;
                } else {
                    annotationsRemoved += removeSideOnly(field.visibleAnnotations, field.invisibleAnnotations);
                }
            }
            var removedLambdaTargets = new ArrayDeque<MemberKey>();
            var retainedLambdaTargets = new HashSet<MemberKey>();
            var methodIterator = node.methods.iterator();
            while (methodIterator.hasNext()) {
                var method = methodIterator.next();
                var side = sideOf(method.visibleAnnotations, method.invisibleAnnotations);
                if (side != null && side != targetSide) {
                    removedMethods.add(new MemberKey(node.name, method.name, method.desc));
                    methodIterator.remove();
                    methodsRemoved++;
                    collectLambdaTargets(method, removedLambdaTargets::add);
                } else {
                    annotationsRemoved += removeSideOnly(method.visibleAnnotations, method.invisibleAnnotations);
                    collectLambdaTargets(method, retainedLambdaTargets::add);
                }
            }
            while (!removedLambdaTargets.isEmpty()) {
                var candidate = removedLambdaTargets.remove();
                if (!candidate.owner().equals(node.name) || retainedLambdaTargets.contains(candidate)) {
                    continue;
                }
                var lambda = findSyntheticMethod(node, candidate);
                if (lambda != null && node.methods.remove(lambda)) {
                    removedMethods.add(candidate);
                    methodsRemoved++;
                    collectLambdaTargets(lambda, removedLambdaTargets::add);
                }
            }
        }
        var orphaned = unreachableInnerClasses(classes, removedClasses);
        orphaned.removeAll(unreferenced);
        removedClasses.addAll(orphaned);
        addInnerClassesOfRemoved(classes.keySet(), removedClasses);

        for (var node : classes.values()) {
            var entryName = node.name + ".class";
            if (removedClasses.contains(node.name)) {
                entries.remove(entryName);
                continue;
            }
            node.innerClasses.removeIf(inner -> removedClasses.contains(inner.name));
            sanitizeNests(node, removedClasses);
            sanitizeSignatures(node, removedClasses);
            entries.put(entryName, writeClass(node));
        }

        if (validateReferences) {
            validateNoRemovedReferences(classes, removedClasses, removedFields, removedMethods, targetSide,
                    validatedPrefixes);
        }
        writeArchive(output, entries);
        return new TransformResult(removedClasses.size(), fieldsRemoved, methodsRemoved, annotationsRemoved);
    }

    private static Set<String> unreachableInnerClasses(Map<String, ClassNode> classes, Set<String> removedClasses) {
        var reachable = new HashSet<String>();
        var worklist = new ArrayDeque<String>();
        for (var name : classes.keySet()) {
            if (!removedClasses.contains(name) && name.indexOf('$') < 0) {
                worklist.add(name);
            }
        }
        var refs = new HashSet<String>();
        var collector = new ReferenceSink() {

            @Override
            public void onClass(String kind, String name) {
                refs.add(name);
            }

            @Override
            public void onField(String kind, String owner, String name, String descriptor) { }

            @Override
            public void onMethod(String kind, String owner, String name, String descriptor) { }

        };
        while (!worklist.isEmpty()) {
            var current = worklist.remove();
            if (removedClasses.contains(current) || !reachable.add(current)) {
                continue;
            }
            var node = classes.get(current);
            if (node == null) {
                continue;
            }
            refs.clear();
            visitTypeLike("superclass", node.superName, collector);
            for (var iface : node.interfaces) {
                visitTypeLike("interface", iface, collector);
            }
            for (var field : node.fields) {
                visitDescriptor(field.desc, collector);
            }
            for (var method : node.methods) {
                visitMethodRefs(method, collector);
            }
            for (var ref : refs) {
                if (classes.containsKey(ref) && !removedClasses.contains(ref) && !reachable.contains(ref)) {
                    worklist.add(ref);
                }
            }
        }
        var unreachable = new HashSet<String>();
        for (var name : classes.keySet()) {
            if (name.indexOf('$') >= 0 && !removedClasses.contains(name) && !reachable.contains(name)) {
                unreachable.add(name);
            }
        }
        return unreachable;
    }

    private static void addInnerClassesOfRemoved(Set<String> classNames, Set<String> removedClasses) {
        if (removedClasses.isEmpty()) {
            return;
        }
        for (var className : classNames) {
            if (removedClasses.contains(className)) {
                continue;
            }
            for (var sep = className.indexOf('$'); sep >= 0; sep = className.indexOf('$', sep + 1)) {
                if (removedClasses.contains(className.substring(0, sep))) {
                    removedClasses.add(className);
                    break;
                }
            }
        }
    }

    private static void sanitizeNests(ClassNode node, Set<String> removedClasses) {
        if (node.nestHostClass != null && removedClasses.contains(node.nestHostClass)) {
            node.nestHostClass = null;
        }
        if (node.nestMembers != null) {
            node.nestMembers.removeIf(removedClasses::contains);
            if (node.nestMembers.isEmpty()) {
                node.nestMembers = null;
            }
        }
        if (node.permittedSubclasses != null) {
            node.permittedSubclasses.removeIf(removedClasses::contains);
            if (node.permittedSubclasses.isEmpty()) {
                node.permittedSubclasses = null;
            }
        }
    }

    private static void visitMethodRefs(MethodNode method, ReferenceSink sink) {
        visitDescriptor(method.desc, sink);
        for (var type : method.exceptions) {
            visitTypeLike("exception", type, sink);
        }
        for (var block : method.tryCatchBlocks) {
            if (block.type != null) {
                sink.onClass("catch type", block.type);
            }
        }
        for (var instruction : method.instructions) {
            switch (instruction) {
                case TypeInsnNode type -> visitTypeLike("type", type.desc, sink);
                case FieldInsnNode field -> {
                    sink.onClass("field owner", field.owner);
                    visitDescriptor(field.desc, sink);
                    sink.onField("removed field", field.owner, field.name, field.desc);
                }
                case MethodInsnNode call -> {
                    sink.onClass("method owner", call.owner);
                    visitDescriptor(call.desc, sink);
                    sink.onMethod("removed method", call.owner, call.name, call.desc);
                }
                case InvokeDynamicInsnNode dynamic -> {
                    visitDescriptor(dynamic.desc, sink);
                    visitHandle(dynamic.bsm, sink);
                    for (var argument : dynamic.bsmArgs) {
                        visitConstant(argument, sink);
                    }
                }
                case LdcInsnNode ldc -> visitConstant(ldc.cst, sink);
                case MultiANewArrayInsnNode array -> visitDescriptor(array.desc, sink);
                case FrameNode frame -> {
                    visitFrame(frame.local, sink);
                    visitFrame(frame.stack, sink);
                }
                default -> { }
            }
        }
    }

    private static void visitFrame(List<Object> values, ReferenceSink sink) {
        if (values == null) {
            return;
        }
        for (var value : values) {
            if (value instanceof String name) {
                visitTypeLike("type", name, sink);
            }
        }
    }

    private static void visitConstant(Object value, ReferenceSink sink) {
        switch (value) {
            case Type type -> visitType(type, sink);
            case Handle handle -> visitHandle(handle, sink);
            case ConstantDynamic dynamic -> {
                visitDescriptor(dynamic.getDescriptor(), sink);
                visitHandle(dynamic.getBootstrapMethod(), sink);
                for (var index = 0; index < dynamic.getBootstrapMethodArgumentCount(); index++) {
                    visitConstant(dynamic.getBootstrapMethodArgument(index), sink);
                }
            }
            default -> { }
        }
    }

    private static void visitHandle(Handle handle, ReferenceSink sink) {
        sink.onClass("handle owner", handle.getOwner());
        visitDescriptor(handle.getDesc(), sink);
        if (handle.getTag() >= Opcodes.H_GETFIELD && handle.getTag() <= Opcodes.H_PUTSTATIC) {
            sink.onField("removed field handle", handle.getOwner(), handle.getName(), handle.getDesc());
        } else {
            sink.onMethod("removed method handle", handle.getOwner(), handle.getName(), handle.getDesc());
        }
    }

    private static void visitTypeLike(String kind, String value, ReferenceSink sink) {
        if (value == null) {
            return;
        }
        if (value.startsWith("[") || value.startsWith("L") || value.startsWith("(")) {
            visitDescriptor(value, sink);
        } else {
            sink.onClass(kind, value);
        }
    }

    private static void visitDescriptor(String descriptor, ReferenceSink sink) {
        if (descriptor == null || descriptor.isEmpty()) {
            return;
        }
        try {
            if (descriptor.charAt(0) == '(') {
                for (var type : Type.getArgumentTypes(descriptor)) {
                    visitType(type, sink);
                }
                visitType(Type.getReturnType(descriptor), sink);
            } else {
                visitType(Type.getType(descriptor), sink);
            }
        } catch (IllegalArgumentException ignored) {
            // Some bootstrap handles expose a non-descriptor name in which their owner will still be visited
        }
    }

    private static void visitType(Type type, ReferenceSink sink) {
        while (type.getSort() == Type.ARRAY) {
            type = type.getElementType();
        }
        if (type.getSort() == Type.OBJECT) {
            sink.onClass("descriptor", type.getInternalName());
        } else if (type.getSort() == Type.METHOD) {
            visitDescriptor(type.getDescriptor(), sink);
        }
    }

    private static void sanitizeSignatures(ClassNode node, Set<String> removedClasses) {
        if (signatureReferencesRemoved(node.signature, removedClasses)) {
            node.signature = null;
        }
        for (var field : node.fields) {
            if (signatureReferencesRemoved(field.signature, removedClasses)) {
                field.signature = null;
            }
        }
        for (var method : node.methods) {
            if (signatureReferencesRemoved(method.signature, removedClasses)) {
                method.signature = null;
            }
            if (method.localVariables != null) {
                for (var local : method.localVariables) {
                    if (signatureReferencesRemoved(local.signature, removedClasses)) {
                        local.signature = null;
                    }
                }
            }
        }
        if (node.recordComponents != null) {
            for (var component : node.recordComponents) {
                if (signatureReferencesRemoved(component.signature, removedClasses)) {
                    component.signature = null;
                }
            }
        }
    }

    private static boolean signatureReferencesRemoved(String signature, Set<String> removedClasses) {
        if (signature == null || removedClasses.isEmpty()) {
            return false;
        }
        var found = new boolean[1];
        try {
            new SignatureReader(signature).accept(new SignatureVisitor(Opcodes.ASM9) {

                @Override
                public void visitClassType(String name) {
                    if (removedClasses.contains(name)) {
                        found[0] = true;
                    }
                }

            });
        } catch (IllegalArgumentException ignored) {
            // Preserve malformed signatures, transform is responsible only for side pruning
        }
        return found[0];
    }

    private static void validateNoRemovedReferences(Map<String, ClassNode> classes, Set<String> removedClasses,
            Set<MemberKey> removedFields, Set<MemberKey> removedMethods, Side targetSide,
            Collection<String> validatedPrefixes) {
        var errors = new TreeSet<String>();
        for (var node : classes.values()) {
            if (removedClasses.contains(node.name) || !isValidated(node.name + ".class", validatedPrefixes)) {
                continue;
            }
            checkReference(node.name, "superclass", node.superName, removedClasses, errors);
            checkReference(node.name, "outer class", node.outerClass, removedClasses, errors);
            checkReference(node.name, "nest host", node.nestHostClass, removedClasses, errors);
            node.interfaces.forEach(type -> checkReference(node.name, "interface", type, removedClasses, errors));
            if (node.nestMembers != null) {
                node.nestMembers.forEach(type -> checkReference(node.name, "nest member", type, removedClasses,
                        errors));
            }
            if (node.permittedSubclasses != null) {
                node.permittedSubclasses.forEach(type -> checkReference(node.name, "permitted subclass", type,
                        removedClasses, errors));
            }
            for (var field : node.fields) {
                var location = node.name + "." + field.name;
                visitDescriptor(field.desc, validator(location, removedClasses, removedFields, removedMethods, errors));
            }
            for (var method : node.methods) {
                var location = node.name + "." + method.name + method.desc;
                visitMethodRefs(method, validator(location, removedClasses, removedFields, removedMethods, errors));
            }
        }
        if (!errors.isEmpty()) {
            var shown = errors.stream().limit(50).toList();
            var suffix = errors.size() > shown.size() ? "\n  ... and " + (errors.size() - shown.size()) + " more" : "";
            throw new IllegalStateException("Invalid " + targetSide.name().toLowerCase(Locale.ROOT)
                            + " jar: retained bytecode references classes removed by @SideOnly:\n  " + String.join(
                                    "\n  ", shown)
                            + suffix);
        }
    }

    private static ReferenceSink validator(String location, Set<String> removedClasses, Set<MemberKey> removedFields,
            Set<MemberKey> removedMethods, Set<String> errors) {
        return new ReferenceSink() {

            @Override
            public void onClass(String kind, String name) {
                checkReference(location, kind, name, removedClasses, errors);
            }

            @Override
            public void onField(String kind, String owner, String name, String descriptor) {
                if (removedFields.contains(new MemberKey(owner, name, descriptor))) {
                    errors.add(location + " -> " + kind + " " + owner + "." + name + descriptor);
                }
            }

            @Override
            public void onMethod(String kind, String owner, String name, String descriptor) {
                if (removedMethods.contains(new MemberKey(owner, name, descriptor))) {
                    errors.add(location + " -> " + kind + " " + owner + "." + name + descriptor);
                }
            }

        };
    }

    private static boolean isValidated(String entryName, Collection<String> validatedPrefixes) {
        if (validatedPrefixes.isEmpty()) {
            return true;
        }
        for (var prefix : validatedPrefixes) {
            if (entryName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static void checkReference(String location, String kind, String referenced, Set<String> removed,
            Set<String> errors) {
        if (referenced != null && removed.contains(referenced)) {
            errors.add(location + " -> " + kind + " " + referenced);
        }
    }

    private static MethodNode findSyntheticMethod(ClassNode owner, MemberKey key) {
        for (var method : owner.methods) {
            if ((method.access & Opcodes.ACC_SYNTHETIC) != 0
                    && method.name.equals(key.name())
                    && method.desc.equals(key.descriptor())) {
                return method;
            }
        }
        return null;
    }

    private static void collectLambdaTargets(MethodNode method, Consumer<MemberKey> consumer) {
        for (var instruction : method.instructions) {
            if (!(instruction instanceof InvokeDynamicInsnNode dynamic)) {
                continue;
            }
            var bootstrapOwner = dynamic.bsm.getOwner();
            var bootstrapName = dynamic.bsm.getName();
            if (!"java/lang/invoke/LambdaMetafactory".equals(bootstrapOwner)
                    || !("metafactory".equals(bootstrapName) || "altMetafactory".equals(bootstrapName))) {
                continue;
            }
            for (var argument : dynamic.bsmArgs) {
                if (argument instanceof Handle handle) {
                    consumer.accept(new MemberKey(handle.getOwner(), handle.getName(), handle.getDesc()));
                }
            }
        }
    }

    private static Side sideOf(List<AnnotationNode> visible, List<AnnotationNode> invisible) {
        return scanSideOnly(invisible, scanSideOnly(visible, null));
    }

    private static Side scanSideOnly(List<AnnotationNode> annotations, Side found) {
        if (annotations == null) {
            return found;
        }
        for (var annotation : annotations) {
            if (!SIDE_ONLY_DESCRIPTOR.equals(annotation.desc)) {
                continue;
            }
            var side = sideValue(annotation);
            if (found != null && found != side) {
                throw new IllegalArgumentException("Conflicting legacy @SideOnly annotations");
            }
            found = side;
        }
        return found;
    }

    private static Side sideValue(AnnotationNode annotation) {
        if (annotation.values != null) {
            for (var index = 0; index + 1 < annotation.values.size(); index += 2) {
                if (!"value".equals(annotation.values.get(index))) {
                    continue;
                }
                var value = annotation.values.get(index + 1);
                if (value instanceof String[] enumValue && enumValue.length == 2) {
                    return Side.valueOf(enumValue[1]);
                }
            }
        }
        throw new IllegalArgumentException("Legacy @SideOnly annotation has no valid side value");
    }

    private static int removeSideOnly(List<AnnotationNode> visible, List<AnnotationNode> invisible) {
        return removeSideOnly(visible) + removeSideOnly(invisible);
    }

    private static int removeSideOnly(List<AnnotationNode> annotations) {
        if (annotations == null) {
            return 0;
        }
        var before = annotations.size();
        annotations.removeIf(annotation -> SIDE_ONLY_DESCRIPTOR.equals(annotation.desc));
        return before - annotations.size();
    }

    private static ClassNode readClass(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        return node;
    }

    private static byte[] writeClass(ClassNode node) {
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static Map<String, byte[]> readArchive(Path input) throws IOException {
        var result = new TreeMap<String, byte[]>();
        try (var zip = new ZipFile(input.toFile())) {
            for (var entry : IO.sortedEntries(zip).entrySet()) {
                if (!signatureFile(entry.getKey())) {
                    result.put(entry.getKey(), IO.readEntry(zip, entry.getValue()));
                }
            }
        }
        return result;
    }

    private static void writeArchive(Path output, Map<String, byte[]> entries) throws IOException {
        var ordered = new LinkedHashMap<String, byte[]>();
        if (entries.containsKey(MANIFEST)) {
            ordered.put(MANIFEST, entries.get(MANIFEST));
        }
        entries.entrySet()
                .stream()
                .filter(entry -> !MANIFEST.equals(entry.getKey()))
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> ordered.put(entry.getKey(), entry.getValue()));
        IO.writeZip(output, outputStream -> {
            for (var entry : ordered.entrySet()) {
                IO.writeEntry(outputStream, entry.getKey(), entry.getValue());
            }
        });
    }

    private static boolean signatureFile(String name) {
        var upper = name.toUpperCase(Locale.ROOT);
        if (!upper.startsWith("META-INF/")) {
            return false;
        }
        var leaf = upper.substring("META-INF/".length());
        return leaf.endsWith(".SF")
                || leaf.endsWith(".RSA")
                || leaf.endsWith(".DSA")
                || leaf.endsWith(".EC")
                || leaf.startsWith("SIG-");
    }

    private static int firstWhitespace(String value) {
        for (var index = 0; index < value.length(); index++) {
            if (Character.isWhitespace(value.charAt(index))) {
                return index;
            }
        }
        return -1;
    }

    public enum TargetKind {

        CLASS,
        FIELD,
        METHOD

    }

    private interface ReferenceSink {

        void onClass(String kind, String name);

        void onField(String kind, String owner, String name, String descriptor);

        void onMethod(String kind, String owner, String name, String descriptor);

    }

    public record Target(TargetKind kind, String owner, String name, String descriptor) implements Comparable<Target> {

        private static final Comparator<Target> ORDER = Comparator
                .comparing(Target::owner)
                .thenComparing(Target::name)
                .thenComparing(Target::kind)
                .thenComparing(Target::descriptor);

        public Target {
            if (owner == null || owner.isBlank()) {
                throw new IllegalArgumentException("SAS target has no class name");
            }
            owner = owner.replace('.', '/');
            name = name == null ? "" : name;
            descriptor = descriptor == null ? "" : descriptor;
        }

        public String format() {
            return switch (this.kind) {
                case CLASS -> this.owner;
                case FIELD -> this.owner + " " + this.name;
                case METHOD -> this.owner + " " + this.name + this.descriptor;
            };
        }

        @Override
        public int compareTo(Target other) {
            return ORDER.compare(this, other);
        }

    }

    public record SasLine(Target target, String comment, boolean generated) { }

    public record TransformResult(int classesRemoved, int fieldsRemoved, int methodsRemoved, int annotationsRemoved) { }

    private record MemberKey(String owner, String name, String descriptor) { }

}
