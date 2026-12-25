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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.tools.ToolProvider;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Strips a small loader written in Java, compiles mods against what is left and runs them on the whole loader.
 */
class HiddenStripperTest {

    private static final Map<String, String> ANNOTATIONS = Map.of("mark.HideFromUserdev",
            "package mark; @HideFromUserdev public @interface HideFromUserdev { String replacement() default \"\"; }",
            "mark.ExposeToUserdev", "package mark; @HideFromUserdev public @interface ExposeToUserdev { }",
            "old.package-info", "@mark.HideFromUserdev(replacement = \"api\") package old;");

    @TempDir Path directory;

    private HiddenApi api;
    private Map<String, byte[]> loader;
    private HiddenStripper stripper;

    @Test
    void aMethodAVisibleInterfaceAsksForStaysCallable() throws Exception {
        loader(Map.of("api.Event",
                "package api; public interface Event { String result(); void result(String to); "
                        + "default int phase() { return 1; } }",
                "old.Event",
                "package old; public class Event implements api.Event { private String r = \"unset\"; "
                        + "public String result() { return r; } public void result(String to) { r = to; } "
                        + "public int phase() { return 2; } public boolean isCanceled() { return false; } }",
                "api.UseHoe", "package api; public class UseHoe extends old.Event { }", "api.Deeper",
                "package api; public class Deeper extends UseHoe { }"));

        assertThat(node("api/UseHoe").methods)
                .extracting(method -> method.name + method.desc)
                .containsExactlyInAnyOrder("<init>()V", "result()Ljava/lang/String;", "result(Ljava/lang/String;)V");
        assertThat(node("api/UseHoe").interfaces).containsExactly("api/Event");
        assertThat(stripper.strip("api/Deeper")).as("inherits the copies").isNull();
        assertThat(
                run("api.Deeper it = new api.Deeper() { }; it.result(\"yes\"); return it.result() + it.phase();")).isEqualTo("yes2");
        assertThat(compile("return \"\" + new api.UseHoe().isCanceled();")).contains("isCanceled");
        assertThat(stripper.problems()).isEmpty();
    }

    @Test
    void aDefaultMethodOfAHiddenInterfaceIsKept() throws Exception {
        loader(Map.of("api.Listener", "package api; public interface Listener { void reload(int to); }",
                "old.Selective",
                "package old; public interface Selective extends api.Listener { "
                        + "void reload(int to, String only); default void reload(int to) { reload(to, \"x\"); } }",
                "api.Clouds",
                "package api; public class Clouds implements old.Selective { public String seen; "
                        + "public void reload(int to, String only) { seen = only + to; } }",
                "api.Face",
                "package api; public interface Face extends old.Selective { " + "void reload(int to, String only); }"));

        assertThat(
                run("api.Clouds it = new api.Clouds(); ((api.Listener) it).reload(3); return it.seen;")).isEqualTo("x3");
        assertThat(node("api/Face").interfaces).containsExactly("api/Listener");
        assertThat(run("String[] seen = new String[1]; api.Face it = (to, only) -> seen[0] = only; it.reload(4); "
                        + "return seen[0];"))
                .as("the interface stays functional")
                .isEqualTo("x");
    }

    @Test
    void anAbstractMethodOfAVisibleClassCountsToo() throws Exception {
        loader(Map.of("api.Base", "package api; public abstract class Base { protected abstract int size(); }",
                "old.Middle",
                "package old; public class Middle extends api.Base { protected int size() { return 5; } }", "api.Child",
                "package api; public class Child extends old.Middle { }"));

        assertThat(method("api/Child", "size").access & 7).isEqualTo(Opcodes.ACC_PROTECTED);
        assertThat(
                run("return \"\" + new api.Child() { int twice() { return size() * 2; } }.twice();")).isEqualTo("10");
    }

