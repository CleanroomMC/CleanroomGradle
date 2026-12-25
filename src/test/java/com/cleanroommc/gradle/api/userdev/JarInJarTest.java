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

import com.cleanroommc.gradle.api.ext.JijExtension;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import org.gradle.api.artifacts.VersionConstraint;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.SourceSet;
import org.gradle.testfixtures.ProjectBuilder;

import net.minecraftforge.srgutils.IMappingFile;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.Manifest;

import static com.cleanroommc.gradle.JarFixture.MCP_TO_SRG;
import static com.cleanroommc.gradle.JarFixture.calling;
import static com.cleanroommc.gradle.JarFixture.jar;
import static org.assertj.core.api.Assertions.assertThat;

class JarInJarTest {

    @TempDir Path directory;

    private static VersionConstraint constraint(String required, String strict, String preferred) {
        return new VersionConstraint() {

            @Override
            public String getBranch() {
                return null;
            }

            @Override
            public String getRequiredVersion() {
                return required;
            }

            @Override
            public String getPreferredVersion() {
                return preferred;
            }

            @Override
            public String getStrictVersion() {
                return strict;
            }

            @Override
            public List<String> getRejectedVersions() {
                return List.of();
            }

            @Override
            public String getDisplayName() {
                return required;
            }

        };
    }

    private static Map<String, byte[]> modJson(String json) {
        return Map.of("mod.json", json.getBytes(StandardCharsets.UTF_8));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|',
            value = {
                    "1.2         |            |     | [1.2,)", "[1.2,2.0)   |            |     | [1.2,2.0)",
                    "            | 1.2        |     | [1.2]", "            | [1.2,2.0)  |     | [1.2,2.0)",
                    "            |            | 1.2 | [1.2,)", "]1.2,2.0[   |            |     | (1.2,2.0)",
                    "1.2.+       |            |     | [1.2,1.3)",
            })
    void translatesGradleConstraints(String required, String strict, String preferred, String expected) {
        var range = JarInJar.range(constraint(required == null ? "" : required, strict == null ? "" : strict,
                preferred == null ? "" : preferred));
        assertThat(range).isEqualTo(expected);
    }

    @Test
    void intersectsRanges() {
        assertThat(JarInJar.intersect(List.of("[1.0,)", "[1.5,3.0)", "(1.0,2.0]"))).isEqualTo("[1.5,2.0]");
        assertThat(JarInJar.intersect(List.of("[1.2]", "[1.0,)"))).isEqualTo("[1.2]");
        assertThat(JarInJar.intersect(List.of("[1.0,2.0)", "[2.0,)"))).isNull();
        assertThat(JarInJar.intersect(List.of())).isNull();
    }

    @Test
    void intersectsUnionRangesWithoutDroppingOtherConstraintsAndHandlesDotPlus() {
        assertThat(JarInJar.intersect(List.of("[2.0,3.0)", "[1.0,1.5],[2.0,2.5]"))).isEqualTo("[2.0,2.5]");
        assertThat(JarInJar.intersect(List.of("[3.0,4.0)", "[1.0,1.5],[2.0,2.5]"))).isNull();
        assertThat(JarInJar.range(constraint(".+", "", ""))).isNull();
    }

    @Test
    void checksVersionsAgainstBounds() {
        var range = JarInJar.Bound.parse("(1.0,2.0]");
        assertThat(range.contains("1.0")).isFalse();
        assertThat(range.contains("1.5")).isTrue();
        assertThat(range.contains("2.0")).isTrue();
        assertThat(range.contains("2.0.1")).isFalse();
        assertThat(JarInJar.Bound.parse("[1.0,)").contains("99")).isTrue();
        assertThat(JarInJar.Bound.parse("[1.2]").contains("1.2.0")).isTrue();
    }

    @Test
    void comparesVersionsLikeMaven() {
        assertThat(JarInJar.compareVersions("1.10", "1.9")).isPositive();
        assertThat(JarInJar.compareVersions("1.0", "1.0.0")).isZero();
        assertThat(JarInJar.compareVersions("1.0-rc1", "1.0")).isNegative();
        assertThat(JarInJar.compareVersions("1.0-alpha", "1.0-beta")).isNegative();
        assertThat(JarInJar.compareVersions("1.0.1", "1.0-sp")).isPositive();
    }

    @Test
    void writesMetadataAsManifests() {
        var text = JarInJar.manifestText(JarInJar.metadata("com.google.guava:failureaccess:1.0.2", "[1.0.1,)",
                List.of("com.google.guava:guava"), "8a6f"));
        assertThat(text).isEqualTo("Manifest-Version: 1.0\r\nMaven-Artifact: com.google.guava:failureaccess:1.0.2\r\n"
                        + "Version-Range: [1.0.1,)\r\nRequired-By: com.google.guava:guava\r\nSHA-256: 8a6f\r\n\r\n");
    }

