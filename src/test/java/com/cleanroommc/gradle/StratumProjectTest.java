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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.tools.ToolProvider;

import static org.assertj.core.api.Assertions.assertThat;

class StratumProjectTest extends BaseFunctionalTest {

    private static final String PLUGINS = """
                                          plugins {
                                              id 'com.cleanroommc.cleanroomgradle'
                                          }
                                          version = '1.0.0'
                                          """;

    @Test
    void theStratumBlockBuildsAJarOfDataAndAssets() throws IOException {
        buildScript(PLUGINS
                        + """
                          cleanroom {
                              stratum {
                                  id = 'examplepack'
                                  name = 'Example Pack'
                                  priority = 10
                              }
                          }
                          """);
        resource("data/examplepack/recipes/stone.json", "{}");
        resource("assets/examplepack/textures/stone.png", "png");

        var output = this.project.runner("build").build().getOutput();

        assertThat(output).doesNotContain("> Task :compileJava", "> Task :downloadAssets");
        try (var zip = new ZipFile(jar().toFile())) {
            assertThat(zip.stream()
                            .map(ZipEntry::getName)
                            .filter(name -> !name.endsWith("/"))).containsExactlyInAnyOrder("META-INF/MANIFEST.MF",
                    "stratum.json", "data/examplepack/recipes/stone.json", "assets/examplepack/textures/stone.png");
        }
        assertThat(entry("stratum.json")).isEqualTo("""
                                                    {
                                                      "schema": 1,
                                                      "id": "examplepack",
                                                      "version": "1.0.0",
                                                      "name": "Example Pack",
                                                      "priority": 10
                                                    }
                                                    """);
        PluginBuild.reused(this.project.runner("build").build().getOutput());
    }

    @Test
    void aHandWrittenStratumJsonHasItsVersionExpanded() throws IOException {
        buildScript(PLUGINS + "cleanroom.stratum { }\n");
        resource("stratum.json", "{\"id\": \"examplepack\", \"version\": \"${version}\"}");

        this.project.runner("jar").build();

        assertThat(entry("stratum.json")).isEqualTo("{\"id\": \"examplepack\", \"version\": \"1.0.0\"}");
    }

    @Test
    void aStratumJarWithCodeOrModJsonFails() throws IOException {
        buildScript(PLUGINS + "cleanroom.stratum { }\n");
        resource("mod.json", "{}");
        var type = new ClassWriter(0);
        type.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "example/A", null, "java/lang/Object", null);
        var file = this.projectDir.resolve("src/main/resources/example/A.class");
        Files.createDirectories(file.getParent());
        Files.write(file, type.toByteArray());

        var output = this.project.runner("jar").buildAndFail().getOutput();

