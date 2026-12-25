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

// CHECKSTYLE:OFF
import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ModifiersTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;

// CHECKSTYLE:ON

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.lang.model.element.Element;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

/** Removes hidden declarations and rewrites references to hidden types in userdev sources. */
final class HiddenSourceStripper {

    private static final String PACKAGE_INFO = "package-info.java";
    private static final Pattern JAVA_LANG = Pattern.compile("(?<![.\\w])java[.]lang[.](?=\\p{Lu})");
    private static final Pattern IDENTIFIER = Pattern.compile("\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*");
    /** Where a {@code package-info} ends its comments. */
    private static final Pattern DECLARATION = Pattern.compile("(?m)^(?:@|package\\b)");

    private final Path root;
    private final String annotation;
    private final Trees trees;
    private final Types types;
    private final Elements elements;
    private final TypeMirror objectType;
    private final Set<Path> dropped = new HashSet<>();
    private final Map<Path, Map<String, String>> lost = new TreeMap<>();
    private final Map<TypeElement, HiddenApi.Mark> classes = new HashMap<>();

    private final TreePathScanner<Boolean, Void> references = new TreePathScanner<>() {

        @Override
        public Boolean visitMethod(MethodTree method, Void unused) {
            return Boolean.TRUE.equals(scan(method.getReturnType(), null))
                    || Boolean.TRUE.equals(scan(method.getParameters(), null))
                    || Boolean.TRUE.equals(scan(method.getThrows(), null))
                    || Boolean.TRUE.equals(scan(method.getTypeParameters(), null));
        }

        @Override
        public Boolean visitVariable(VariableTree field, Void unused) {
            return scan(field.getType(), null);
        }

        @Override
        public Boolean visitAnnotation(AnnotationTree tree, Void unused) {
            return false;
        }

        @Override
        public Boolean visitIdentifier(IdentifierTree tree, Void unused) {
            return hidden(reference(getCurrentPath()));
        }

        @Override
        public Boolean visitMemberSelect(MemberSelectTree tree, Void unused) {
            return hidden(reference(getCurrentPath()));
        }

        @Override
        public Boolean reduce(Boolean left, Boolean right) {
            return Boolean.TRUE.equals(left) || Boolean.TRUE.equals(right);
        }

    };

    private HiddenSourceStripper(Path root, String annotation, JavacTask task) {
        this.root = root;
        this.annotation = annotation;
        this.trees = Trees.instance(task);
        this.types = task.getTypes();
        this.elements = task.getElements();

        // The first element lookup makes javac enter member signatures without attributing method bodies.
        this.objectType = elements.getTypeElement("java.lang.Object").asType();
    }