    @Test
    void whatTheCompilerReadsOffAMethodSurvives() throws Exception {
        loader(Map.of("api.Asks",
                "package api; public interface Asks { "
                        + "<T extends Number> T pick(T first, T... rest) throws java.io.IOException; }",
                "old.Base",
                "package old; public class Base implements api.Asks { @Deprecated @SafeVarargs "
                        + "public final <T extends Number> T pick(T first, T... rest) throws java.io.IOException { "
                        + "return rest[0]; } }",
                "api.Child", "package api; public class Child extends old.Base { }"));

        var copy = method("api/Child", "pick");
        assertThat(copy.access & (Opcodes.ACC_VARARGS | Opcodes.ACC_FINAL)).isEqualTo(Opcodes.ACC_VARARGS
                        | Opcodes.ACC_FINAL);
        assertThat(copy.exceptions).containsExactly("java/io/IOException");
        assertThat(copy.visibleAnnotations).extracting(each -> each.desc).contains("Ljava/lang/Deprecated;");
        assertThat(run("return \"\" + new api.Child().pick(1, 2, 3).intValue();")).isEqualTo("2");
    }

    @Test
    void aHiddenFinalMethodCannotBeRedeclared() throws Exception {
        loader(Map.of("old.Base", "package old; public class Base { public final int id() { return 1; } }", "api.Child",
                "package api; public class Child extends old.Base { }"));

        assertThat(compile("return \"\" + new api.Child() { public int id() { return 2; } }.id();")).contains("final");
    }

    @Test
    void aMethodOnlyAnHeirAsksForIsDeclaredThere() throws Exception {
        loader(Map.of("api.Event", "package api; public interface Event { interface WithResult<T> { T result(); } }",
                "old.Event",
                "package old; public class Event<T> { public T result() { return null; } "
                        + "public final int id() { return 3; } }",
                "api.Entity", "package api; public class Entity<A> extends old.Event<A> { }", "api.Hoe",
                "package api; public class Hoe<B> extends Entity<B> implements api.Event.WithResult<B> { }", "api.Iron",
                "package api; public class Iron extends Hoe<String> { }", "api.Plain",
                "package api; public class Plain extends Entity<String> { }"));

        assertThat(node("api/Entity").methods)
                .extracting(method -> method.name)
                .containsExactlyInAnyOrder("<init>", "id");
        assertThat(method("api/Hoe", "result").signature).isEqualTo("()TB;");
        assertThat(node("api/Hoe").methods).hasSize(2);
        assertThat(this.stripper.strip("api/Iron")).isNull();
        assertThat(this.stripper.strip("api/Plain")).isNull();
        assertThat(run("return \"\" + new api.Iron() { }.result() + new api.Plain().id();")).isEqualTo("null3");
        assertThat(this.stripper.problems()).isEmpty();
    }

    @Test
    void anAbstractRedeclarationHidesTheBodyAboveIt() throws Exception {
        loader(Map.of("api.Asks", "package api; public interface Asks { int size(); }", "old.Base",
                "package old; public class Base { public int size() { return 1; } }", "old.Again",
                "package old; public abstract class Again extends Base { public abstract int size(); }", "api.Child",
                "package api; public abstract class Child extends old.Again implements Asks { }"));

        assertThat(node("api/Child").methods).extracting(method -> method.name).containsExactly("<init>");
        assertThat(compile("return \"\" + new api.Child() { };")).contains("size()");
    }

    @Test
    void aBridgeStandsForTheMethodBehindIt() throws Exception {
        loader(Map.of("api.Holds", "package api; public interface Holds<T> { T get(); }", "old.Base",
                "package old; public class Base implements api.Holds<String> { public String get() { return \"b\"; } }",
                "api.Child", "package api; public class Child extends old.Base { }"));

        assertThat(method("api/Child", "get").desc).isEqualTo("()Ljava/lang/String;");
        assertThat(
                run("api.Holds<String> it = new api.Child() { }; return it.get() + new api.Child().get();")).isEqualTo("bb");
        assertThat(stripper.problems()).isEmpty();
    }

    @Test
    void aGenericMethodThatWouldLinkElsewhereIsReported() throws Exception {
        loader(Map.of("api.Holds", "package api; public interface Holds<T> { T get(); }", "old.Base",
                "package old; public class Base<V> implements api.Holds<V> { public V get() { return null; } }",
                "api.Bound", "package api; public class Bound extends old.Base<String> { }", "api.Open",
                "package api; public class Open<E> extends old.Base<E> { }"));

        assertThat(node("api/Bound").methods).noneMatch(method -> method.name.equals("get"));
        assertThat(method("api/Open", "get").signature).isEqualTo("()TE;");
        assertThat(run("return \"\" + new api.Open<String>().get();")).isEqualTo("null");
        assertThat(stripper.problems()).singleElement().asString().startsWith("api/Bound.get");
    }

