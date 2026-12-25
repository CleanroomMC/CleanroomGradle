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
import org.objectweb.asm.Type;
import org.objectweb.asm.signature.SignatureReader;
import org.objectweb.asm.signature.SignatureVisitor;
import org.objectweb.asm.signature.SignatureWriter;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/**
 * Rewrites visible classes so that nothing they declare names a hidden one, whether they are the loader's own or a
 * dependency's.
 * <p>
 * A class that extends a hidden one is moved onto its nearest visible ancestor, and takes over the visible
 * interfaces of the hidden types it loses, with their type arguments carried through. Members whose types name a
 * hidden class are removed, and so are annotations of hidden types. A method that a visible supertype still asks for,
 * but whose body sat on a hidden type, is declared on the class itself. It links at runtime, where the class still
 * inherits it.
 */
final class HiddenStripper {

    private static final Pattern TYPE_NAME = Pattern.compile("L([^;:]+);");
    private static final int INHERITED = Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE;
    private static final int VISIBLE = Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED;

    // String literals can look like class names. Only follow symbolic references.
    private static final int CONSTANT_CLASS = 7;
    private static final int CONSTANT_NAME_AND_TYPE = 12;

    private final HiddenApi api;
    private final Map<String, byte[]> own;
    private final Function<String, byte[]> libraries;
    private final Map<String, ClassNode> loaded = new HashMap<>();
    private final Map<String, ClassNode> visible = new HashMap<>();
    private final Map<String, Boolean> descends = new HashMap<>();
    private final Set<String> problems = new TreeSet<>();

    /**
     * Creates a stripper for one archive.
     *
     * @param own       every class of the archive being stripped, by internal name
     * @param libraries finds the bytes of classes outside the loader and the archive, or null for one it lacks
     */
    HiddenStripper(HiddenApi api, Map<String, byte[]> own, Function<String, byte[]> libraries) {
        this.api = api;
        this.own = own;
        this.libraries = libraries;
    }

    static String key(MethodNode method) {
        return method.name + method.desc;
    }

    static boolean inherited(MethodNode method) {
        return !is(method, INHERITED) && !method.name.startsWith("<");
    }

    /**
     * Copies an archive. A package that loses a class keeps a {@code package-info}, so its name still resolves where
     * the sources call the lost class.
     *
     * @param gone the packages to leave out whole
     */
    static void copy(File input, File output, Map<String, byte[]> stripped, Predicate<String> dropped, Set<String> gone)
            throws IOException {
        Set<String> lost = new TreeSet<>();
        try (var zip = new ZipFile(input); var out = IO.zipOut(output)) {
            for (var entry : Collections.list(zip.entries())) {
                if (entry.isDirectory()) {
                    continue;
                }
                var name = entry.getName().endsWith(".class") ? HiddenApi.name(entry.getName()) : null;
                if (name != null && gone.contains(packageOf(name))) {
                    continue;
                }
                if (name != null && dropped.test(name)) {
                    lost.add(packageOf(name) + "package-info");
                    continue;
                }
                var bytes = name == null ? null : stripped.get(name);
                IO.writeEntry(out, entry.getName(), bytes == null ? IO.readEntry(zip, entry) : bytes);
            }
            lost.removeIf(name -> zip.getEntry(name + ".class") != null && !dropped.test(name));
            for (var name : lost) {
                var writer = new ClassWriter(0);
                writer.visit(Opcodes.V1_8, Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT | Opcodes.ACC_SYNTHETIC, name,
                        null, "java/lang/Object", null);
                writer.visitSource("package-info.java", null);
                writer.visitEnd();
                IO.writeEntry(out, name + ".class", writer.toByteArray());
            }
        }
    }

    static List<String> parents(ClassNode node) {
        List<String> parents = new ArrayList<>(node.interfaces);
        if (node.superName != null) {
            parents.addFirst(node.superName);
        }
        return parents;
    }

