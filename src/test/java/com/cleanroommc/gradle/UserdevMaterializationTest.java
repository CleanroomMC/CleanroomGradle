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

import com.cleanroommc.gradle.api.schema.UserdevConfig;

import org.junit.jupiter.api.Test;

import org.gradle.testkit.runner.GradleRunner;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Drives both materialization transforms end to end against a raw userdev module, with the decompiler,
 * merge tool, access transformer and renamer replaced by stubs that record what they were handed.
 * Everything between them, binpatching, splitting, metadata injection and archive assembly, is the real
 * pipeline, so this is what proves a published artifact is enough to rebuild a workspace from.
 */
class UserdevMaterializationTest extends BaseFunctionalTest {

    private static Map<String, Path> resolvedFiles(String output) {
        var files = new LinkedHashMap<String, Path>();
        for (var line : output.lines().toList()) {
            var index = line.indexOf(" -> ");
            if (index > 0 && line.startsWith("USERDEV ")) {
                var path = Path.of(line.substring(index + 4));
                var name = path.getFileName().toString();
                if (name.equals("cleanroom-userdev.jar")) {
                    files.put("LOADER", path);
                } else if (!name.startsWith("fixture-")) {
                    files.put(line.substring("USERDEV ".length(), index), path);
                }
            }
        }
        return files;
    }

    private static Path file(Map<String, Path> resolved, String role) {
        var file = resolved.get(role);
        assertThat(file != null && Files.isRegularFile(file))
                .as(() -> role + " was not resolved: " + resolved)
                .isTrue();
        return file;
    }