    @Test
    void anAbstractMethodModsCannotSeeIsReported() throws Exception {
        loader(Map.of("old.Base", "package old; public abstract class Base { public abstract void tick(); }",
                "api.Child", "package api; public abstract class Child extends old.Base { }", "api.Done",
                "package api; public abstract class Done extends old.Base { public void tick() { } }", "api.Takes",
                "package api; public interface Takes { void take(old.Base base); }", "api.Marked",
                "package api; public interface Marked { @mark.HideFromUserdev void gone(); }"));

        for (var name : List.of("api/Child", "api/Done", "api/Takes", "api/Marked")) {
            stripper.strip(name);
        }
        assertThat(stripper.problems())
                .hasSize(3)
                .anyMatch(problem -> problem.startsWith("api/Child inherits abstract tick()V"))
                .anyMatch(problem -> problem.startsWith("api/Takes.take"))
                .anyMatch(problem -> problem.startsWith("api/Marked.gone"));
    }

    @Test
    void aSealedClassWithOnlyHiddenHeirsBecomesFinal() throws Exception {
        loader(Map.of("api.Handle", "package api; public sealed class Handle permits Legacy { }", "api.Legacy",
                "package api; @mark.HideFromUserdev public final class Legacy extends Handle { }"));

        assertThat(node("api/Handle").access & Opcodes.ACC_FINAL).isNotZero();
        assertThat(compile("return \"\" + new api.Handle() { };")).contains("final");
    }

    @Test
    void theNearestMarkDecides() throws Exception {
        loader(Map.of("old.Side", "package old; @mark.ExposeToUserdev public enum Side { CLIENT }", "old.Other",
                "package old; public class Other { }", "old.sub.package-info", "@mark.ExposeToUserdev package old.sub;",
                "old.sub.Seen",
                "package old.sub; public class Seen { @mark.HideFromUserdev public static class Not { } }", "api.Outer",
                "package api; public class Outer<T> { @mark.HideFromUserdev public class Inner { } "
                        + "public Outer<String>.Inner inner() { return null; } public java.util.List<Outer<T>.Inner> "
                        + "all() { return null; } public old.Side side() { return old.Side.CLIENT; } }"));

        assertThat(List.of("old/Side", "old/sub/Seen", "api/Outer")).noneMatch(api::hides);
        assertThat(List.of("old/Other", "old/sub/Seen$Not", "api/Outer$Inner",
                "mark/ExposeToUserdev")).allMatch(api::hides);
        assertThat(node("api/Outer").methods)
                .extracting(method -> method.name)
                .containsExactlyInAnyOrder("<init>", "side");
        assertThat(node("old/Side").invisibleAnnotations).isNullOrEmpty();
        assertThat(run("return \"\" + new api.Outer<String>().side();")).isEqualTo("CLIENT");
    }

    @Test
    void annotationsThatNameHiddenTypesGo() throws Exception {
        loader(Map.of("api.Tag", "package api; public @interface Tag { Class<?>[] value(); }", "old.Thing",
                "package old; public class Thing { }", "api.User",
                "package api; @Tag({ String.class, old.Thing.class }) public class User { "
                        + "public void a(@Tag(old.Thing.class) int b, @Tag(String.class) int c) { } }"));

        assertThat(node("api/User").invisibleAnnotations).isNullOrEmpty();
        assertThat(method("api/User", "a").invisibleParameterAnnotations[0]).isNullOrEmpty();
        assertThat(method("api/User", "a").invisibleParameterAnnotations[1]).hasSize(1);
    }

    @Test
    void recordComponentAnnotationsThatNameHiddenTypesGo() throws Exception {
        loader(Map.of("old.Tag",
                "package old; @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) "
                        + "public @interface Tag { }",
                "api.Holder", "package api; public record Holder(@old.Tag int value) { }"));

        var components = node("api/Holder").recordComponents;
        assertThat(components).hasSize(1);
        assertThat(components.getFirst().visibleAnnotations).isNullOrEmpty();
    }

    @Test
    void aMinecraftMemberCannotBeHidden() throws Exception {
        loader(Map.of("net.minecraft.block.Block",
                "package net.minecraft.block; public class Block { @mark.HideFromUserdev public int hidden; }"));

        assertThat(node("net/minecraft/block/Block").fields).isEmpty();
        assertThat(stripper.problems()).singleElement().asString().contains("another name at runtime");
    }

