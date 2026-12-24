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

// The compiler tree API is exported by jdk.compiler, unlike the internals this rule targets
// CHECKSTYLE:OFF
import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ModifiersTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;

// CHECKSTYLE:ON

import org.gradle.api.artifacts.transform.CacheableTransform;
import org.gradle.api.artifacts.transform.InputArtifact;
import org.gradle.api.artifacts.transform.TransformAction;
import org.gradle.api.artifacts.transform.TransformOutputs;
import org.gradle.api.artifacts.transform.TransformParameters;
import org.gradle.api.file.FileSystemLocation;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Leaves out of the compile classpath whatever the loader hides, so mods can't compile against it while it still
 * exists at runtime. {@link HiddenApi} decides what is hidden and {@link HiddenStripper} rewrites the rest.
 * {@link #stripSources} applies the same rules to sources.
 */
@CacheableTransform
public abstract class StripHiddenFromUserdev implements TransformAction<StripHiddenFromUserdev.Parameters> {

    private static final String PACKAGE_INFO = "package-info";

    /**
     * Removes from the sources under {@code root}, in place, what {@link #strip} removes from their classes. A removed
     * declaration takes its javadoc with it, and a file left without a type is deleted.
     *
     * @param root       directory of {@code .java} files, laid out by package
     * @param annotation simple name of the annotation that hides what it marks
     */
    public static void stripSources(Path root, String annotation) throws IOException {
        List<Path> sources;
        try (var files = Files.walk(root)) {
            sources = files.filter(file -> file.toString().endsWith(".java")).toList();
        }
        Map<Path, String> texts = new HashMap<>();
        List<Path> marked = new ArrayList<>();
        for (var file : sources) {
            var text = Files.readString(file, StandardCharsets.UTF_8);
            texts.put(file, text);
            if (text.contains(annotation) || text.contains(HiddenApi.EXPOSED_ANNOTATION)) {
                marked.add(file);
            }
        }
        if (marked.isEmpty()) {
            return;
        }
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("Stripping hidden sources needs Gradle to run on a JDK, not a JRE.");
        }
        var hidden = new HiddenSources(root);
        try (var fileManager = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            for (var unit : parse(compiler, fileManager, marked).units()) {
                hidden.find(unit, annotation);
            }
            var names = hidden.simpleNames(sources);
            var heritage = names.isEmpty()
                    ? null
                    : Pattern.compile("\\b(?:extends|implements)\\b[^{;]*?\\b(?:" + String.join("|", names) + ")\\b");
            List<Path> parsed = new ArrayList<>();
            for (var file : sources) {
                if (marked.contains(file)
                        || hidden.contains(file)
                        || heritage != null && heritage.matcher(texts.get(file)).find()) {
                    parsed.add(file);
                }
            }
            var parse = parse(compiler, fileManager, parsed);
            var positions = Trees.instance(parse.task()).getSourcePositions();
            hidden.index(parse.units());
            for (var unit : parse.units()) {
                var file = Path.of(unit.getSourceFile().toUri());
                if (hidden.contains(file)) {
                    continue;
                }
                if (unit.getTypeDecls()
                        .stream()
                        .allMatch(type -> type instanceof ClassTree declared
                                && hidden(declared.getModifiers().getAnnotations(), annotation))) {
                    Files.delete(file);
                    continue;
                }
                var text = new StringBuilder(unit.getSourceFile().getCharContent(true));
                List<Edit> edits = new ArrayList<>();
                new TreeScanner<Void, Void>() {

                    @Override
                    public Void visitClass(ClassTree tree, Void unused) {
                        if (remove(tree, tree.getModifiers())) {
                            return null;
                        }
                        var edit = hidden.heritage(unit, tree, positions, text);
                        if (edit != null) {
                            edits.add(edit);
                        }
                        return super.visitClass(tree, unused);
                    }

                    @Override
                    public Void visitMethod(MethodTree tree, Void unused) {
                        return remove(tree, tree.getModifiers()) ? null : super.visitMethod(tree, unused);
                    }

                    @Override
                    public Void visitVariable(VariableTree tree, Void unused) {
                        return remove(tree, tree.getModifiers()) ? null : super.visitVariable(tree, unused);
                    }

                    private boolean remove(Tree tree, ModifiersTree modifiers) {
                        if (!hidden(modifiers.getAnnotations(), annotation)) {
                            return false;
                        }
                        edits.add(new Edit(positions.getStartPosition(unit, tree), positions.getEndPosition(unit, tree),
                                null));
                        return true;
                    }

                }.scan(unit, null);
                if (edits.isEmpty()) {
                    continue;
                }
                edits.sort(Comparator.comparingLong(Edit::start).thenComparingLong(Edit::end).reversed());
                var removedFrom = Long.MAX_VALUE;
                for (var edit : edits) {
                    // Every declarator of a field shares its modifiers, so the widest range covers the rest
                    if (edit.start() >= removedFrom) {
                        continue;
                    }
                    removedFrom = edit.start();
                    var end = (int) edit.end();
                    if (edit.replacement() != null) {
                        var lines = lines(text, (int) edit.start(), end) - lines(edit.replacement(), 0,
                                        edit.replacement().length());
                        text.replace((int) edit.start(), end, edit.replacement() + "\n".repeat(Math.max(lines, 0)));
                        continue;
                    }
                    var before = text.substring(0, (int) edit.start()).stripTrailing();
                    var javadoc = before.lastIndexOf("/**");
                    if (before.endsWith("*/")
                            && javadoc != -1
                            && before.indexOf("*/", javadoc) == before.length() - 2) {
                        before = before.substring(0, javadoc).stripTrailing();
                    }
                    text.replace(before.length(), end, "\n".repeat(lines(text, before.length(), end)));
                }
                Files.writeString(file, text, StandardCharsets.UTF_8);
            }
        }
        for (var file : sources) {
            if (hidden.contains(file)) {
                Files.deleteIfExists(file);
            }
        }
    }

    /**
     * Writes the archives without what they hide, asking for outputs only when something is hidden.
     *
     * @param inputs the loader's jars, which hide things from each other
     * @return whether anything was hidden
     */
    static boolean strip(List<File> inputs, UnaryOperator<File> outputs, String annotation) throws IOException {
        Map<String, byte[]> classes = new TreeMap<>();
        for (var input : inputs) {
            HiddenApi.read(input, classes);
        }
        var api = HiddenApi.of(classes, annotation);
        if (api.isEmpty()) {
            return false;
        }
        var stripper = new HiddenStripper(api, classes, _ -> null);
        for (var input : inputs) {
            stripper.write(input, outputs.apply(input));
        }
        return true;
    }

    private static int lines(CharSequence text, int start, int end) {
        return (int) text.subSequence(start, end).chars().filter(c -> c == '\n').count();
    }

    private static Parse parse(JavaCompiler compiler, StandardJavaFileManager fileManager, List<Path> files)
            throws IOException {
        var task = (JavacTask) compiler.getTask(null, fileManager, _ -> { }, List.of("-proc:none"), null,
                fileManager.getJavaFileObjectsFromPaths(files));
        List<CompilationUnitTree> units = new ArrayList<>();
        task.parse().forEach(units::add);
        return new Parse(task, units);
    }

    /**
     * Whether annotations hide what they are on, or null when they say nothing about it.
     */
    private static Boolean marked(Iterable<? extends AnnotationTree> annotations, String annotation) {
        if (hidden(annotations, annotation)) {
            return true;
        }
        return hidden(annotations, HiddenApi.EXPOSED_ANNOTATION) ? false : null;
    }

    private static boolean hidden(Iterable<? extends AnnotationTree> annotations, String annotation) {
        for (var tree : annotations) {
            var type = tree.getAnnotationType().toString();
            if (type.equals(annotation) || type.endsWith("." + annotation)) {
                return true;
            }
        }
        return false;
    }

    @InputArtifact
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract Provider<FileSystemLocation> getInputArtifact();

    @Override
    public void transform(TransformOutputs outputs) {
        var directory = getInputArtifact().get().getAsFile();
        var inputs = Stream.of(MaterializeUserdevClasses.MINECRAFT, MaterializeUserdevClasses.LOADER)
                .map(name -> new File(directory, name))
                .toList();
        try {
            // Nothing is hidden, so the jars are handed on as they are instead of being copied
            if (!strip(inputs, input -> outputs.file(input.getName()), getParameters().getAnnotation().get())) {
                inputs.forEach(outputs::file);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to strip hidden members from " + directory, e);
        }
    }

    public interface Parameters extends TransformParameters {

        @Input
        Property<String> getAnnotation();

    }

    private record Parse(JavacTask task, List<CompilationUnitTree> units) { }

    /**
     * A source change. A null replacement removes a declaration along with its javadoc.
     */
    private record Edit(long start, long end, String replacement) { }

    /**
     * What a source tree hides, and the heritage rewrite of kept classes that extend or implement it. Types are named
     * by their canonical names, and a name resolves only to a type whose source is in the tree.
     */
    private static final class HiddenSources {

        private static final Pattern NAME = Pattern.compile("[A-Za-z_$][\\w$]*(?:\\s*\\.\\s*[A-Za-z_$][\\w$]*)*");

        private final Path root;
        /** Whether each marked package or class is hidden, the nearest mark deciding. */
        private final Map<Path, Boolean> packages = new HashMap<>();
        private final Map<String, Boolean> classes = new HashMap<>();
        private final Map<Path, CompilationUnitTree> units = new HashMap<>();

        HiddenSources(Path root) {
            this.root = root;
        }

        private static String substitute(String text, Map<String, String> bindings) {
            if (bindings == null) {
                var generic = text.indexOf('<');
                return generic < 0 ? text : text.substring(0, generic).strip();
            }
            if (bindings.isEmpty()) {
                return text;
            }
            var matcher = Pattern.compile("\\b(?:" + String.join("|", bindings.keySet()) + ")\\b").matcher(text);
            var out = new StringBuilder();
            while (matcher.find()) {
                matcher.appendReplacement(out, Matcher.quoteReplacement(bindings.get(matcher.group())));
            }
            matcher.appendTail(out);
            return out.toString();
        }

        private static Map<String, String> bindings(ClassTree hidden, String reference) {
            var parameters = hidden.getTypeParameters()
                    .stream()
                    .map(parameter -> parameter.getName().toString())
                    .toList();
            var open = reference.indexOf('<');
            List<String> arguments = new ArrayList<>();
            if (open >= 0) {
                var depth = 0;
                var start = open + 1;
                for (var i = start; i < reference.length(); i++) {
                    var c = reference.charAt(i);
                    if (c == '<') {
                        depth++;
                    } else if (c == '>' && depth-- == 0 || c == ',' && depth == 0) {
                        arguments.add(reference.substring(start, i).strip());
                        start = i + 1;
                    }
                }
            }
            if (arguments.size() != parameters.size() || arguments.stream().anyMatch(each -> each.startsWith("?"))) {
                return null;
            }
            var bindings = new HashMap<String, String>();
            for (var i = 0; i < parameters.size(); i++) {
                bindings.put(parameters.get(i), arguments.get(i));
            }
            return bindings;
        }

        private static String erasure(String type) {
            var generic = type.indexOf('<');
            return (generic < 0 ? type : type.substring(0, generic)).replaceAll("\\s", "");
        }

        void find(CompilationUnitTree unit, String annotation) {
            var file = Path.of(unit.getSourceFile().toUri());
            if (file.getFileName().toString().equals(PACKAGE_INFO + ".java")) {
                var hides = marked(unit.getPackageAnnotations(), annotation);
                if (hides != null) {
                    packages.put(file.getParent(), hides);
                }
                return;
            }
            var prefix = unit.getPackageName() == null ? "" : unit.getPackageName() + ".";
            new TreeScanner<Void, String>() {

                @Override
                public Void visitClass(ClassTree tree, String outer) {
                    var name = outer + tree.getSimpleName();
                    var hides = marked(tree.getModifiers().getAnnotations(), annotation);
                    if (hides != null) {
                        classes.put(name, hides);
                    }
                    return super.visitClass(tree, name + ".");
                }

            }.scan(unit, prefix);
        }

        /**
         * The simple names a heritage clause could use to reach a hidden type.
         */
        Set<String> simpleNames(List<Path> sources) {
            Set<String> names = new HashSet<>();
            for (var file : sources) {
                if (contains(file)) {
                    var name = file.getFileName().toString();
                    names.add(name.substring(0, name.length() - ".java".length()));
                }
            }
            classes.forEach((name, hides) -> {
                if (hides) {
                    names.add(name.substring(name.lastIndexOf('.') + 1));
                }
            });
            names.remove(PACKAGE_INFO);
            return names;
        }

        /**
         * Whether the top-level type a file is named after is hidden.
         */
        boolean contains(Path file) {
            var path = root.relativize(file).toString();
            return hiddenType(path.substring(0, path.length() - ".java".length()).replace(File.separatorChar, '.'));
        }

        void index(List<CompilationUnitTree> parsed) {
            parsed.forEach(unit -> units.put(Path.of(unit.getSourceFile().toUri()), unit));
        }

        /**
         * The heritage rewrite of a kept class that extends or implements a hidden type, or null when it needs none.
         */
        Edit heritage(CompilationUnitTree unit, ClassTree tree, SourcePositions positions, CharSequence text) {
            var parent = tree.getExtendsClause();
            var interfaces = tree.getImplementsClause();
            var parentName = parent == null ? null : resolve(erasure(parent.toString()), unit);
            var hiddenParent = parentName != null && hiddenType(parentName);
            var hiddenInterface = interfaces.stream().anyMatch(each -> {
                var name = resolve(erasure(each.toString()), unit);
                return name != null && hiddenType(name);
            });
            if (!hiddenParent && !hiddenInterface) {
                return null;
            }
            List<String> kept = new ArrayList<>();
            for (var each : interfaces) {
                var written = text.subSequence((int) positions.getStartPosition(unit, each),
                        (int) positions.getEndPosition(unit, each))
                        .toString();
                var name = resolve(erasure(written), unit);
                if (name != null && hiddenType(name)) {
                    collect(qualify(written, unit), kept);
                } else {
                    kept.add(written);
                }
            }
            String superclass = null;
            if (parent != null) {
                superclass = text.subSequence((int) positions.getStartPosition(unit, parent),
                        (int) positions.getEndPosition(unit, parent))
                        .toString();
            }
            if (hiddenParent) {
                var type = qualify(superclass, unit);
                while (type != null && hiddenType(erasure(type))) {
                    var hidden = tree(erasure(type));
                    if (hidden == null) {
                        type = null;
                        break;
                    }
                    var bindings = bindings(hidden, type);
                    var hiddenUnit = unitOf(erasure(type));
                    for (var each : hidden.getImplementsClause()) {
                        collect(substitute(qualify(each.toString(), hiddenUnit), bindings), kept);
                    }
                    var next = hidden.getExtendsClause();
                    type = next == null ? null : substitute(qualify(next.toString(), hiddenUnit), bindings);
                }
                superclass = type;
            }
            var interfaceKeyword = tree.getKind() == Tree.Kind.INTERFACE ? "extends" : "implements";
            var first = parent != null ? parent : interfaces.getFirst();
            var keyword = parent != null ? "extends" : interfaceKeyword;
            var start = text.toString().lastIndexOf(keyword, (int) positions.getStartPosition(unit, first));
            var last = interfaces.isEmpty() ? parent : interfaces.getLast();
            var end = (int) positions.getEndPosition(unit, last);
            List<String> parts = new ArrayList<>();
            if (superclass != null) {
                parts.add("extends " + superclass);
            }
            if (!kept.isEmpty()) {
                parts.add(interfaceKeyword + " " + String.join(", ", kept));
            }
            if (parts.isEmpty()) {
                while (start > 0 && Character.isWhitespace(text.charAt(start - 1))) {
                    start--;
                }
                return new Edit(start, end, "");
            }
            return new Edit(start, end, String.join(" ", parts));
        }

        private boolean hiddenType(String name) {
            for (var current = name;; current = current.substring(0, current.lastIndexOf('.'))) {
                var hides = classes.get(current);
                if (hides != null) {
                    return hides;
                }
                if (current.indexOf('.') < 0) {
                    break;
                }
            }
            var file = file(name);
            for (var directory = file == null ? null : file.getParent();
                    directory != null && directory.startsWith(root);
                    directory = directory.getParent()) {
                var hides = packages.get(directory);
                if (hides != null) {
                    return hides;
                }
            }
            return false;
        }

        /**
         * The source file of the top-level type a canonical name falls in.
         */
        private Path file(String name) {
            var segments = name.split("\\.");
            for (var i = segments.length; i > 0; i--) {
                var file = root.resolve(String.join("/", List.of(segments).subList(0, i)) + ".java");
                if (Files.isRegularFile(file)) {
                    return file;
                }
            }
            return null;
        }

        /**
         * The canonical name of a type name as written in {@code unit}, or null when it names no type in the tree.
         */
        private String resolve(String written, CompilationUnitTree unit) {
            var name = written.replaceAll("\\s", "");
            var dot = name.indexOf('.');
            var first = dot < 0 ? name : name.substring(0, dot);
            var rest = dot < 0 ? "" : name.substring(dot);
            for (var imported : unit.getImports()) {
                var target = imported.getQualifiedIdentifier().toString();
                if (!imported.isStatic() && target.endsWith("." + first)) {
                    return target + rest;
                }
            }
            var pkg = unit.getPackageName() == null ? "" : unit.getPackageName() + ".";
            if (file(pkg + first) != null && file(pkg + first).getFileName().toString().equals(first + ".java")) {
                return pkg + name;
            }
            for (var imported : unit.getImports()) {
                var target = imported.getQualifiedIdentifier().toString();
                if (!imported.isStatic() && target.endsWith(".*")) {
                    var candidate = target.substring(0, target.length() - 1) + first;
                    var file = file(candidate);
                    if (file != null && file.getFileName().toString().equals(first + ".java")) {
                        return candidate + rest;
                    }
                }
            }
            return file(name) != null ? name : null;
        }

        /**
         * Rewrites type names in {@code text} to canonical names, so it reads the same from any file.
         */
        private String qualify(String text, CompilationUnitTree unit) {
            var matcher = NAME.matcher(text);
            var out = new StringBuilder();
            while (matcher.find()) {
                var token = matcher.group();
                var resolved = token.equals("extends") || token.equals("super") ? null : resolve(token, unit);
                matcher.appendReplacement(out, Matcher.quoteReplacement(resolved == null ? token : resolved));
            }
            matcher.appendTail(out);
            return out.toString();
        }

        private ClassTree tree(String name) {
            var file = file(name);
            var unit = file == null ? null : units.get(file);
            if (unit == null) {
                return null;
            }
            var pkg = unit.getPackageName() == null ? "" : unit.getPackageName() + ".";
            var path = name.substring(pkg.length()).split("\\.");
            List<? extends Tree> members = unit.getTypeDecls();
            ClassTree found = null;
            for (var segment : path) {
                found = null;
                for (var member : members) {
                    if (member instanceof ClassTree type && type.getSimpleName().contentEquals(segment)) {
                        found = type;
                    }
                }
                if (found == null) {
                    return null;
                }
                members = found.getMembers();
            }
            return found;
        }

        private CompilationUnitTree unitOf(String name) {
            return units.get(file(name));
        }

        /**
         * Adds {@code type}, a qualified type, when it is visible, and otherwise the visible interfaces it extends.
         */
        private void collect(String type, List<String> into) {
            var name = erasure(type);
            if (!hiddenType(name)) {
                if (into.stream().noneMatch(each -> erasure(each).equals(name))) {
                    into.add(type);
                }
                return;
            }
            var hidden = tree(name);
            if (hidden == null) {
                return;
            }
            var bindings = bindings(hidden, type);
            var unit = unitOf(name);
            for (var each : hidden.getImplementsClause()) {
                collect(substitute(qualify(each.toString(), unit), bindings), into);
            }
        }

    }

}