    private static List<String> entries(Path jar) {
        try (var zip = new ZipFile(jar.toFile())) {
            return zip.stream().map(ZipEntry::getName).filter(name -> !name.endsWith("/")).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String read(Path jar, String entry) throws IOException {
        try (var zip = new ZipFile(jar.toFile())) {
            var found = zip.getEntry(entry);
            assertThat(found == null).as(() -> entry + " is missing from " + jar + ": " + entries(jar)).isFalse();
            try (var stream = zip.getInputStream(found)) {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
    }

    private static Path onClasspath(String output, String classpath, String name) {
        return output.lines()
                .filter(line -> line.startsWith(classpath + " -> ") && line.endsWith("/" + name))
                .map(line -> Path.of(line.substring(classpath.length() + 4)))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no " + name + " on the " + classpath + " classpath:\n"
                                + output));
    }

    private static byte[] hiddenClass(String name, String annotation) {
        var writer = new ClassWriter(0);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        writer.visitAnnotation(annotation, false).visitEnd();
        var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(1, 1);
        constructor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] legacyJar(String name, String parent) throws IOException {
        return JarFixture.jar(Map.of(name + ".class", JarFixture.classBytes(name, parent)), Map.of());
    }

    private static String superclass(Path jar, String name) throws IOException {
        try (var zip = new ZipFile(jar.toFile()); var stream = zip.getInputStream(zip.getEntry(name + ".class"))) {
            return new ClassReader(stream).getSuperName();
        }
    }

    @Test
    void materializesClassesSourcesAndExtras() throws IOException {
        UserdevFixture.seed(this.projectDir, "1.0.0");
        buildScript("1.0.0", "");

        var output = resolve("1.0.0");

        assertThat(file(output, "CLASSES").getFileName()).hasToString("minecraft-patched.jar");
        assertThat(entries(file(output, "CLASSES"))).isEqualTo(List.of("net/minecraft/Block.class",
                "net/minecraft/Patched.class"));
        assertThat(entries(file(output, "LOADER"))).isEqualTo(List.of("com/cleanroommc/Loader.class"));
        assertThat(entries(file(output, "CLIENT_EXTRA"))).isEqualTo(List.of("assets/pack.mcmeta"));
        assertThat(entries(file(output, "SERVER_EXTRA"))).isEqualTo(List.of("assets/server.txt"));
        assertThat(read(file(output, "SOURCES"), "decompiler-classpath.txt")).contains("fixture-library-1.jar");
        assertThat(read(file(output, "SOURCES"), "net/minecraft/Block.java"))
                .as("the artifact's own source patch")
                .isEqualTo("class Block {\n    // patched by the artifact\n}\n");
    }

    /**
     * The access transformers a workspace declares are transform inputs, so changing one has to rebuild the
     * combined jar, and leaving one alone has to reuse it.
     */
    @Test
    void anAccessTransformerIsPartOfTheTransformIdentity() throws IOException {
        UserdevFixture.seed(this.projectDir, "1.2.0");
        Files.writeString(this.projectDir.resolve("mod_at.cfg"), "public net.minecraft.Block");
        buildScript("1.2.0", "accessTransformers.from('mod_at.cfg')");

        var resolved = resolve("1.2.0");
        var first = file(resolved, "CLASSES");
        assertThat(read(first, "access-transformed.txt")).isEqualTo("public net.minecraft.Block");
        assertThat(read(file(resolved, "LOADER"), "access-transformed.txt"))
                .as("the loader's classes")
                .isEqualTo("public net.minecraft.Block");

        var reused = file(resolve("1.2.0"), "CLASSES");
        assertThat(reused).as("the unchanged transform was not reused").isEqualTo(first);

        Files.writeString(this.projectDir.resolve("mod_at.cfg"), "public net.minecraft.Item");
        var rebuilt = file(resolve("1.2.0"), "CLASSES");
        assertThat(read(rebuilt, "access-transformed.txt")).isEqualTo("public net.minecraft.Item");
    }

    @Test
    void aCorruptMinecraftJarInTheSharedCacheIsReported() throws IOException {
        var fixture = new UserdevFixture.Spec();
        fixture.clientSha1 = "0000000000000000000000000000000000000000";
        UserdevFixture.seed(this.projectDir, "1.3.0", fixture);
        buildScript("1.3.0", "");

        var failure = runner("1.3.0", "--offline").buildAndFail().getOutput();
        assertThat(failure).as(failure).contains("missing or corrupt in the shared cache");
    }

    @Test
    void aMissingLayoutEntryIsReportedByName() throws IOException {
        var fixture = new UserdevFixture.Spec();
        fixture.omit = UserdevConfig.meta(UserdevConfig.ACCESS);
        UserdevFixture.seed(this.projectDir, "1.4.0", fixture);
        buildScript("1.4.0", "");

        var failure = runner("1.4.0").buildAndFail().getOutput();
        assertThat(failure).as(failure).contains("Missing required userdev entry userdev/access.txt");
    }

    @Test
    void aWarmWorkspaceMaterializesOffline() throws IOException {
        UserdevFixture.seed(this.projectDir, "1.5.0");
        Files.writeString(this.projectDir.resolve("mod_at.cfg"), "public net.minecraft.Block");
        buildScript("1.5.0", "accessTransformers.from('mod_at.cfg')");
        resolve("1.5.0", "--offline");

        var output = runner("1.5.0", "--offline").build().getOutput();
        PluginBuild.reused(output);
        var classes = file(resolvedFiles(output), "CLASSES");
        assertThat(read(classes, "access-transformed.txt")).isEqualTo("public net.minecraft.Block");
    }

    /**
     * Mods compile against the loader without what it hides from them, under the name its userdev config gives,
     * and its sources leave the same out. Everything else, runs included, resolves the loader whole.
     */
    @Test
    void theCompileClasspathAndSourcesLeaveOutWhatTheLoaderHides() throws IOException {
        var fixture = new UserdevFixture.Spec();
        fixture.hiddenAnnotation = "Internal";
        var writer = new ClassWriter(0);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "com/cleanroommc/Hook", null, "java/lang/Object", null);
        writer.visitAnnotation("Lcom/cleanroommc/Internal;", false).visitEnd();
        writer.visitEnd();
        fixture.loaderClasses.put("com/cleanroommc/Hook.class", writer.toByteArray());
        fixture.loaderSources.put("com/cleanroommc/Hook.java",
                "package com.cleanroommc;\n\n@Internal\nclass Hook { }\n");
        UserdevFixture.seed(this.projectDir, "1.6.0", fixture);
        buildScript("1.6.0", "");

        var output = runner("1.6.0", "resolveClasspaths").build().getOutput();

        var full = List.of("com/cleanroommc/Hook.class", "com/cleanroommc/Loader.class");
        var visible = List.of("com/cleanroommc/Loader.class", "com/cleanroommc/package-info.class");
        assertThat(entries(onClasspath(output, "COMPILE", "cleanroom-userdev.jar"))).isEqualTo(visible);
        assertThat(entries(onClasspath(output, "RUNTIME", "cleanroom-userdev.jar"))).isEqualTo(full);
        // IntelliJ merges both classpaths into one library
        var synced = runner("1.6.0", "resolveClasspaths", "-Didea.sync.active=true").build().getOutput();
        assertThat(entries(onClasspath(synced, "RUNTIME", "cleanroom-userdev.jar"))).isEqualTo(visible);
        var resolved = resolvedFiles(output);
        assertThat(entries(file(resolved, "LOADER"))).as("a request without a visibility").isEqualTo(full);
        assertThat(entries(file(resolved, "SOURCES")))
                .contains("com/cleanroommc/Loader.java", "com/cleanroommc/package-info.java")
                .doesNotContain("com/cleanroommc/Hook.java");
    }

    @Test
    void scalaRequiresAProviderInTheSelectedCleanroom() throws IOException {
        UserdevFixture.seed(this.projectDir, "1.10.0");
        buildScript("1.10.0", "");
        Files.writeString(this.projectDir.resolve("build.gradle"),
                "\ncleanroom.mod { id = 'examplemod'; version = '1.0.0'; scala = true }\n", StandardOpenOption.APPEND);

        var failure = runner("1.10.0", "writeModDescriptor").buildAndFail().getOutput();
        assertThat(failure).contains("scala = true requires a Cleanroom version that ships the Scala provider");
    }

    @Test
    void aDependencyNeedingANewerScalaThanCleanroomFails() throws IOException {
        var spec = new UserdevFixture.Spec();
        spec.loaderClasses.put("META-INF/cleanroom/builtin-mods.json",
                "[{\"id\": \"scala\", \"version\": \"3.10.0\"}]".getBytes(StandardCharsets.UTF_8));
        UserdevFixture.seed(this.projectDir, "1.10.0", spec);
        buildScript("1.10.0", "");
        publish("org.scala-lang", "scala3-library_3", "3.10.0", "");
        publish("org.scala-lang", "scala3-library_3", "3.11.0", "");
        publish("org.scala-lang.modules", "scala-parser-combinators_3", "2.5.0", "");
        publish("net.test", "addon", "1.0",
                "<dependencies><dependency><groupId>org.scala-lang</groupId>"
                        + "<artifactId>scala3-library_3</artifactId><version>3.11.0</version></dependency></dependencies>");
        var script = this.projectDir.resolve("build.gradle");
        Files.writeString(script,
                """

                repositories { maven { url = 'repo' } }
                cleanroom.mod { id = 'examplemod'; version = '1.0.0'; scala = true }
                """,
                StandardOpenOption.APPEND);
        runner("1.10.0", "checkScalaVersion").build();

        Files.writeString(script, "\ndependencies { runtimeOnly 'net.test:addon:1.0' }\n", StandardOpenOption.APPEND);

        var failure = runner("1.10.0", "compileJava").buildAndFail().getOutput();
        assertThat(failure).contains("org.scala-lang:scala3-library_3 resolved to 3.11.0, Cleanroom supplies 3.10.0",
                "Requested by net.test:addon:1.0.", "Update Cleanroom to a version that supplies 3.11.0");
    }

    @Test
    void onlyAScalaModRequiresAndGetsTheScalaProvider() throws IOException {
        var spec = new UserdevFixture.Spec();
        spec.loaderClasses.put("META-INF/cleanroom/builtin-mods.json",
                "[{\"id\": \"forge\", \"version\": \"14\"}, {\"id\": \"scala\", \"version\": \"3.10.0\"}]".getBytes(StandardCharsets.UTF_8));
        UserdevFixture.seed(this.projectDir, "1.10.0", spec);
        buildScript("1.10.0", "");
        var script = this.projectDir.resolve("build.gradle");
        Files.writeString(script,
                """

                tasks.register('printScala') {
                    def values = [runClient, runServer].collect { it.systemProperties['cleanroom.scala'].toString() }
                    doLast { println 'SCALA -> ' + values }
                }
                tasks.register('printScalaLibraries') {
                    def values = configurations.implementation.allDependencies
                            .findAll { it.group?.startsWith('org.scala-lang') }
                            .collect { it.name + ':' + it.version }
                    doLast { println 'LIBRARIES -> ' + values }
                }
                """,
                StandardOpenOption.APPEND);
        assertThat(runner("1.10.0", "printScala").build().getOutput()).contains("SCALA -> [false, false]");

        Files.writeString(script,
                "\ncleanroom.mod { id = 'examplemod'; version = '1.0.0'; requires 'jei', '[4.16,)' }\n",
                StandardOpenOption.APPEND);
        assertThat(runner("1.10.0", "printScala", "printScalaLibraries").build().getOutput()).contains(
                "SCALA -> [false, false]", "LIBRARIES -> []");

        Files.writeString(script, "\ncleanroom.mod { scala = true }\n", StandardOpenOption.APPEND);

        assertThat(runner("1.10.0", "printScalaLibraries")
                        .build()
                        .getOutput()).contains("LIBRARIES -> [scala3-library_3:3.10.0, "
                        + "scala-parser-combinators_3:2.5.0]");

        assertThat(runner("1.10.0", "printScala", "processResources")
                        .build()
                        .getOutput()).contains("SCALA -> [true, true]");
        assertThat(this.projectDir.resolve("build/resources/main/mod.json"))
                .content()
                .contains("\"jei\": \"[4.16,)\"", "\"scala\": \"[3.10.0,)\"")
                .doesNotContain("true");
    }

    /**
     * A mod's published metadata brings the userdev into configurations that ask for nothing but its stage.
     */
    @Test
    void aBareConfigurationResolvesTheWholeLoader() throws IOException {
        UserdevFixture.seed(this.projectDir, "1.9.0");
        buildScript("1.9.0", "");
        var module = Files.createDirectories(this.projectDir.resolve("repo/net/test/mod/1.0"));
        for (var classifier : List.of("", "-srg")) {
            Files.write(module.resolve("mod-1.0" + classifier + ".jar"), legacyJar("net/test/Mod", "java/lang/Object"));
        }
        Files.writeString(module.resolve("mod-1.0.pom"), UserdevFixture.pom("net.test", "mod", "1.0"));
        Files.writeString(module.resolve("mod-1.0.module"),
                """
                {
                  "formatVersion": "1.1",
                  "component": {"group":"net.test","module":"mod","version":"1.0"},
                  "variants": [
                    {"name":"runtimeElements","attributes":{"org.gradle.category":"library","org.gradle.libraryelements":"jar","org.gradle.usage":"java-runtime"},"dependencies":[{"group":"com.cleanroommc","module":"cleanroom-userdev","version":{"requires":"1.9.0"},"attributes":{"com.cleanroommc.userdev.stage":"materialized"}}],"files":[{"name":"mod-1.0.jar","url":"mod-1.0.jar"}]}
                  ]
                }
                """);
        Files.writeString(this.projectDir.resolve("build.gradle"),
                """
                repositories { maven { url = file('repo'); metadataSources { gradleMetadata() } } }
                configurations { bare { canBeConsumed = false } }
                dependencies { bare deobf('net.test:mod:1.0:srg') }
                tasks.register('resolveBare') {
                    def files = configurations.bare.incoming.files
                    doLast { files.each { println 'BARE -> ' + it } }
                }
                """,
                StandardOpenOption.APPEND);

        var output = runner("1.9.0", "resolveBare").build().getOutput();

        assertThat(entries(onClasspath(output, "BARE",
                "cleanroom-userdev.jar"))).contains("com/cleanroommc/Loader.class");
    }

    /**
     * A legacy mod's classes extend what the loader hides, so mods compile against them without it too. Renaming and
     * access transforming come first, and the runtime classpath keeps the jars whole.
     */
    @Test
    void whatTheLoaderHidesAlsoGoesFromDependencies() throws IOException {
        var spec = new UserdevFixture.Spec();
        spec.loaderClasses.put("com/cleanroommc/Hook.class", hiddenClass("com/cleanroommc/Hook",
                        "Lcom/cleanroommc/HideFromUserdev;"));
        UserdevFixture.seed(this.projectDir, "1.8.0", spec);
        Files.writeString(this.projectDir.resolve("mod_at.cfg"), "public net.test.Changed");
        var libs = Files.createDirectories(this.projectDir.resolve("libs"));
        for (var name : List.of("Plain", "Changed", "Renamed")) {
            Files.write(libs.resolve(name + ".jar"), legacyJar("net/test/" + name, "com/cleanroommc/Hook"));
        }
        var untouched = libs.resolve("Untouched.jar");
        Files.write(untouched, legacyJar("net/test/Untouched", "java/lang/Object"));
        Files.writeString(this.projectDir.resolve("settings.gradle"), "\ninclude 'legacy'\n",
                StandardOpenOption.APPEND);
        var source = Files.createDirectories(this.projectDir.resolve("legacy/src/main/java/net/test"));
        Files.writeString(source.resolve("Sub.java"),
                "package net.test;\npublic class Sub extends com.cleanroommc.Hook { }\n");
        Files.write(libs.resolve("hook.jar"), JarFixture.jar(Map.of("com/cleanroommc/Hook.class",
                                spec.loaderClasses.get("com/cleanroommc/Hook.class")),
                        Map.of()));
        Files.writeString(this.projectDir.resolve("legacy/build.gradle"),
                """
                plugins { id 'java-library'; id 'com.cleanroommc.cleanroomgradle' }
                java.toolchain.languageVersion = JavaLanguageVersion.of(25)
                cleanroom.caches.directory = rootProject.file('shared-cache')
                dependencies {
                    compileOnly cleanroom.userdev('1.8.0')
                    compileOnly files('../libs/hook.jar')
                }
                """);
        buildScript("1.8.0", "accessTransformers.from('mod_at.cfg')");
        Files.writeString(this.projectDir.resolve("build.gradle"),
                """
                dependencies {
                    implementation files('libs/Plain.jar', 'libs/Untouched.jar')
                    implementation accessTransform(files('libs/Changed.jar'))
                    implementation deobf(files('libs/Renamed.jar'))
                    implementation project(':legacy')
                }
                """,
                StandardOpenOption.APPEND);

        // Two projects preparing one userdev at the same time fight over the lock of the shared cache
        this.project
                .runner(":legacy:classes", "-Pcg.repos.enableLocal=true",
                        "-Dmaven.repo.local=" + this.projectDir.resolve("local-maven"))
                .build();
        var output = runner("1.8.0", "resolveClasspaths").build().getOutput();

        for (var name : List.of("Plain", "Changed", "Renamed")) {
            var compile = output.lines()
                    .filter(line -> line.startsWith("COMPILE -> ") && line.contains(name))
                    .map(line -> Path.of(line.substring("COMPILE -> ".length())))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError(name + " is not on the compile classpath:\n" + output));
            assertThat(superclass(compile, "net/test/" + name)).as(name).isEqualTo("java/lang/Object");
            assertThat(compile).as(name).isNotEqualTo(libs.resolve(name + ".jar"));
            if (name.equals("Changed")) {
                assertThat(entries(compile)).as("access transformed first").contains("access-transformed.txt");
            }
        }
        assertThat(superclass(onClasspath(output, "RUNTIME", "Plain.jar"),
                "net/test/Plain")).isEqualTo("com/cleanroommc/Hook");
        assertThat(onClasspath(output, "COMPILE", "Untouched.jar"))
                .as("nothing hidden to take out")
                .isEqualTo(untouched);
        var project = onClasspath(output, "COMPILE", "main").resolve("net/test/Sub.class");
        assertThat(new ClassReader(Files.readAllBytes(project)).getSuperName()).isEqualTo("java/lang/Object");
    }