    @Test
    void aDependencyIsStrippedFromTheIndexAlone() throws Exception {
        loader(Map.of("api.Event", "package api; public interface Event { String result(); }", "old.Event",
                "package old; public class Event implements api.Event { public String result() { return \"r\"; } }",
                "old.Mod", "package old; public @interface Mod { String value(); }", "api.Plain",
                "package api; public class Plain { }", "api.Entity",
                "package api; public class Entity extends old.Base { }", "old.Base",
                "package old; public class Base { public int size() { return 1; } }"));
        var classpath = this.directory.resolve("loader");
        var legacy = classes(this.directory.resolve("legacy"), Map.of("legacy.MyEvent",
                        "package legacy; @old.Mod(\"legacy\") public class MyEvent extends old.Event { "
                                + "public final int value = 7; public static void fire(old.Event event) { } }",
                        "legacy.Heir", "package legacy; public class Heir extends api.Entity implements Sized { }",
                        "legacy.Sized", "package legacy; public interface Sized { int size(); }", "legacy.Own",
                        "package legacy; public class Own { @mark.HideFromUserdev public int mine = 1; }"),
                classpath);
        var jar = this.directory.resolve("index.jar").toFile();
        this.api.writeIndex(jar);
        Map<String, byte[]> index = new TreeMap<>();
        HiddenApi.read(jar, index);

        assertThat(index).containsKeys("old/Event", "api/Event", "old/package-info").doesNotContainKey("api/Plain");
        var dependency = new HiddenStripper(HiddenApi.of(index, "HideFromUserdev"), legacy, _ -> null);
        var event = HiddenApi.node(dependency.strip("legacy/MyEvent"), 0);
        assertThat(event.interfaces).containsExactly("api/Event");
        assertThat(event.methods).extracting(method -> method.name).containsExactlyInAnyOrder("<init>", "result");
        assertThat(HiddenApi.node(dependency.strip("legacy/Heir"), 0).methods)
                .extracting(method -> method.name)
                .containsExactlyInAnyOrder("<init>", "size");
        assertThat(HiddenApi.node(dependency.strip("legacy/Own"), 0).fields).as("only the loader hides").hasSize(1);
    }

    @Test
    void theDiffTellsWhatModsSee() throws Exception {
        loader(Map.of("api.Event", "package api; public interface Event { String result(); }", "old.Event",
                "package old; public class Event implements api.Event { public String result() { return \"\"; } }",
                "old.Side", "package old; @mark.ExposeToUserdev public enum Side { CLIENT }", "api.Mob",
                "package api; public class Mob extends old.Event { public Mob(old.Event from, int id) { } "
                        + "@mark.HideFromUserdev(replacement = \"spawn\") public int count; void inside(old.Event e) "
                        + "{ } " + "}",
                "api.Plain", "package api; public class Plain { }"));

        var diff = UserdevDiff.of(this.loader, Map.of(), "HideFromUserdev");

        assertThat(diff.problems()).isEmpty();
        assertThat(diff.text().lines().filter(line -> !line.startsWith("#"))).containsExactly("- mark.ExposeToUserdev",
                "- mark.HideFromUserdev", "- old.*, use api", "+ old.Side", "~ api.Mob",
                "    extends java.lang.Object, was old.Event", "    + implements api.Event",
                "    - int count, use spawn", "    - new Mob(old.Event, int)", "    + java.lang.String result()");
    }

    @Test
    void theDiffReportsWhatWouldBreak() throws Exception {
        loader(Map.of("api.Holds", "package api; public interface Holds<T> { T get(); }", "old.Base",
                "package old; public class Base<V> implements api.Holds<V> { public V get() { return null; } "
                        + "@mark.ExposeToUserdev public static class Nested { } }",
                "api.Bound", "package api; public class Bound extends old.Base<String> { }"));

        assertThat(UserdevDiff.of(this.loader, Map.of(), "HideFromUserdev").problems())
                .hasSize(4)
                .contains("old/Base$Nested still names a hidden class.")
                .anyMatch(problem -> problem.contains("inside a hidden class"))
                .anyMatch(problem -> problem.startsWith("api/Bound misses get/0"))
                .anyMatch(problem -> problem.startsWith("api/Bound.get"));
    }