    /**
     * Whether a mod can write a class that extends this one.
     */
    static boolean extensible(ClassNode node) {
        if ((node.access & Opcodes.ACC_PUBLIC) == 0
                || (node.access & (Opcodes.ACC_FINAL | Opcodes.ACC_ENUM | Opcodes.ACC_ANNOTATION)) != 0) {
            return false;
        }
        return (node.access & Opcodes.ACC_INTERFACE) != 0
                || node.methods.stream().anyMatch(method -> method.name.equals("<init>") && is(method, VISIBLE));
    }

    private static String packageOf(String name) {
        return name.substring(0, name.lastIndexOf('/') + 1);
    }

    /**
     * What each type parameter of {@code hidden} stands for in {@code reference}, a type signature naming it.
     *
     * @return null for a raw or wildcard reference, which leaves the copied types raw
     */
    private static Map<String, String> bindings(Heritage hidden, String reference) {
        var arguments = arguments(reference);
        if (arguments == null || arguments.size() != hidden.parameters().size()) {
            return null;
        }
        var bindings = new HashMap<String, String>();
        for (var i = 0; i < arguments.size(); i++) {
            bindings.put(hidden.parameters().get(i), arguments.get(i));
        }
        return bindings;
    }

    private static List<String> arguments(String reference) {
        List<SignatureWriter> arguments = new ArrayList<>();
        var wildcard = new boolean[1];
        new SignatureReader(reference).acceptType(new SignatureVisitor(Opcodes.ASM9) {

            @Override
            public SignatureVisitor visitTypeArgument(char kind) {
                wildcard[0] |= kind != INSTANCEOF;
                var writer = new SignatureWriter();
                arguments.add(writer);
                return writer;
            }

            @Override
            public void visitTypeArgument() {
                wildcard[0] = true;
            }

            @Override
            public void visitInnerClassType(String name) {
                arguments.clear();
                wildcard[0] = false;
            }

        });
        return wildcard[0] ? null : arguments.stream().map(SignatureWriter::toString).toList();
    }

    private static String substitute(String type, Map<String, String> bindings) {
        if (bindings == null) {
            return "L" + erasure(type) + ";";
        }
        if (bindings.isEmpty()) {
            return type;
        }
        var writer = new SignatureWriter();
        new SignatureReader(type).acceptType(new Substituting(writer, bindings));
        return writer.toString();
    }

    private static String erasure(String type) {
        var name = new StringBuilder();
        new SignatureReader(type).acceptType(new SignatureVisitor(Opcodes.ASM9) {

            @Override
            public void visitClassType(String outer) {
                name.append(outer);
            }

            @Override
            public void visitInnerClassType(String inner) {
                name.append('$').append(inner);
            }

            @Override
            public SignatureVisitor visitTypeArgument(char kind) {
                return new SignatureWriter();
            }

        });
        return name.toString();
    }

    private static boolean is(MethodNode method, int flag) {
        return (method.access & flag) != 0;
    }

    /**
     * The descriptor the compiler emits for a type signature written inside {@code scope}.
     */
    private static String erase(ClassNode scope, String type) {
        if (type.charAt(0) == '[') {
            return "[" + erase(scope, type.substring(1));
        }
        if (type.charAt(0) != 'T') {
            return type.charAt(0) == 'L' ? "L" + erasure(type) + ";" : type;
        }
        var bounds = new HashMap<String, String>();
        if (scope.signature != null) {
            new SignatureReader(scope.signature).accept(new SignatureVisitor(Opcodes.ASM9) {

                private String parameter;

                @Override
                public void visitFormalTypeParameter(String name) {
                    parameter = name;
                }

                @Override
                public SignatureVisitor visitClassBound() {
                    return bound();
                }

                @Override
                public SignatureVisitor visitInterfaceBound() {
                    return bound();
                }

                @Override
                public SignatureVisitor visitSuperclass() {
                    return new SignatureWriter();
                }

                @Override
                public SignatureVisitor visitInterface() {
                    return new SignatureWriter();
                }

                private SignatureVisitor bound() {
                    var name = parameter;
                    return new SignatureWriter() {

                        @Override
                        public void visitClassType(String type) {
                            super.visitClassType(type);
                            bounds.putIfAbsent(name, "L" + type + ";");
                        }

                        @Override
                        public void visitTypeVariable(String type) {
                            super.visitTypeVariable(type);
                            bounds.putIfAbsent(name, "T" + type + ";");
                        }

                        @Override
                        public SignatureVisitor visitTypeArgument(char wildcard) {
                            return new SignatureWriter();
                        }

                    };
                }

            });
        }
        var bound = bounds.get(type.substring(1, type.length() - 1));
        return bound == null ? "Ljava/lang/Object;" : erase(scope, bound);
    }

