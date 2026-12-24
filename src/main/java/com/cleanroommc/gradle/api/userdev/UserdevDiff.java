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

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * How the loader mods compile against differs from the one that runs, as text to review.
 *
 * @param problems what a mod would compile against and then break on
 */
public record UserdevDiff(String text, Set<String> problems) {

    private static final int VISIBLE = Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED;

    /**
     * Compares the loader with what is left of it once the hidden API is stripped.
     *
     * @param loader    the loader and Minecraft, in one jar
     * @param libraries what the loader compiles against
     */
    public static UserdevDiff of(File loader, Collection<File> libraries, String annotation) throws IOException {
        Map<String, byte[]> classes = new TreeMap<>();
        HiddenApi.read(loader, classes);
        Map<String, byte[]> library = new HashMap<>();
        for (var file : libraries) {
            if (file.exists()) {
                HiddenApi.read(file, library);
            }
        }
        return of(classes, library, annotation);
    }

    static UserdevDiff of(Map<String, byte[]> classes, Map<String, byte[]> libraries, String annotation) {
        var api = HiddenApi.of(classes, annotation);
        var stripper = new HiddenStripper(api, classes, libraries::get);
        Map<String, byte[]> changed = new TreeMap<>();
        for (var name : classes.keySet()) {
            var bytes = api.hides(name) ? null : stripper.strip(name);
            if (bytes != null) {
                changed.put(name, bytes);
            }
        }
        var text = new StringBuilder("""
                                     # What mods compile against, compared to what runs. Written by writeUserdevDiff.
                                     # - hidden, + visible in spite of its package, ~ visible with changes
                                     """);
        describeMarks(api, text);
        Map<String, ClassNode> after = new HashMap<>();
        Function<String, ClassNode> strippedLoad = name -> after.computeIfAbsent(name,
                each -> changed.containsKey(each)
                        ? HiddenApi.node(changed.get(each), ClassReader.SKIP_CODE)
                        : stripper.load(each));
        Set<String> problems = new TreeSet<>(stripper.problems());
        for (var mark : api.marks().entrySet()) {
            var name = mark.getKey();
            if (!mark.getValue().hides()
                    && name.lastIndexOf('$') > name.lastIndexOf('/')
                    && api.hides(name.substring(0, name.lastIndexOf('$')))) {
                problems.add(name + " is exposed inside a hidden class, so mods can't name it.");
            }
        }
        for (var entry : changed.entrySet()) {
            describe(api, stripper.load(entry.getKey()), strippedLoad.apply(entry.getKey()), text);
            if (stripper.leaks(entry.getValue())) {
                problems.add(entry.getKey() + " still names a hidden class.");
            }
        }
        for (var name : classes.keySet()) {
            if (!api.hides(name)) {
                verify(name, stripper::load, strippedLoad, problems);
            }
        }
        return new UserdevDiff(text.toString(), problems);
    }

    private static void describeMarks(HiddenApi api, StringBuilder text) {
        for (var entry : api.marks().entrySet()) {
            var name = entry.getKey();
            var mark = entry.getValue();
            text.append(mark.hides() ? "- " : "+ ")
                    .append(name.endsWith("/") ? dotted(name) + "*" : dotted(name))
                    .append(use(mark.replacement()))
                    .append('\n');
        }
    }

    private static void describe(HiddenApi api, ClassNode before, ClassNode after, StringBuilder text) {
        List<String> lines = new ArrayList<>();
        if (!Objects.equals(before.superName, after.superName)) {
            lines.add("extends " + dotted(after.superName) + ", was " + dotted(before.superName));
        }
        for (var type : after.interfaces) {
            if (!before.interfaces.contains(type)) {
                lines.add("+ implements " + dotted(type));
            }
        }
        for (var type : before.interfaces) {
            if (!after.interfaces.contains(type)) {
                lines.add("- implements " + dotted(type));
            }
        }
        if ((after.access & ~before.access & Opcodes.ACC_FINAL) != 0) {
            lines.add("final, every class it permits is hidden");
        }
        Map<String, FieldNode> fields = new LinkedHashMap<>();
        after.fields.forEach(field -> fields.put(field.name + field.desc, field));
        for (var field : before.fields) {
            if ((field.access & VISIBLE) != 0 && !fields.containsKey(field.name + field.desc)) {
                lines.add("- " + Type.getType(field.desc).getClassName() + " " + field.name + use(api.replacement(
                                        field.visibleAnnotations, field.invisibleAnnotations)));
            }
        }
        var methods = keys(after);
        for (var method : before.methods) {
            if ((method.access & VISIBLE) != 0
                    && (method.access & Opcodes.ACC_SYNTHETIC) == 0
                    && !methods.containsKey(HiddenStripper.key(method))) {
                lines.add("- " + describe(before, method) + use(api.replacement(method.visibleAnnotations,
                                        method.invisibleAnnotations)));
            }
        }
        var old = keys(before);
        for (var method : after.methods) {
            if (!old.containsKey(HiddenStripper.key(method))) {
                lines.add("+ " + describe(after, method));
            }
        }
        if (!lines.isEmpty()) {
            text.append("~ ").append(dotted(before.name)).append('\n');
            lines.forEach(line -> text.append("    ").append(line).append('\n'));
        }
    }