    @Test
    void onlyWhatModsCanExtendHasToBeComplete() throws Exception {
        loader(Map.of("old.Type", "package old; public class Type { }", "api.Reload",
                "package api; public interface Reload { void reload(int to); }", "old.Selective",
                "package old; public interface Selective extends api.Reload { void reload(int to, old.Type type); "
                        + "default void reload(int to) { reload(to, null); } }",
                "api.Loader",
                "package api; public interface Loader extends old.Selective { void reload(int to); "
                        + "default void reload(int to, old.Type type) { reload(to); } }",
                "api.Kind",
                "package api; public enum Kind { A { void take(old.Type type) { } }; "
                        + "abstract void take(old.Type type); }",
                "api.Outer",
                "package api; public class Outer { private static abstract class Inner { "
                        + "abstract void take(old.Type type); } }"));

        assertThat(UserdevDiff.of(this.loader, Map.of(), "HideFromUserdev").problems()).isEmpty();
        assertThat(run("int[] seen = new int[1]; api.Loader it = to -> seen[0] = to; it.reload(4); "
                        + "return \"\" + seen[0];")).isEqualTo("4");
    }

    private void loader(Map<String, String> sources) throws IOException {
        var all = new TreeMap<>(ANNOTATIONS);
        all.putAll(sources);
        this.loader = classes(this.directory.resolve("loader"), all);
        this.api = HiddenApi.of(this.loader, "HideFromUserdev");
        this.stripper = new HiddenStripper(this.api, this.loader, _ -> null);
    }

    private ClassNode node(String name) {
        return HiddenApi.node(this.stripper.strip(name), 0);
    }

    private MethodNode method(String owner, String name) {
        return node(owner).methods.stream().filter(method -> method.name.equals(name)).findFirst().orElseThrow();
    }

    /** What a mod with this body returns, compiled against the stripped loader and run on the whole one. */
    private String run(String body) throws Exception {
        assertThat(compile(body)).as("compiler errors").isEmpty();
        var urls = new URL[] {
                this.directory.resolve("mod").toUri().toURL(), this.directory.resolve("loader").toUri().toURL()
        };
        try (var classLoader = new URLClassLoader(urls, null)) {
            return (String) classLoader.loadClass("mod.Main").getMethod("run").invoke(null);
        } catch (InvocationTargetException e) {
            throw new AssertionError(e.getCause());
        }
    }

    private String compile(String body) throws IOException {
        var stripped = this.directory.resolve("stripped");
        for (var name : this.loader.keySet()) {
            if (!this.api.hides(name)) {
                var bytes = this.stripper.strip(name);
                var file = stripped.resolve(name + ".class");
                Files.createDirectories(file.getParent());
                Files.write(file, bytes == null ? this.loader.get(name) : bytes);
            }
        }
        return javac(this.directory.resolve("mod"), Map.of("mod.Main",
                        "package mod; public class Main { public static String run() throws Exception { " + body
                                + " } }"),
                stripped);
    }

    private Map<String, byte[]> classes(Path output, Map<String, String> sources, Path... classpath)
            throws IOException {
        assertThat(javac(output, sources, classpath)).isEmpty();
        Map<String, byte[]> classes = new TreeMap<>();
        HiddenApi.read(output.toFile(), classes);
        return classes;
    }

    private String javac(Path output, Map<String, String> sources, Path... classpath) throws IOException {
        var root = Files.createTempDirectory(this.directory, "sources");
        List<String> arguments = new ArrayList<>(List.of("-proc:none", "-nowarn", "-d",
                Files.createDirectories(output).toString(), "-cp",
                classpath.length == 0 ? "" : classpath[0].toString()));
        for (var source : sources.entrySet()) {
            var file = root.resolve(source.getKey().replace('.', '/') + ".java");
            Files.createDirectories(file.getParent());
            Files.writeString(file, source.getValue());
            arguments.add(file.toString());
        }
        var errors = new ByteArrayOutputStream();
        var status = ToolProvider.getSystemJavaCompiler().run(null, null, errors, arguments.toArray(String[]::new));
        return status == 0 ? "" : errors.toString(StandardCharsets.UTF_8);
    }

}