    @Test
    void accessTransformersReachOnlyTheDependenciesThatOptIn() throws IOException {
        var spec = new UserdevFixture.Spec();
        spec.srgToMcp = """
                        tsrg2 srg mcp
                        net/minecraft/Base net/minecraft/Base
                        \tfunc_123_a ()V readableName
                        """;
        UserdevFixture.seed(this.projectDir, "1.7.0", spec);
        var rules = "public net.test.Library func_123_a()V\npublic net.test.Other\n"
                + "public net.test.Marked func_123_a()V";
        var mcpRules = rules.replace("func_123_a", "readableName");
        Files.writeString(this.projectDir.resolve("mod_at.cfg"), rules);
        var libs = Files.createDirectories(this.projectDir.resolve("libs"));
        Files.write(libs.resolve("library.jar"), JarFixture.jar(Map.of("net/test/Library.class", JarFixture.classBytes(
                                        "net/test/Library", "java/lang/Object")),
                        Map.of()));
        var other = libs.resolve("other.jar");
        Files.write(other, JarFixture.jar(Map.of("net/test/Other.class", JarFixture.classBytes("net/test/Other",
                                        "java/lang/Object")),
                        Map.of()));
        var module = Files.createDirectories(this.projectDir.resolve("repo/net/test/marked/1.0"));
        Files.write(module.resolve("marked-1.0.jar"), JarFixture.jar(Map.of("net/test/Marked.class",
                                JarFixture.classBytes("net/test/Marked", "java/lang/Object")),
                        Map.of()));
        Files.writeString(module.resolve("marked-1.0.pom"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <project><modelVersion>4.0.0</modelVersion><groupId>net.test</groupId>
                <artifactId>marked</artifactId><version>1.0</version></project>
                """);
        buildScript("1.7.0", "accessTransformers.from('mod_at.cfg')");
        Files.writeString(this.projectDir.resolve("build.gradle"),
                """
                repositories { maven { url = file('repo') } }
                dependencies {
                    implementation accessTransform(files('libs/library.jar'))
                    implementation accessTransform('net.test:marked:1.0')
                    implementation files('libs/other.jar')
                }
                """,
                StandardOpenOption.APPEND);

        var output = runner("1.7.0", "resolveClasspaths").build().getOutput();

        for (var classpath : List.of("COMPILE", "RUNTIME")) {
            assertThat(read(onClasspath(output, classpath, "library.jar"), "access-transformed.txt"))
                    .as(classpath)
                    .isEqualTo(mcpRules);
            assertThat(read(onClasspath(output, classpath, "marked-1.0.jar"), "access-transformed.txt"))
                    .as(classpath)
                    .isEqualTo(mcpRules);
            assertThat(onClasspath(output, classpath, "other.jar")).as(classpath).isEqualTo(other);
        }
    }

    private void publish(String group, String artifact, String version, String dependencies) throws IOException {
        var module = Files.createDirectories(this.projectDir.resolve("repo/" + group.replace('.', '/') + "/" + artifact
                        + "/" + version));
        Files.writeString(module.resolve(artifact + "-" + version + ".pom"),
                "<project><modelVersion>4.0.0</modelVersion><groupId>%s</groupId><artifactId>%s</artifactId>".formatted(
                                group, artifact)
                        + "<version>%s</version>%s</project>".formatted(version, dependencies));
        Files.write(module.resolve(artifact + "-" + version + ".jar"), legacyJar("net/test/Stub", "java/lang/Object"));
    }

    private Map<String, Path> resolve(String version, String... extra) {
        return resolvedFiles(runner(version, extra).build().getOutput());
    }

    private GradleRunner runner(String version, String... extra) {
        var arguments = new ArrayList<>(List.of("resolveUserdev", "-Pcg.repos.enableLocal=true",
                "-Dmaven.repo.local=" + this.projectDir.resolve("local-maven")));
        arguments.addAll(List.of(extra));
        return this.project.runner(arguments.toArray(String[]::new));
    }

    private void buildScript(String version, String userdevBody) throws IOException {
        this.project.build(UserdevFixture.PREAMBLE
                        + """
                          import org.gradle.api.attributes.Category
                          import org.gradle.api.attributes.DocsType
                          import com.cleanroommc.gradle.api.userdev.UserdevAttributes

                          dependencies {
                              implementation cleanroom.userdev('%1$s') {
                                  %2$s
                              }
                          }

                          def probe = { String name, String role, Closure extra ->
                              def configuration = configurations.create('probe' + name)
                              configuration.canBeConsumed = false
                              configuration.canBeResolved = true
                              configuration.attributes {
                                  extra(it)
                              }
                              def dependency = dependencies.create('com.cleanroommc:cleanroom-userdev:%1$s')
                              dependency.attributes {
                                  it.attribute(UserdevAttributes.STAGE, 'materialized')
                                  it.attribute(UserdevAttributes.ROLE, role)
                              }
                              dependencies.add(configuration.name, dependency)
                              return configuration
                          }
                          def probes = [
                              CLASSES: probe('Classes', 'classes') { },
                              SOURCES: probe('Sources', 'sources') {
                                  it.attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category, Category.DOCUMENTATION))
                                  it.attribute(DocsType.DOCS_TYPE_ATTRIBUTE, objects.named(DocsType, DocsType.SOURCES))
                              },
                              CLIENT_EXTRA: probe('ClientExtra', 'client-extra') { },
                              SERVER_EXTRA: probe('ServerExtra', 'server-extra') { },
                          ]
                          tasks.register('resolveClasspaths') {
                              def compile = configurations.compileClasspath.incoming.files
                              def runtime = configurations.runtimeClasspath.incoming.files
                              inputs.files(compile, runtime)
                              doLast {
                                  compile.each { println 'COMPILE -> ' + it }
                                  runtime.each { println 'RUNTIME -> ' + it }
                              }
                          }
                          tasks.register('resolveUserdev') {
                              def resolved = probes.collectEntries { name, configuration -> [name, configuration.incoming.files] }
                              doLast {
                                  resolved.each { name, files -> files.each { println 'USERDEV ' + name + ' -> ' + it } }
                              }
                          }
                          """.formatted(version, userdevBody));
    }

}