    static void strip(Path root, String annotation, Iterable<File> libraries) throws IOException {
        root = root.toAbsolutePath().normalize();
        Map<Path, String> texts = new LinkedHashMap<>();
        try (var paths = Files.walk(root)) {
            for (var file : paths.filter(path -> path.toString().endsWith(".java")).toList()) {
                texts.put(file, Files.readString(file));
            }
        }
        if (texts.values()
                .stream()
                .noneMatch(text -> text.contains(annotation) || text.contains(HiddenApi.EXPOSED_ANNOTATION))) {
            return;
        }
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("Stripping hidden sources needs Gradle to run on a JDK, not a JRE.");
        }
        try (var fileManager = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            fileManager.setLocation(StandardLocation.CLASS_PATH, libraries);
            var task = (JavacTask) compiler.getTask(null, fileManager, _ -> { }, List.of("-proc:none"), null,
                    fileManager.getJavaFileObjectsFromPaths(texts.keySet()));
            var units = task.parse();
            new HiddenSourceStripper(root, annotation, task).strip(units, texts);
        }
    }

    /**
     * Lists the types a package lost in its {@code package-info}, which is created when there is none.
     */
    private static void describe(String pkg, Path directory, Map<String, String> lost) throws IOException {
        var list = new StringBuilder(" * Mods can't use these types of this package, though they exist while the game "
                        + "runs:\n * <ul>\n");
        lost.forEach((name, replacement) -> list.append(" * <li>")
                .append(name)
                .append(replacement.isEmpty() ? "" : ", use " + replacement)
                .append("</li>\n"));
        list.append(" * </ul>\n");
        var file = directory.resolve(PACKAGE_INFO);
        if (!Files.isRegularFile(file)) {
            Files.createDirectories(directory);
            Files.writeString(file, "/**\n" + list + " */\npackage " + pkg + ";\n");
            return;
        }
        var text = Files.readString(file);
        var matcher = DECLARATION.matcher(text);
        if (!matcher.find()) {
            return;
        }
        var before = text.substring(0, matcher.start()).stripTrailing();
        var comment = before.lastIndexOf("/*");
        if (before.endsWith("*/") && before.startsWith("/**", comment)) {
            before = before.substring(0, before.length() - 2).stripTrailing() + "\n * <p>\n" + list + " */\n";
        } else {
            before += (before.isEmpty() ? "" : "\n\n") + "/**\n" + list + " */\n";
        }
        Files.writeString(file, before + text.substring(matcher.start()));
    }

    private static boolean names(String text, String prefix, Set<String> types) {
        for (var at = text.indexOf(prefix); at != -1; at = text.indexOf(prefix, at + 1)) {
            if (at > 0 && (text.charAt(at - 1) == '.' || Character.isJavaIdentifierPart(text.charAt(at - 1)))) {
                continue;
            }
            var start = at + prefix.length();
            if (text.startsWith("*", start)) {
                return true;
            }
            var matcher = IDENTIFIER.matcher(text).region(start, text.length());
            if (matcher.lookingAt() && types.contains(matcher.group())) {
                return true;
            }
        }
        return false;
    }

    private static int lines(CharSequence text, int start, int end) {
        return (int) text.subSequence(start, end).chars().filter(c -> c == '\n').count();
    }

    private static String constant(Tree tree) {
        return switch (tree) {
            case LiteralTree literal -> String.valueOf(literal.getValue());
            case BinaryTree sum -> constant(sum.getLeftOperand()) + constant(sum.getRightOperand());
            default -> "";
        };
    }

    private static AnnotationTree find(Iterable<? extends AnnotationTree> annotations, String annotation) {
        for (var tree : annotations) {
            var type = tree.getAnnotationType().toString();
            if (type.equals(annotation) || type.endsWith("." + annotation)) {
                return tree;
            }
        }
        return null;
    }

    private void strip(Iterable<? extends CompilationUnitTree> units, Map<Path, String> texts) throws IOException {
        Map<Path, HiddenApi.Mark> packages = new HashMap<>();
        for (var unit : units) {
            var mark = mark(unit.getPackageAnnotations());
            if (mark != null) {
                packages.put(Path.of(unit.getSourceFile().toUri()).getParent(), mark);
            }
        }
        for (var unit : units) {
            var file = Path.of(unit.getSourceFile().toUri());
            var directory = file.getParent();
            while (!directory.equals(root) && !packages.containsKey(directory)) {
                directory = directory.getParent();
            }
            var mark = packages.get(directory);
            var text = texts.get(file);
            if (mark != null && mark.hides()) {
                dropped.add(file);
            }
            if (!file.endsWith(PACKAGE_INFO)
                    && (mark != null || text.contains(annotation) || text.contains(HiddenApi.EXPOSED_ANNOTATION))) {
                findMarks(new TreePath(unit), unit.getTypeDecls(), "", mark);
            }
        }

        for (var unit : units) {
            var file = Path.of(unit.getSourceFile().toUri());
            if (dropped.contains(file) || file.endsWith(PACKAGE_INFO)) {
                continue;
            }
            if (!unit.getTypeDecls().isEmpty()
                    && unit.getTypeDecls()
                            .stream()
                            .allMatch(type -> type instanceof ClassTree declared && hidden(declared.getModifiers()))) {
                dropped.add(file);
                continue;
            }
            var original = texts.get(file);
            var text = new Pruner(unit, original).prune();
            if (!original.contentEquals(text)) {
                Files.writeString(file, text);
                texts.put(file, text.toString());
            }
        }
        for (var file : dropped) {
            Files.delete(file);
            texts.remove(file);
        }
        texts.keySet().removeIf(file -> file.endsWith(PACKAGE_INFO));
        var kept = texts.keySet().stream().map(Path::getParent).collect(Collectors.toSet());
        for (var entry : lost.entrySet()) {
            var directory = entry.getKey();
            var pkg = dotted(directory);
            if (pkg.isEmpty()) {
                continue;
            }
            var prefix = pkg + ".";
            if (kept.contains(directory)
                    || texts.values().stream().anyMatch(text -> names(text, prefix, entry.getValue().keySet()))) {
                describe(pkg, directory, entry.getValue());
            } else {
                Files.deleteIfExists(directory.resolve(PACKAGE_INFO));
            }
        }
    }

    private String dotted(Path path) {
        return root.relativize(path).toString().replace(File.separatorChar, '.');
    }

    /**
     * What annotations say about hiding what they are on, or null when they say nothing about it.
     */
    private HiddenApi.Mark mark(Iterable<? extends AnnotationTree> annotations) {
        var hides = find(annotations, annotation);
        if (hides != null) {
            for (var argument : hides.getArguments()) {
                if (argument instanceof AssignmentTree assigned
                        && assigned.getVariable().toString().equals("replacement")) {
                    return new HiddenApi.Mark(true, constant(assigned.getExpression()));
                }
            }
            return new HiddenApi.Mark(true, "");
        }
        return find(annotations, HiddenApi.EXPOSED_ANNOTATION) == null ? null : new HiddenApi.Mark(false, "");
    }

    private boolean hidden(ModifiersTree modifiers) {
        return find(modifiers.getAnnotations(), annotation) != null;
    }

    private boolean hidden(Element element) {
        while (element instanceof TypeElement type) {
            var mark = classes.get(type);
            if (mark != null) {
                return mark.hides();
            }
            element = type.getEnclosingElement();
        }
        return false;
    }

    private boolean hidden(TypeMirror type) {
        return type instanceof DeclaredType declared && hidden(declared.asElement());
    }

    private void findMarks(TreePath parent, List<? extends Tree> declarations, String prefix, HiddenApi.Mark fallback) {
        for (var declaration : declarations) {
            if (!(declaration instanceof ClassTree tree)) {
                continue;
            }
            var path = new TreePath(parent, tree);
            var name = prefix + tree.getSimpleName();
            var mark = mark(tree.getModifiers().getAnnotations());
            if (mark == null) {
                mark = fallback;
            }
            if (mark != null) {
                var type = (TypeElement) trees.getElement(path);
                classes.put(type, mark);
                var file = Path.of(path.getCompilationUnit().getSourceFile().toUri());
                if (mark.hides() && !hidden(type.getEnclosingElement())) {
                    lost.computeIfAbsent(file.getParent(), _ -> new TreeMap<>()).put(name, mark.replacement());
                    if (file.endsWith(name + ".java")) {
                        dropped.add(file);
                    }
                } else if (!mark.hides() && file.endsWith(name + ".java")) {
                    dropped.remove(file);
                }
            }
            findMarks(path, tree.getMembers(), name + ".", null);
        }
    }

    private TypeMirror reference(TreePath path) {
        var type = trees.getTypeMirror(path);
        // Incomplete sources can reference a package-private class through a wildcard import.
        if (type instanceof DeclaredType error && type.getKind() == TypeKind.ERROR) {
            var name = error.asElement().getSimpleName();
            for (var imported : path.getCompilationUnit().getImports()) {
                if (!imported.isStatic()
                        && imported.getQualifiedIdentifier() instanceof MemberSelectTree target
                        && target.getIdentifier().contentEquals("*")) {
                    var element = elements.getTypeElement(target.getExpression() + "." + name);
                    if (hidden(element)) {
                        var arguments = error.getTypeArguments();
                        return arguments.size() == element.getTypeParameters().size()
                                ? types.getDeclaredType(element, arguments.toArray(TypeMirror[]::new))
                                : types.erasure(element.asType());
                    }
                }
            }
        }
        return type;
    }

    private String inherit(TypeMirror type, Map<String, String> interfaces, boolean direct) {
        var element = (TypeElement) types.asElement(type);
        TypeMirror superclass = null;
        for (var parent : types.directSupertypes(type)) {
            if (parent.getKind() == TypeKind.ERROR) {
                continue;
            }
            var name = (TypeElement) types.asElement(parent);
            if (!name.getKind().isInterface()) {
                superclass = parent;
            } else if (hidden(parent)) {
                inherit(parent, interfaces, false);
            } else {
                interfaces.putIfAbsent(name.getQualifiedName().toString(),
                        JAVA_LANG.matcher(parent.toString()).replaceAll(""));
            }
        }
        // javac can omit unresolved interfaces and erase arguments on unresolved superclasses.
        for (var each : element.getInterfaces()) {
            if (each.getKind() == TypeKind.ERROR) {
                interfaces.putIfAbsent(types.erasure(each).toString(), unresolved((DeclaredType) type, each, direct));
            }
        }
        if (element.getSuperclass().getKind() == TypeKind.ERROR) {
            return unresolved((DeclaredType) type, element.getSuperclass(), direct);
        }
        if (superclass == null || types.isSameType(superclass, objectType)) {
            return null;
        }
        if (hidden(superclass)) {
            return inherit(superclass, interfaces, false);
        }
        return JAVA_LANG.matcher(superclass.toString()).replaceAll("");
    }

    private String unresolved(DeclaredType owner, TypeMirror parent, boolean direct) {
        var parameters = ((TypeElement) owner.asElement()).getTypeParameters();
        var arguments = owner.getTypeArguments();
        if (arguments.size() != parameters.size()) {
            return ((DeclaredType) parent).asElement().toString();
        }
        Map<String, String> replacements = new HashMap<>();
        for (var i = 0; i < arguments.size(); i++) {
            var value = JAVA_LANG.matcher(arguments.get(i).toString()).replaceAll("");
            replacements.put(parameters.get(i).getSimpleName().toString(), direct ? value : value.replace(",", ", "));
        }
        return IDENTIFIER.matcher(parent.toString())
                .replaceAll(match -> Matcher.quoteReplacement(replacements.getOrDefault(match.group(), match.group())));
    }

    /**
     * A source change. A null replacement removes a declaration along with its javadoc.
     */
    private record Edit(long start, long end, String replacement) { }

    /** Visits declarations without descending into method bodies or field initializers. */
    private final class Pruner {

        private final SourcePositions positions;
        private final CompilationUnitTree unit;
        private final StringBuilder text;
        private final TreeMap<Long, Edit> edits = new TreeMap<>();

        Pruner(CompilationUnitTree unit, String text) {
            this.unit = unit;
            this.positions = trees.getSourcePositions();
            this.text = new StringBuilder(text);
        }

        StringBuilder prune() {
            var path = new TreePath(unit);
            for (var tree : unit.getTypeDecls()) {
                if (tree instanceof ClassTree declared) {
                    type(declared, new TreePath(path, declared));
                }
            }
            for (var edit : edits.descendingMap().values()) {
                var end = (int) edit.end();
                if (edit.replacement() != null) {
                    var lines = lines(text, (int) edit.start(), end) - lines(edit.replacement(), 0,
                                    edit.replacement().length());
                    text.replace((int) edit.start(), end, edit.replacement() + "\n".repeat(Math.max(lines, 0)));
                    continue;
                }
                var before = text.substring(0, (int) edit.start()).stripTrailing();
                var javadoc = before.lastIndexOf("/**");
                if (before.endsWith("*/") && javadoc != -1 && before.indexOf("*/", javadoc) == before.length() - 2) {
                    before = before.substring(0, javadoc).stripTrailing();
                }
                text.replace(before.length(), end, "\n".repeat(lines(text, before.length(), end)));
            }
            unit.getImports().forEach(this::dropUnused);
            return text;
        }

        /**
         * Removes the import of a hidden type that nothing else in the text names.
         */
        private void dropUnused(ImportTree tree) {
            var imported = tree.getQualifiedIdentifier().toString();
            var dot = imported.lastIndexOf('.');
            if (!hidden(elements.getTypeElement(tree.isStatic() ? imported.substring(0, dot) : imported))) {
                return;
            }
            var uses = Pattern.compile("\\b" + Pattern.quote(imported.substring(dot + 1)) + "\\b").matcher(text);
            if (uses.find() && !uses.find()) {
                var statement = Pattern.compile("import\\s+(?:static\\s+)?" + Pattern.quote(imported) + "\\s*;")
                        .matcher(text);
                if (statement.find()) {
                    text.delete(statement.start(), statement.end());
                }
            }
        }

        private void type(ClassTree tree, TreePath path) {
            if (hidden(tree.getModifiers())) {
                remove(tree);
                return;
            }
            var edit = heritage(tree, path);
            if (edit != null) {
                add(edit);
            }
            List<VariableTree> components = new ArrayList<>();
            for (var member : tree.getMembers()) {
                if (positions.getEndPosition(unit, member) < 0) {
                    continue;
                }
                switch (member) {
                    case ClassTree nested -> type(nested, new TreePath(path, nested));
                    case MethodTree method when hidden(method.getModifiers()) || names(path, method) -> remove(method);
                    case VariableTree field when tree.getKind() == Tree.Kind.RECORD
                            && !field.getModifiers().getFlags().contains(Modifier.STATIC) -> components.add(field);
                    case VariableTree field when hidden(field.getModifiers()) || names(path, field) -> remove(field);
                    default -> { }
                }
            }
            header(components, path);
        }

        private boolean names(TreePath path, Tree member) {
            return Boolean.TRUE.equals(references.scan(new TreePath(path, member), null));
        }

        /** Each removed component takes the comma on the side of the ones that stay. */
        private void header(List<VariableTree> components, TreePath path) {
            var kept = false;
            for (var i = 0; i < components.size(); i++) {
                var component = components.get(i);
                if (!hidden(component.getModifiers()) && !names(path, component)) {
                    kept = true;
                    continue;
                }
                var start = kept
                        ? positions.getEndPosition(unit, components.get(i - 1))
                        : positions.getStartPosition(unit, component);
                var end = kept || i + 1 == components.size()
                        ? positions.getEndPosition(unit, component)
                        : positions.getStartPosition(unit, components.get(i + 1));
                add(new Edit(start, end, null));
            }
        }

        /**
         * The heritage rewrite of a kept class that extends or implements a hidden type, or null when it needs none.
         */
        private Edit heritage(ClassTree tree, TreePath path) {
            var parent = tree.getExtendsClause();
            var interfaces = tree.getImplementsClause();
            var base = parent == null ? null : reference(new TreePath(path, parent));
            var changed = hidden(base);
            Map<String, String> kept = new LinkedHashMap<>();
            for (var each : interfaces) {
                var type = reference(new TreePath(path, each));
                if (hidden(type)) {
                    inherit(type, kept, true);
                    changed = true;
                } else {
                    kept.put(types.erasure(type).toString(), written(each));
                }
            }
            if (!changed) {
                return null;
            }
            String superclass = null;
            if (parent != null) {
                superclass = hidden(base) ? inherit(base, kept, true) : written(parent);
            }
            var interfaceKeyword = tree.getKind() == Tree.Kind.INTERFACE ? "extends" : "implements";
            var first = parent != null ? parent : interfaces.getFirst();
            var keyword = parent != null ? "extends" : interfaceKeyword;
            var start = text.lastIndexOf(keyword, (int) positions.getStartPosition(unit, first));
            var last = interfaces.isEmpty() ? parent : interfaces.getLast();
            var end = (int) positions.getEndPosition(unit, last);
            List<String> parts = new ArrayList<>();
            if (superclass != null) {
                parts.add("extends " + superclass);
            }
            if (!kept.isEmpty()) {
                parts.add(interfaceKeyword + " " + String.join(", ", kept.values()));
            }
            if (parts.isEmpty()) {
                while (start > 0 && Character.isWhitespace(text.charAt(start - 1))) {
                    start--;
                }
                return new Edit(start, end, "");
            }
            return new Edit(start, end, String.join(" ", parts));
        }

        private String written(Tree type) {
            return text.substring((int) positions.getStartPosition(unit, type), (int) positions.getEndPosition(unit,
                            type));
        }

        private void remove(Tree tree) {
            add(new Edit(positions.getStartPosition(unit, tree), positions.getEndPosition(unit, tree), null));
        }

        private void add(Edit edit) {
            // Field declarators share a start position. Keep the widest range.
            edits.merge(edit.start(), edit, (a, b) -> a.end() >= b.end() ? a : b);
        }

    }

}