    /**
     * What this archive holds that mods would compile against wrongly, however it was stripped.
     */
    Set<String> problems() {
        return problems;
    }

    /**
     * The class as mods compile against it, or null when it stays as it is.
     */
    byte[] strip(String name) {
        var reader = new ClassReader(own.get(name));
        var loader = api.owns(name);
        if (!concerns(reader, loader) && !descends(name)) {
            return null;
        }
        var node = new ClassNode();
        reader.accept(node, 0);
        var changed = loader && removeMarked(node);
        changed |= detach(node);
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * Writes the archives the stripper's own classes came from. A package that lost every type is left out, unless a
     * class that stays names one of them.
     */
    void write(List<File> inputs, UnaryOperator<File> outputs) throws IOException {
        Map<String, byte[]> stripped = new HashMap<>();
        Set<String> gone = new HashSet<>();
        for (var name : api.hidden()) {
            gone.add(packageOf(name));
        }
        for (var name : own.keySet()) {
            if (!api.hides(name) && !name.endsWith("/package-info")) {
                gone.remove(packageOf(name));
            }
        }
        for (var entry : own.entrySet()) {
            var name = entry.getKey();
            if (api.hides(name)) {
                continue;
            }
            var bytes = strip(name);
            if (bytes != null) {
                stripped.put(name, bytes);
            }
            if (gone.isEmpty() || name.endsWith("/package-info")) {
                continue;
            }
            var reader = new ClassReader(bytes == null ? entry.getValue() : bytes);
            var buffer = new char[reader.getMaxStringLength()];
            for (var i = 1; i < reader.getItemCount() && !gone.isEmpty(); i++) {
                var item = reader.getItem(i);
                if (item == 0) {
                    continue;
                }
                switch (reader.readByte(item - 1)) {
                    case CONSTANT_CLASS -> {
                        var type = reader.readUTF8(item, buffer);
                        if (type.startsWith("[")) {
                            type = Type.getType(type).getElementType().getInternalName();
                        }
                        gone.remove(packageOf(type));
                    }
                    case CONSTANT_NAME_AND_TYPE -> {
                        var types = TYPE_NAME.matcher(reader.readUTF8(item + 2, buffer));
                        while (types.find()) {
                            gone.remove(packageOf(types.group(1)));
                        }
                    }
                    default -> { }
                }
            }
        }
        for (var input : inputs) {
            copy(input, outputs.apply(input), stripped, api::hides, gone);
        }
    }

    ClassNode load(String internalName) {
        return loaded.computeIfAbsent(internalName, name -> {
            var bytes = own.get(name);
            if (bytes == null) {
                var node = api.load(name);
                if (node != null) {
                    return node;
                }
                bytes = libraries.apply(name);
            }
            if (bytes == null && name.startsWith("java/")) {
                try (var stream = ClassLoader.getSystemResourceAsStream(name + ".class")) {
                    bytes = stream == null ? null : stream.readAllBytes();
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to read " + name, e);
                }
            }
            return bytes == null ? null : HiddenApi.node(bytes, ClassReader.SKIP_CODE);
        });
    }

    /**
     * Whether a stripped class still declares anything that names a hidden one.
     */
    boolean leaks(byte[] bytes) {
        var writer = new ClassWriter(0);
        new ClassReader(bytes).accept(writer, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
        return concerns(new ClassReader(writer.toByteArray()), false);
    }

    /**
     * The class without its code as mods see it, or null when it can't be found.
     */
    private ClassNode visible(String name) {
        var known = visible.get(name);
        if (known != null) {
            return known;
        }
        var node = load(name);
        if (node != null && descends(name)) {
            var stripped = new ClassNode();
            node.accept(stripped);
            if (api.owns(name)) {
                removeMarked(stripped);
            }
            detach(stripped);
            node = stripped;
        }
        if (node != null) {
            visible.put(name, node);
        }
        return node;
    }

    /**
     * Whether anything the class extends is hidden, however far up.
     */
    private boolean descends(String name) {
        var known = descends.get(name);
        if (known == null) {
            var node = load(name);
            known = node != null && parents(node).stream().anyMatch(each -> api.hides(each) || descends(each));
            descends.put(name, known);
        }
        return known;
    }

    /**
     * Whether the constant pool names a hidden class or the hiding annotation.
     */
    private boolean concerns(ClassReader reader, boolean loader) {
        for (var i = 1; i < reader.getItemCount(); i++) {
            var offset = reader.getItem(i);
            // The slot after a long or double has no item, and 1 is the tag of a CONSTANT_Utf8
            if (offset == 0 || reader.readByte(offset - 1) != 1) {
                continue;
            }
            var length = reader.readUnsignedShort(offset);
            var text = new String(reader.b, offset + 2, length, StandardCharsets.UTF_8);
            if (api.hides(text)
                    || text.indexOf(';') > 0 && (loader && text.endsWith(api.annotation() + ";") || names(text))) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@link #mentions}, for text that may be any string a class holds.
     */
    private boolean names(String text) {
        try {
            return mentions(text);
        } catch (StringIndexOutOfBoundsException _) {
            return false;
        }
    }

    private boolean names(MethodNode method) {
        return mentions(method.desc) || mentions(method.signature) || method.exceptions.stream().anyMatch(api::hides);
    }

    private boolean removeMarked(ClassNode node) {
        var removed = node.fields.removeIf(field -> {
            var marked = api.marked(field.visibleAnnotations, field.invisibleAnnotations);
            if (marked) {
                rejectVanilla(node, field.name);
            }
            return marked;
        });
        return removed
                | node.methods.removeIf(method -> {
                    var marked = api.marked(method.visibleAnnotations, method.invisibleAnnotations);
                    if (marked) {
                        rejectVanilla(node, method.name);
                        rejectAbstract(node, method);
                    }
                    return marked;
                });
    }

    private void rejectVanilla(ClassNode node, String member) {
        if (node.name.startsWith("net/minecraft/") && !node.name.startsWith("net/minecraft/launchwrapper/")) {
            problems.add(node.name + "." + member + " is a Minecraft member, which has another name at runtime. Hide "
                            + "its class instead.");
        }
    }

    private void rejectAbstract(ClassNode node, MethodNode method) {
        if (is(method, Opcodes.ACC_ABSTRACT) && extensible(node)) {
            problems.add(node.name + "." + key(method) + " is abstract. A mod that extends " + node.name
                            + " has to implement it, and can't see it.");
        }
    }

    private boolean detach(ClassNode node) {
        var changed = false;
        var ancestors = ancestors(node);
        if (node.superName != null && api.hides(node.superName) || node.interfaces.stream().anyMatch(api::hides)) {
            var heritage = Heritage.of(node);
            var interfaces = new ArrayList<String>();
            var parent = heritage.superclass();
            heritage.interfaces().forEach(type -> collect(type, Map.of(), interfaces));
            while (api.hides(erasure(parent))) {
                var hidden = Heritage.of(load(erasure(parent)));
                var bindings = bindings(hidden, parent);
                hidden.interfaces().forEach(type -> collect(type, bindings, interfaces));
                parent = substitute(hidden.superclass(), bindings);
            }
            node.superName = erasure(parent);
            node.interfaces = new ArrayList<>(interfaces.stream().map(HiddenStripper::erasure).distinct().toList());
            if (node.signature != null) {
                var signature = heritage.with(parent, interfaces.stream().distinct().toList());
                node.signature = mentions(signature) ? null : signature;
            }
            changed = true;
        }
        changed |= node.fields.removeIf(field -> mentions(field.desc) || mentions(field.signature));
        changed |= node.methods.removeIf(method -> {
            var names = names(method);
            if (names) {
                rejectAbstract(node, method);
            }
            return names;
        });
        changed |= copyDown(node, ancestors);
        changed |= dropHidden(node.visibleAnnotations) | dropHidden(node.invisibleAnnotations)
                | dropHidden(node.visibleTypeAnnotations) | dropHidden(node.invisibleTypeAnnotations);
        for (var field : node.fields) {
            changed |= dropHidden(field.visibleAnnotations) | dropHidden(field.invisibleAnnotations)
                    | dropHidden(field.visibleTypeAnnotations) | dropHidden(field.invisibleTypeAnnotations);
        }
        for (var method : node.methods) {
            changed |= dropHidden(method.visibleAnnotations) | dropHidden(method.invisibleAnnotations)
                    | dropHidden(method.visibleTypeAnnotations) | dropHidden(method.invisibleTypeAnnotations)
                    | dropHidden(method.visibleParameterAnnotations) | dropHidden(method.invisibleParameterAnnotations);
        }
        changed |= node.innerClasses.removeIf(inner -> api.hides(inner.name)
                || inner.outerName != null && api.hides(inner.outerName));
        if (node.nestMembers != null) {
            changed |= node.nestMembers.removeIf(api::hides);
        }
        if (node.recordComponents != null) {
            changed |= node.recordComponents.removeIf(each -> mentions(each.descriptor) || mentions(each.signature));
            for (var component : node.recordComponents) {
                changed |= dropHidden(component.visibleAnnotations) | dropHidden(component.invisibleAnnotations)
                        | dropHidden(component.visibleTypeAnnotations) | dropHidden(component.invisibleTypeAnnotations);
            }
        }
        if (node.permittedSubclasses != null && node.permittedSubclasses.removeIf(api::hides)) {
            changed = true;
            if (node.permittedSubclasses.isEmpty()) {
                // An empty list would leave the class open to everyone, which is the opposite of what it was
                if ((node.access & Opcodes.ACC_ABSTRACT) == 0) {
                    node.access |= Opcodes.ACC_FINAL;
                } else {
                    problems.add(node.name + " is sealed and abstract, and every class it permits is hidden.");
                }
            }
        }
        return changed;
    }

    /**
     * Declares on {@code node} the methods of hidden types that it no longer inherits and still has to have.
     */
    private boolean copyDown(ClassNode node, List<Ancestor> ancestors) {
        if (ancestors.stream().noneMatch(each -> api.hides(each.node().name))) {
            return false;
        }
        Set<String> declared = new LinkedHashSet<>();
        // Read off the whole class, since what it lost it still overrides
        load(node.name).methods.forEach(method -> declared.add(key(method)));
        Map<String, Found> found = new LinkedHashMap<>();
        for (var from : ancestors) {
            var isClass = (from.node().access & Opcodes.ACC_INTERFACE) == 0;
            for (var method : from.node().methods) {
                // An abstract method of a class stands before any default one
                if (inherited(method)
                        && !declared.contains(key(method))
                        && (isClass || !is(method, Opcodes.ACC_ABSTRACT))) {
                    found.putIfAbsent(key(method), new Found(from, method));
                }
            }
        }
        var visible = inherited(node);
        var extensible = extensible(load(node.name));
        var changed = false;
        for (var each : found.values()) {
            var from = each.from();
            var method = each.method();
            if (!api.hides(from.node().name) || is(method, Opcodes.ACC_ABSTRACT) || names(method)) {
                continue;
            }
            var asked = visible.get(key(method));
            var fixed = extensible
                    && is(method, Opcodes.ACC_FINAL)
                    && is(method, VISIBLE)
                    && !is(method, Opcodes.ACC_SYNTHETIC)
                    && (asked == null || !is(asked, Opcodes.ACC_FINAL));
            if (!fixed && (asked == null || !is(asked, Opcodes.ACC_ABSTRACT))) {
                continue;
            }
            var copy = copy(node, from, method);
            if (copy == null) {
                problems.add(node.name + "." + key(method) + " is only implemented by hidden " + from.node().name
                                + ", and its type there differs from the one mods would link against. Override it in "
                                + node.name + ".");
            } else if (declared.add(key(copy))) {
                node.methods.add(copy);
                changed = true;
            }
        }
        if (extensible && (node.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE)) != 0) {
            for (var from : ancestors) {
                for (var method : from.lost() ? from.node().methods : List.<MethodNode>of()) {
                    var key = key(method);
                    if (is(method, Opcodes.ACC_ABSTRACT)
                            && !declared.contains(key)
                            && !visible.containsKey(key)
                            && (!found.containsKey(key) || is(found.get(key).method(), Opcodes.ACC_ABSTRACT))) {
                        problems.add(node.name + " inherits abstract " + key + " from hidden " + from.node().name
                                        + ". A mod that extends " + node.name + " has to implement it, and can't see "
                                        + "it.");
                    }
                }
            }
        }
        return changed;
    }

    /**
     * Everything the unstripped class extends that can be found, the nearest first and superclasses ahead of
     * interfaces.
     */
    private List<Ancestor> ancestors(ClassNode node) {
        if (!descends(node.name)) {
            return List.of();
        }
        List<Ancestor> all = new ArrayList<>();
        List<Ancestor> ancestors = new ArrayList<>();
        for (var each = new Ancestor(node, Map.of(), true); each != null;) {
            all.add(each);
            each = each.node().superName == null ? null : ancestor(each, Heritage.of(each.node()).superclass());
        }
        ancestors.addAll(all.subList(1, all.size()));
        Set<String> visited = new LinkedHashSet<>();
        for (var i = 0; i < all.size(); i++) {
            var from = all.get(i);
            for (var type : Heritage.of(from.node()).interfaces()) {
                var each = visited.add(erasure(type)) ? ancestor(from, type) : null;
                if (each != null) {
                    all.add(each);
                    ancestors.add(each);
                }
            }
        }
        return ancestors;
    }

    private Ancestor ancestor(Ancestor from, String type) {
        var bound = substitute(type, from.bindings());
        var node = load(erasure(bound));
        return node == null
                ? null
                : new Ancestor(node, bindings(Heritage.of(node), bound), from.lost() && api.hides(node.name));
    }

    /**
     * What {@code node} inherits as mods see it, with an implementation ahead of a declaration.
     */
    private Map<String, MethodNode> inherited(ClassNode node) {
        Map<String, MethodNode> into = new LinkedHashMap<>();
        List<String> interfaces = new ArrayList<>(node.interfaces);
        for (var each = node; each.superName != null;) {
            each = visible(each.superName);
            if (each == null) {
                break;
            }
            add(each, into);
            interfaces.addAll(each.interfaces);
        }
        Set<String> visited = new LinkedHashSet<>();
        for (var i = 0; i < interfaces.size(); i++) {
            var each = visited.add(interfaces.get(i)) ? visible(interfaces.get(i)) : null;
            if (each != null) {
                add(each, into);
                interfaces.addAll(each.interfaces);
            }
        }
        return into;
    }

    private void add(ClassNode node, Map<String, MethodNode> into) {
        for (var method : node.methods) {
            // A class that doesn't descend from a hidden one is read as it is
            if (inherited(method)
                    && !names(method)
                    && !(api.owns(node.name) && api.marked(method.visibleAnnotations, method.invisibleAnnotations))) {
                into.merge(key(method), method, (old, next) -> is(old, Opcodes.ACC_ABSTRACT)
                                && !is(next, Opcodes.ACC_ABSTRACT)
                                ? next
                                : old);
            }
        }
    }

    /**
     * A declaration of {@code method} for {@code node}, or null when the compiler would link it by another descriptor.
     */
    private MethodNode copy(ClassNode node, Ancestor from, MethodNode method) {
        var source = method;
        if (is(method, Opcodes.ACC_BRIDGE)) {
            // The compiler ignores bridges, so the method behind it is what mods can call
            var parameters = Type.getArgumentTypes(method.desc).length;
            var behind = from.node()
                    .methods
                    .stream()
                    .filter(each -> each.name.equals(method.name)
                            && inherited(each)
                            && !is(each, Opcodes.ACC_BRIDGE)
                            && Type.getArgumentTypes(each.desc).length == parameters
                            && !names(each))
                    .toList();
            if (behind.size() != 1) {
                return null;
            }
            source = behind.getFirst();
        }
        var signature = source.signature;
        if (signature != null && !from.parameters().isEmpty()) {
            var writer = new SignatureWriter();
            var substituting = new Substituting(writer, from.bindings() == null ? Map.of() : from.bindings());
            new SignatureReader(signature).accept(substituting);
            for (var variable : substituting.used) {
                var binding = from.bindings() == null ? null : from.bindings().get(variable);
                if (binding == null || !erase(node, binding).equals(erase(from.node(), "T" + variable + ";"))) {
                    return null;
                }
            }
            signature = writer.toString();
        }
        if (mentions(signature)) {
            signature = null;
        }
        var copy = new MethodNode(source.access & ~(Opcodes.ACC_SYNCHRONIZED | Opcodes.ACC_NATIVE), source.name,
                source.desc, signature, source.exceptions.toArray(String[]::new));
        copy.parameters = source.parameters;
        copy.visibleAnnotations = source.visibleAnnotations;
        copy.invisibleAnnotations = source.invisibleAnnotations;
        copy.visibleTypeAnnotations = source.visibleTypeAnnotations;
        copy.invisibleTypeAnnotations = source.invisibleTypeAnnotations;
        copy.visibleParameterAnnotations = source.visibleParameterAnnotations;
        copy.invisibleParameterAnnotations = source.invisibleParameterAnnotations;
        copy.visibleAnnotableParameterCount = source.visibleAnnotableParameterCount;
        copy.invisibleAnnotableParameterCount = source.invisibleAnnotableParameterCount;
        copy.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
        copy.instructions.add(new InsnNode(Opcodes.ATHROW));
        copy.maxStack = 1;
        copy.maxLocals = Type.getArgumentsAndReturnSizes(source.desc) >> 2;
        return copy;
    }

    /**
     * Whether a descriptor or signature names a hidden class.
     */
    private boolean mentions(String type) {
        if (type == null) {
            return false;
        }
        var text = type;
        // Type arguments go first, from the inside out, so a class nested in a generic one reads as Outer.Inner
        for (var close = text.indexOf('>'); close >= 0; close = text.indexOf('>')) {
            var open = text.lastIndexOf('<', close);
            if (mentionsRaw(text.substring(open + 1, close))) {
                return true;
            }
            text = text.substring(0, open) + text.substring(close + 1);
        }
        return mentionsRaw(text);
    }

    private boolean mentionsRaw(String type) {
        var matcher = TYPE_NAME.matcher(type);
        while (matcher.find()) {
            if (api.hides(matcher.group(1).replace('.', '$'))) {
                return true;
            }
        }
        return false;
    }

    private boolean dropHidden(List<? extends AnnotationNode> annotations) {
        return annotations != null && annotations.removeIf(this::namesHidden);
    }

    private boolean dropHidden(List<AnnotationNode>[] parameters) {
        var changed = false;
        if (parameters != null) {
            for (var annotations : parameters) {
                changed |= dropHidden(annotations);
            }
        }
        return changed;
    }

    private boolean namesHidden(Object value) {
        return switch (value) {
            case AnnotationNode node ->
                    mentions(node.desc) || node.values != null && node.values.stream().anyMatch(this::namesHidden);
            case Type type -> mentions(type.getDescriptor());
            case String[] constant -> mentions(constant[0]);
            case Collection<?> values -> values.stream().anyMatch(this::namesHidden);
            case null, default -> false;
        };
    }

    /**
     * Adds {@code type} when it is visible, and otherwise the visible interfaces it extends.
     */
    private void collect(String type, Map<String, String> bindings, List<String> into) {
        var bound = substitute(type, bindings);
        if (!api.hides(erasure(bound))) {
            into.add(bound);
            return;
        }
        var hidden = Heritage.of(load(erasure(bound)));
        var inner = bindings(hidden, bound);
        hidden.interfaces().forEach(each -> collect(each, inner, into));
    }

    /**
     * A supertype of a class, as seen from that class.
     *
     * @param bindings what its type parameters stand for in the class that descends from it, null when unknown
     * @param lost     whether only hidden types stand between the two
     */
    private record Ancestor(ClassNode node, Map<String, String> bindings, boolean lost) {

        List<String> parameters() {
            return Heritage.of(node).parameters();
        }

    }

    private record Found(Ancestor from, MethodNode method) { }

    /**
     * Copies a type signature while replacing type variables by what they are bound to.
     */
    private static final class Substituting extends SignatureVisitor {

        private final SignatureVisitor out;
        private final Map<String, String> bindings;
        private final Set<String> declared = new HashSet<>();
        private final Set<String> used;

        Substituting(SignatureVisitor out, Map<String, String> bindings) {
            this(out, bindings, new TreeSet<>());
        }

        private Substituting(SignatureVisitor out, Map<String, String> bindings, Set<String> used) {
            super(Opcodes.ASM9);
            this.out = out;
            this.bindings = bindings;
            this.used = used;
        }

        @Override
        public void visitFormalTypeParameter(String name) {
            declared.add(name);
            out.visitFormalTypeParameter(name);
        }

        @Override
        public SignatureVisitor visitClassBound() {
            return inner(out.visitClassBound());
        }

        @Override
        public SignatureVisitor visitInterfaceBound() {
            return inner(out.visitInterfaceBound());
        }

        @Override
        public SignatureVisitor visitParameterType() {
            return inner(out.visitParameterType());
        }

        @Override
        public SignatureVisitor visitReturnType() {
            return inner(out.visitReturnType());
        }

        @Override
        public SignatureVisitor visitExceptionType() {
            return inner(out.visitExceptionType());
        }

        @Override
        public void visitBaseType(char descriptor) {
            out.visitBaseType(descriptor);
        }

        @Override
        public void visitTypeVariable(String name) {
            if (!declared.contains(name)) {
                used.add(name);
            }
            var bound = declared.contains(name) ? null : bindings.get(name);
            if (bound == null) {
                out.visitTypeVariable(name);
            } else {
                new SignatureReader(bound).acceptType(out);
            }
        }

        @Override
        public SignatureVisitor visitArrayType() {
            return inner(out.visitArrayType());
        }

        @Override
        public void visitClassType(String name) {
            out.visitClassType(name);
        }

        @Override
        public void visitInnerClassType(String name) {
            out.visitInnerClassType(name);
        }

        @Override
        public void visitTypeArgument() {
            out.visitTypeArgument();
        }

        @Override
        public SignatureVisitor visitTypeArgument(char wildcard) {
            return inner(out.visitTypeArgument(wildcard));
        }

        @Override
        public void visitEnd() {
            out.visitEnd();
        }

        private Substituting inner(SignatureVisitor visitor) {
            var inner = new Substituting(visitor, bindings, used);
            inner.declared.addAll(declared);
            return inner;
        }

    }

    /**
     * A class's type parameters, superclass and interfaces as type signatures, raw when it has no signature.
     *
     * @param formals the type parameter section as written, empty when there is none
     */
    private record Heritage(String formals, List<String> parameters, String superclass, List<String> interfaces) {

        static Heritage of(ClassNode node) {
            if (node.signature == null) {
                var superclass = node.superName == null ? "Ljava/lang/Object;" : "L" + node.superName + ";";
                return new Heritage("", List.of(), superclass,
                        node.interfaces.stream().map(type -> "L" + type + ";").toList());
            }
            List<String> parameters = new ArrayList<>();
            var superclass = new SignatureWriter();
            List<SignatureWriter> interfaces = new ArrayList<>();
            new SignatureReader(node.signature).accept(new SignatureVisitor(Opcodes.ASM9) {

                @Override
                public void visitFormalTypeParameter(String name) {
                    parameters.add(name);
                }

                @Override
                public SignatureVisitor visitSuperclass() {
                    return superclass;
                }

                @Override
                public SignatureVisitor visitInterface() {
                    var writer = new SignatureWriter();
                    interfaces.add(writer);
                    return writer;
                }

            });
            var superclassText = superclass.toString();
            var interfaceText = interfaces.stream().map(SignatureWriter::toString).toList();
            var formals = node.signature.substring(0, node.signature.length() - superclassText.length() - String.join(
                                    "", interfaceText)
                                    .length());
            return new Heritage(formals, parameters, superclassText, interfaceText);
        }

        String with(String superclass, List<String> interfaces) {
            return formals + superclass + String.join("", interfaces);
        }

    }

}