    @Test
    void classifiesJarsByWhatTheyHold() throws IOException {
        var object = Map.of("a/A.class", calling("a/A", "java/lang/Object", "hashCode", "()I"));
        assertThat(scan("plain.jar", object, Map.of()).kind()).isEqualTo(JarInJar.Kind.LIBRARY);
        assertThat(scan("lib.jar", modJson("{\"id\":\"lib\",\"kind\":\"library\"}"),
                        Map.of()).kind()).isEqualTo(JarInJar.Kind.CLEANROOM_LIBRARY);
        assertThat(scan("mod.jar", modJson("{\"id\":\"mod\"}"),
                        Map.of()).kind()).isEqualTo(JarInJar.Kind.CLEANROOM_MOD);
        assertThat(scan("forge.jar", Map.of("mcmod.info", new byte[0]),
                        Map.of()).kind()).isEqualTo(JarInJar.Kind.FORGE_MOD);
        assertThat(scan("core.jar", modJson("{\"kind\":\"library\"}"), Map.of("FMLCorePlugin",
                                "a.B")).kind()).isEqualTo(JarInJar.Kind.COREMOD);
        assertThat(scan("agent.jar", Map.of(), Map.of("Premain-Class", "a.B")).agent()).isTrue();

        var loader = Map.of("a/A.class", calling("a/A", "java/lang/ClassLoader", "getSystemClassLoader",
                        "()Ljava/lang/ClassLoader;"));
        var scan = scan("loader.jar", loader, Map.of());
        assertThat(scan.systemLoader()).isTrue();
        assertThat(scan.leaf()).isFalse();
    }

    @Test
    void findsMcpNamesThroughTheMappings() throws IOException {
        var mappings = IMappingFile.load(new ByteArrayInputStream(MCP_TO_SRG.getBytes(StandardCharsets.UTF_8)));
        var mcp = Map.of("a/A.class", calling("a/A", "net/minecraft/Block", "getName", "()Ljava/lang/String;"));
        var srg = Map.of("a/A.class", calling("a/A", "net/minecraft/Block", "func_1_a", "()Ljava/lang/String;"));
        var mcpScan = JarInJar.scan(file("mcp.jar", mcp, Map.of()), mappings);
        assertThat(mcpScan.mcpNamed()).isTrue();
        assertThat(mcpScan.leaf()).isTrue();
        assertThat(JarInJar.scan(file("srg.jar", srg, Map.of()), mappings).mcpNamed()).isFalse();
    }

    @Test
    void listForRunUsesExistingClassesDirectoryWhenJavaOutputIsAbsent() throws IOException {
        var projectDir = this.directory.resolve("scala-mod");
        var project = ProjectBuilder.builder().withProjectDir(projectDir.toFile()).build();
        project.getPluginManager().apply("scala");
        project.getPluginManager().apply("com.cleanroommc.cleanroomgradle");

        var lib = file("demo-lib-1.0.0.jar",
                modJson("{\"id\":\"demo_lib\",\"version\":\"1.0.0\",\"kind\":\"library\"}"), Map.of());
        project.getDependencies().add(JarInJar.CONFIGURATION, project.files(lib));

        var main = project.getExtensions()
                .getByType(JavaPluginExtension.class)
                .getSourceSets()
                .named(SourceSet.MAIN_SOURCE_SET_NAME);
        var scalaClasses = projectDir.resolve("build/classes/scala/main");
        Files.createDirectories(scalaClasses);
        // Keep build/classes/java/main absent, matching a pure Scala/Kotlin mod
        var javaClasses = main.get().getJava().getClassesDirectory().get().getAsFile().toPath();
        assertThat(javaClasses).doesNotExist();

        var emptyGraph = project.getConfigurations().create("emptyUserdev");
        var extension = project.getObjects().newInstance(JijExtension.class);
        var jarInJar = new JarInJar(project, extension,
                emptyGraph.getIncoming().getResolutionResult().getRootComponent());
        var run = project.getTasks().register("runDev", JavaExec.class).get();
        run.classpath(scalaClasses.toFile(), lib);
        var mappingsFile = this.directory.resolve("mcp2srg.tsrg");
        Files.writeString(mappingsFile, MCP_TO_SRG);
        var listFile = project.getLayout().getBuildDirectory().file("jij.mf");
        jarInJar.listForRun(run, main, listFile, project.files(mappingsFile));

        run.getActions().getFirst().execute(run);

        try (var in = Files.newInputStream(listFile.get().getAsFile().toPath())) {
            var manifest = new Manifest(in);
            var section = manifest.getEntries().get(lib.getAbsolutePath());
            assertThat(section).isNotNull();
            assertThat(section.getValue("Parent")).isEqualTo(scalaClasses.toAbsolutePath().toString());
        }
    }

    private JarInJar.Scan scan(String name, Map<String, byte[]> entries, Map<String, String> attributes)
            throws IOException {
        return JarInJar.scan(file(name, entries, attributes), null);
    }

    private File file(String name, Map<String, byte[]> entries, Map<String, String> attributes) throws IOException {
        return Files.write(this.directory.resolve(name), jar(entries, attributes)).toFile();
    }

}
