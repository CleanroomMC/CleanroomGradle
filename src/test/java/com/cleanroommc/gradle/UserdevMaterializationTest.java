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
        assertThat(entries(onClasspath(output, "COMPILE",
                "cleanroom-userdev.jar"))).containsExactly("com/cleanroommc/Loader.class");
        assertThat(entries(onClasspath(output, "RUNTIME", "cleanroom-userdev.jar"))).isEqualTo(full);
        var resolved = resolvedFiles(output);
        assertThat(entries(file(resolved, "LOADER"))).as("a request without a visibility").isEqualTo(full);
        assertThat(entries(file(resolved, "SOURCES")))
                .contains("com/cleanroommc/Loader.java")
                .doesNotContain("com/cleanroommc/Hook.java");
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
        Files.write(libs.resolve("library.jar"),
                JarFixture.jar(Map.of("net/test/Library.class",
                                JarFixture.classBytes("net/test/Library", "java/lang/Object")),
                        Map.of()));
        var other = libs.resolve("other.jar");
        Files.write(other,
                JarFixture.jar(Map.of("net/test/Other.class",
                                JarFixture.classBytes("net/test/Other", "java/lang/Object")),
                        Map.of()));
        var module = Files.createDirectories(this.projectDir.resolve("repo/net/test/marked/1.0"));
        Files.write(module.resolve("marked-1.0.jar"),
                JarFixture.jar(Map.of("net/test/Marked.class",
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