        assertThat(output)
                .contains("test-project-1.0.0.jar holds no stratum.json")
                .contains("test-project-1.0.0.jar holds mod.json")
                .contains("test-project-1.0.0.jar holds 1 class");
        this.project.assertProblem("jar-content");
    }

    @Test
    void theJavaPluginFails() throws IOException {
        buildScript("""
                    plugins {
                        id 'java'
                        id 'com.cleanroommc.cleanroomgradle'
                    }
                    cleanroom.stratum { }
                    """);

        assertThat(this.project
                        .runner("help")
                        .buildAndFail()
                        .getOutput()).contains("is a stratum, which holds no code, and applies the java plugin");
    }

    @Test
    void runsTheBuiltPackOnBothSidesWithoutJava() throws IOException {
        var version = "0.8.0-alpha";
        buildScript(PLUGINS + UserdevFixture.PREAMBLE + "cleanroom.stratum('" + version
                        + "') { id = 'examplepack' }\n");
        resource("data/examplepack/recipes/stone.json", "{}");
        var source = this.projectDir.resolve("Launch.java");
        Files.writeString(source,
                """
                package net.minecraft.launchwrapper;
                public class Launch {
                    public static void main(String[] args) {
                        System.out.println("TWEAKER " + java.util.List.of(args));
                        System.out.println("PACK " + Launch.class.getResource("/stratum.json"));
                    }
                }
                """);
        assertThat(ToolProvider.getSystemJavaCompiler()
                        .run(null, null, null, "-d", this.projectDir.toString(), source.toString())).isZero();
        var fixture = new UserdevFixture.Spec();
        var launchClass = "net/minecraft/launchwrapper/Launch.class";
        fixture.loaderClasses.put(launchClass, Files.readAllBytes(this.projectDir.resolve(launchClass)));
        var args = this.project.userdevModuleArgs(version, "runClient", "runServer", "--offline", "-x",
                "downloadAssets");
        UserdevFixture.seed(this.projectDir, version, fixture);
        this.project.seedLauncherMeta(this.projectDir.resolve(UserdevFixture.CACHE_DIRECTORY), "1.12.2",
                "{\"id\":\"1.12.2\",\"assetIndex\":{\"id\":\"1.12\"},\"libraries\":[]}");
        Files.createDirectories(this.projectDir.resolve(UserdevFixture.CACHE_DIRECTORY
                        + "/versions/1.12.2/natives/vanilla"));
        var server = Files.createDirectories(this.projectDir.resolve("run/server"));
        Files.writeString(server.resolve("eula.txt"), "eula=true\n");
        Files.writeString(server.resolve("server.properties"), "online-mode=false\n");

        var output = this.project.runner(args).build().getOutput();

        assertThat(output).contains("FMLTweaker", "FMLServerTweaker", "test-project-1.0.0.jar!/stratum.json");
        assertThat(output).doesNotContain("> Task :compileJava");
        PluginBuild.reused(this.project.runner(args).build().getOutput());
    }

    @Test
    void stratumRunsRequireCleanroom08() throws IOException {
        buildScript(PLUGINS + "cleanroom.stratum('0.7.17-alpha') { id = 'examplepack' }\n");

        var args = this.project.userdevModuleArgs("0.7.17-alpha", "help", "--offline");
        assertThat(this.project
                        .runner(args)
                        .buildAndFail()
                        .getOutput()).contains("Running a stratum requires Cleanroom 0.8.0 or newer. Selected "
                        + "Cleanroom 0.7.17-alpha.");
    }

    @ParameterizedTest
    @ValueSource(strings = { "0.8.0", "0.7.17-alpha" })
    void aUserdevProjectNeedsCleanroom08ToConsumeTheStratum(String version) throws IOException {
        Files.writeString(this.projectDir.resolve("settings.gradle"), "\ninclude 'pack'\n", StandardOpenOption.APPEND);
        Files.createDirectories(this.projectDir.resolve("pack"));
        Files.writeString(this.projectDir.resolve("pack/build.gradle"),
                PLUGINS + "cleanroom.stratum { id = 'examplepack' }\n");
        this.project.build(UserdevFixture.PREAMBLE
                        + """
                          dependencies {
                              implementation cleanroom.userdev('%s')
                              runtimeOnly project(':pack')
                          }
                          tasks.register('printRunClasspath') {
                              def classpath = tasks.named('runClient').map { it.classpath }
                              doLast {
                                  classpath.get().each { println 'RUN -> ' + it.name }
                              }
                          }
                          """.formatted(version));

        var runner = this.project.runner(this.project.userdevModuleArgs(version, "printRunClasspath", "--offline"));
        if (version.equals("0.8.0")) {
            assertThat(runner.build().getOutput()).contains("RUN -> pack-1.0.0.jar");
        } else {
            assertThat(runner.buildAndFail().getOutput()).contains("stratumElements", "com.cleanroommc.strata");
        }
    }

    private Path jar() {
        return this.projectDir.resolve("build/libs/test-project-1.0.0.jar");
    }

    private void buildScript(String script) throws IOException {
        Files.writeString(this.projectDir.resolve("build.gradle"), script);
    }

    private void resource(String path, String content) throws IOException {
        var file = this.projectDir.resolve("src/main/resources").resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private String entry(String name) throws IOException {
        try (var zip = new ZipFile(jar().toFile())) {
            var entry = zip.getEntry(name);
            assertThat(entry).as(() -> name + " is missing from " + jar()).isNotNull();
            try (var stream = zip.getInputStream(entry)) {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
    }

}