    private static String describe(ClassNode owner, MethodNode method) {
        var parameters = Arrays.stream(Type.getArgumentTypes(method.desc))
                .map(Type::getClassName)
                .collect(Collectors.joining(", ", "(", ")"));
        if (method.name.equals("<init>")) {
            return "new " + owner.name.substring(owner.name.lastIndexOf('/') + 1).replace('$', '.') + parameters;
        }
        return Type.getReturnType(method.desc).getClassName() + " " + method.name + parameters;
    }

    /**
     * Checks that a mod compiled against {@code name} links and loads at runtime.
     */
    private static void verify(String name, Function<String, ClassNode> runtime, Function<String, ClassNode> compile,
            Set<String> problems) {
        var after = compile.apply(name);
        var before = runtime.apply(name);
        if (after != before) {
            var real = hierarchy(before, runtime);
            for (var method : after.methods) {
                var key = HiddenStripper.key(method);
                var found = real.stream()
                        .flatMap(type -> type.methods.stream())
                        .filter(each -> HiddenStripper.key(each).equals(key))
                        .findFirst();
                if (found.isEmpty()
                        || ((found.get().access ^ method.access) & (Opcodes.ACC_STATIC | VISIBLE | Opcodes.ACC_PRIVATE))
                                != 0) {
                    problems.add(name + "." + key + " does not link at runtime.");
                }
            }
        }
        if (!HiddenStripper.extensible(before)) {
            return;
        }
        var asked = unimplemented(hierarchy(before, runtime));
        var seen = unimplemented(hierarchy(after, compile));
        for (var key : seen) {
            if (!asked.contains(key)) {
                problems.add(name + " misses " + key + " for the compiler, which it has at runtime.");
            }
        }
        for (var key : asked) {
            if (!seen.contains(key)) {
                problems.add(name + " leaves " + key + " abstract at runtime, and the compiler doesn't know.");
            }
        }
    }

    /**
     * The class and everything it extends, superclasses first.
     */
    private static List<ClassNode> hierarchy(ClassNode node, Function<String, ClassNode> load) {
        List<ClassNode> all = new ArrayList<>();
        for (var each = node; each != null; each = each.superName == null ? null : load.apply(each.superName)) {
            all.add(each);
        }
        Set<String> visited = new HashSet<>();
        for (var i = 0; i < all.size(); i++) {
            for (var type : all.get(i).interfaces) {
                var each = visited.add(type) ? load.apply(type) : null;
                if (each != null) {
                    all.add(each);
                }
            }
        }
        return all;
    }

    /**
     * The methods a class that extends this one has to implement, by name and parameter count. Bridges go by what they
     * bridge to, since the compiler never sees them.
     */
    private static Set<String> unimplemented(List<ClassNode> hierarchy) {
        Set<String> settled = new HashSet<>();
        Map<String, List<ClassNode>> open = new TreeMap<>();
        Set<String> unimplemented = new TreeSet<>();
        for (var type : hierarchy) {
            Map<String, Boolean> declared = new HashMap<>();
            for (var method : type.methods) {
                if (HiddenStripper.inherited(method)) {
                    declared.merge(method.name + "/" + Type.getArgumentTypes(method.desc).length,
                            (method.access & Opcodes.ACC_ABSTRACT) == 0, Boolean::logicalOr);
                }
            }
            declared.forEach((key, implemented) -> {
                if (settled.contains(key)) {
                    return;
                }
                if ((type.access & Opcodes.ACC_INTERFACE) == 0) {
                    // A superclass decides over any interface
                    settled.add(key);
                    if (!implemented) {
                        unimplemented.add(key);
                    }
                } else if (implemented) {
                    settled.add(key);
                    if (open.getOrDefault(key, List.of())
                            .stream()
                            .anyMatch(each -> each.interfaces.contains(type.name))) {
                        unimplemented.add(key);
                    }
                } else {
                    open.computeIfAbsent(key, _ -> new ArrayList<>()).add(type);
                }
            });
        }
        open.keySet().stream().filter(key -> !settled.contains(key)).forEach(unimplemented::add);
        return unimplemented;
    }

    private static Map<String, MethodNode> keys(ClassNode node) {
        Map<String, MethodNode> methods = new LinkedHashMap<>();
        node.methods.forEach(method -> methods.put(HiddenStripper.key(method), method));
        return methods;
    }

    private static String dotted(String name) {
        return name.replace('/', '.');
    }

    private static String use(String replacement) {
        return replacement.isEmpty() ? "" : ", use " + replacement;
    }

}
