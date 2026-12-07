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

import com.cleanroommc.gradle.api.util.IO;
import com.cleanroommc.gradle.api.util.ModJar;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Comparator;
import java.util.GregorianCalendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static com.cleanroommc.gradle.JarFixture.MCP_TO_SRG;
import static com.cleanroommc.gradle.JarFixture.calling;
import static com.cleanroommc.gradle.JarFixture.classBytes;
import static com.cleanroommc.gradle.JarFixture.jar;
import static org.assertj.core.api.Assertions.assertThat;

class JarInJarBuildTest extends BaseFunctionalTest {

    private static final String VERSION = "0.8.0";
    private static final String OUTER = "build/libs/test-project-1.0.jar";

    private static Map<String, byte[]> classes(String... names) {
        var entries = new LinkedHashMap<String, byte[]>();
        for (var name : names) {
            entries.put(name + ".class", classBytes(name, "java/lang/Object"));
        }
        return entries;
    }

    private static String metadata(ZipFile jar, String entry) throws IOException {
        try (var input = jar.getInputStream(jar.getEntry(entry + ".meta"))) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** A jar entry nested under {@code net.test:<artifact>:1.0}, with its metadata file. */
    private static Map<String, byte[]> nested(String artifact, byte[] jar, String... attributes) {
        var path = "META-INF/jij/net.test/" + artifact + "-1.0.jar";
        var metadata = new StringBuilder("Manifest-Version: 1.0\r\nMaven-Artifact: net.test:" + artifact + ":1.0\r\n");
        for (var attribute : attributes) {
            metadata.append(attribute).append("\r\n");
        }
        return Map.of(path, jar, path + ".meta", metadata.append("\r\n").toString().getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, byte[]> modJson(String json) {
        return Map.of("mod.json", json.getBytes(StandardCharsets.UTF_8));
    }

    private static void pom(Path file, String artifact, String version, String dependencies) throws IOException {
        Files.writeString(file,
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <project><modelVersion>4.0.0</modelVersion><groupId>net.test</groupId>
                <artifactId>%s</artifactId><version>%s</version><dependencies>%s</dependencies></project>
                """.formatted(artifact, version, dependencies));
    }

    @Test
    void nestsTheRuntimeGraphStoredWithMetadata() throws IOException {
        var dependency = module("dep", "2.0", jar(classes("net/test/dep/Dep"), Map.of()));
        var library = module("lib", "1.0", jar(classes("net/test/lib/Lib"), Map.of()), "net.test:dep:2.0",
                "com.cleanroommc:fixture-library:2");
        module("excluded", "1.0", jar(classes("net/test/excluded/Excluded"), Map.of()));
        module("root", "1.0", jar(classes("net/test/root/Root"), Map.of()), "net.test:excluded:1.0");
        workspace("""
                  dependencies {
                      jij 'net.test:lib:1.0'
                      jij('net.test:root:1.0') { transitive = false }
                  }
                  tasks.register('printRuntime') {
                      def files = configurations.runtimeClasspath.incoming.files
                      doLast { files.each { println 'RUNTIME ' + it.name } }
                  }
                  """);

        var arguments = args("reobfJar", "printRuntime");
        var result = this.project.runner(arguments).build();
        var output = result.getOutput();
        assertThat(output).as(output).contains("RUNTIME fixture-library-1.jar").doesNotContain("fixture-library-2");
        assertThat(output).as(output).contains("but Cleanroom ships 1");

        try (var outer = new ZipFile(this.projectDir.resolve(OUTER).toFile())) {
            var names = outer.stream().map(ZipEntry::getName).filter(name -> name.startsWith("META-INF/jij/")).toList();
            assertThat(names).containsExactly("META-INF/jij/", "META-INF/jij/net.test/",
                    "META-INF/jij/net.test/dep-2.0.jar", "META-INF/jij/net.test/dep-2.0.jar.meta",
                    "META-INF/jij/net.test/lib-1.0.jar", "META-INF/jij/net.test/lib-1.0.jar.meta",
                    "META-INF/jij/net.test/root-1.0.jar", "META-INF/jij/net.test/root-1.0.jar.meta");
            var time = new GregorianCalendar(1980, Calendar.FEBRUARY, 1, 0, 0, 0).getTimeInMillis();
            for (var name : names) {
                var entry = outer.getEntry(name);
                assertThat(entry.getTime()).as(name).isEqualTo(time);
                if (!entry.isDirectory()) {
                    assertThat(entry.getMethod()).as(name).isEqualTo(ZipEntry.STORED);
                }
            }
            try (var nested = outer.getInputStream(outer.getEntry("META-INF/jij/net.test/lib-1.0.jar"))) {
                assertThat(nested.readAllBytes()).isEqualTo(Files.readAllBytes(library));
            }
            var attributes = new Manifest(new ByteArrayInputStream(metadata(outer,
                            "META-INF/jij/net.test/dep-2.0.jar").getBytes(StandardCharsets.UTF_8))).getMainAttributes();
            assertThat(attributes.getValue("Maven-Artifact")).isEqualTo("net.test:dep:2.0");
            assertThat(attributes.getValue("Version-Range")).isEqualTo("[2.0,)");
            assertThat(attributes.getValue("Required-By")).isEqualTo("net.test:lib");
            assertThat(attributes.getValue("SHA-256")).isEqualTo(IO.sha256Hex(dependency));
            assertThat(metadata(outer, "META-INF/jij/net.test/lib-1.0.jar"))
                    .contains("Version-Range: [1.0,)")
                    .contains("Required-By: com.example:test-project");
        }

        var second = this.project.runner(arguments).build().getOutput();
        PluginBuild.reused(second);
        assertThat(second).as(second).contains(":reobfJar UP-TO-DATE");
    }

    @Test
    void rejectsModsDirectlyAndSkipsThemTransitively() throws IOException {
        var entries = new LinkedHashMap<>(classes("net/test/mod/Mod"));
        entries.putAll(modJson("{\"id\":\"some_mod\",\"version\":\"1.0\"}"));
        module("mod", "1.0", jar(entries, Map.of()));
        module("lib", "1.0", jar(classes("net/test/lib/Lib"), Map.of()), "net.test:mod:1.0");
        workspace("dependencies { jij 'net.test:mod:1.0' }");

        var failure = this.project.runner(args("reobfJar")).buildAndFail().getOutput();
        assertThat(failure).as(failure).contains("is a Cleanroom mod, and Jar-in-Jar only carries libraries");
        this.project.assertProblem("jij-not-library");

        workspace("dependencies { jij 'net.test:lib:1.0' }");
        var output = this.project.runner(args("reobfJar")).build().getOutput();
        assertThat(output).as(output).contains("so it and its dependencies are not nested");
        try (var outer = new ZipFile(this.projectDir.resolve(OUTER).toFile())) {
            assertThat(outer.getEntry("META-INF/jij/net.test/lib-1.0.jar")).isNotNull();
            assertThat(outer.getEntry("META-INF/jij/net.test/mod-1.0.jar")).isNull();
        }
    }

    @Test
    void failsOnAnAgentUntilItIsAcknowledged() throws IOException {
        module("agent", "1.0", jar(classes("net/test/agent/Agent"), Map.of("Premain-Class", "net.test.agent.Agent")));
        workspace("dependencies { jij 'net.test:agent:1.0' }");

        var failure = this.project.runner(args("reobfJar")).buildAndFail().getOutput();
        assertThat(failure).as(failure).contains("is a Java agent");
        this.project.assertProblem("jij-agent");

        workspace("""
                  dependencies { jij 'net.test:agent:1.0' }
                  cleanroom.jij { acknowledgeAgent 'net.test:agent' }
                  """);
        this.project.runner(args("reobfJar")).build();
    }

    @Test
    void failsOnALibraryCleanroomShips() throws IOException {
        workspace("dependencies { jij 'com.cleanroommc:fixture-library:1' }");

        var failure = this.project.runner(args("reobfJar")).buildAndFail().getOutput();
        assertThat(failure).as(failure).contains("ships with Cleanroom at 1");
        this.project.assertProblem("jij-game-library");
    }

    @Test
    void givesPlainFilesTheDeclaredIdentityAndFailsWithoutOne() throws IOException {
        libs();
        workspace("dependencies { jij cleanroom.jij.file('libs/x.jar', 'com.foo:x:1.2') }");

        this.project.runner(args("reobfJar")).build();
        try (var outer = new ZipFile(this.projectDir.resolve(OUTER).toFile())) {
            assertThat(metadata(outer, "META-INF/jij/com.foo/x-1.2.jar"))
                    .contains("Maven-Artifact: com.foo:x:1.2")
                    .contains("Version-Range: [1.2,)");
        }

        workspace("dependencies { jij files('libs/y.jar') }");
        var failure = this.project.runner(args("reobfJar")).buildAndFail().getOutput();
        assertThat(failure).as(failure).contains("y.jar has no identity").contains("cleanroom.jij.file");
        this.project.assertProblem("jij-identity");
    }

    @Test
    void failsWhenANestedJarIsAlsoShaded() throws IOException {
        var library = module("lib", "1.0", jar(classes("net/test/lib/Lib"), Map.of()));
        workspace("""
                  dependencies { jij 'net.test:lib:1.0' }
                  tasks.named('jar') { from(zipTree('%s')) { exclude 'META-INF/**' } }
                  """.formatted(library.toString().replace('\\', '/')));

        var failure = this.project.runner(args("reobfJar")).buildAndFail().getOutput();
        assertThat(failure).as(failure).contains("already holds net/test/lib/Lib.class");
        this.project.assertProblem("jij-shaded");
    }

    @Test
    void nestsSubprojectsAndTheReobfJarOfUserdevOnes() throws IOException {
        plainProject();
        Files.writeString(this.projectDir.resolve("settings.gradle"), "include 'library'\n", StandardOpenOption.APPEND);
        var library = Files.createDirectories(this.projectDir.resolve("library/src/main/java/library"));
        Files.writeString(library.resolve("Library.java"), "package library; public class Library { }");
        Files.writeString(Files.createDirectories(this.projectDir.resolve("library/src/main/resources"))
                        .resolve("mod.json"),
                "{\"id\":\"library\",\"version\":\"1.0\",\"kind\":\"library\"}");
        Files.writeString(this.projectDir.resolve("library/build.gradle"),
                """
                plugins {
                    id 'java'
                    id 'com.cleanroommc.cleanroomgradle'
                }
                group = 'com.example'
                version = '1.0'
                java.toolchain.languageVersion = JavaLanguageVersion.of(25)
                cleanroom.caches.directory = rootProject.file('%s')
                deobf.renamerClasspath.setFrom(rootProject.files('%s'))
                dependencies { implementation cleanroom.userdev('%s') }
                """.formatted(UserdevFixture.CACHE_DIRECTORY, UserdevFixture.RENAMER_JAR, VERSION));
        workspace("dependencies { jij project(':plain'); jij project(':library') }");

        var output = this.project.runner(args("reobfJar")).build().getOutput();
        assertThat(output).as(output).contains(":library:reobfJar");
        try (var outer = new ZipFile(this.projectDir.resolve(OUTER).toFile())) {
            assertThat(metadata(outer,
                    "META-INF/jij/com.example/plain-1.0.jar")).contains("Maven-Artifact: com.example:plain:1.0");
            try (var nested = outer.getInputStream(outer.getEntry("META-INF/jij/com.example/library-1.0.jar"))) {
                assertThat(nested.readAllBytes()).isEqualTo(Files.readAllBytes(
                        this.projectDir.resolve("library/build/libs/library-1.0.jar")));
            }
        }
    }

    @Test
    void runsHandTheNestedJarsToBedrock() throws IOException {
        module("lib", "1.0", jar(classes("net/test/lib/Lib"), Map.of()));

        var output = runClient("dependencies { jij 'net.test:lib:1.0' }");
        assertThat(output)
                .as(output)
                .containsPattern("Name: \\S*lib-1\\.0\\.jar")
                .containsPattern("Parent: \\S*build/classes/java/main")
                .contains("Maven-Artifact: net.test:lib:1.0")
                .contains("Required-By: com.example:test-project")
                .doesNotContain("SHA-256");
    }

    @Test
    void runsListWhatDeobfuscatedJarsNest() throws IOException {
        var inner = jar(classes("net/test/inner/Inner"), Map.of());
        var library = new LinkedHashMap<>(classes("net/test/outer/Outer"));
        library.putAll(modJson("{\"id\":\"outer\",\"version\":\"1.0\",\"kind\":\"library\"}"));
        library.putAll(nested("inner", inner, "SHA-256: 00"));
        module("outer", "1.0", jar(library, Map.of()));
        var mod = new LinkedHashMap<>(classes("net/test/mod/Mod"));
        mod.putAll(modJson("{\"id\":\"mod\",\"version\":\"1.0\"}"));
        mod.putAll(nested("bundled", inner, "Required-By: mod"));
        module("mod", "1.0", jar(mod, Map.of()));

        var output = runClient("dependencies { jij deobf('net.test:outer:1.0'); runtimeOnly "
                        + "deobf('net.test:mod:1.0') }");
        assertThat(output)
                .as(output)
                .containsPattern("Name: \\S*outer-1\\.0-deobf\\.jar\\s+Parent: \\S*build/classes/java/main")
                .containsPattern("Name: \\S*outer-1\\.0-deobf\\.jij/net\\.test/inner-1\\.0\\.jar\\s+Parent: "
                                + "\\S*outer-1\\.0-deobf\\.jar")
                .containsPattern("Name: \\S*mod-1\\.0-deobf\\.jij/net\\.test/bundled-1\\.0\\.jar\\s+Parent: "
                                + "\\S*mod-1\\.0-deobf\\.jar")
                .contains("Maven-Artifact: net.test:bundled:1.0")
                .contains("Required-By: mod")
                .doesNotContainPattern("Name: \\S*/outer-1\\.0\\.jar")
                .doesNotContain("SHA-256");
    }

    @Test
    void nestsClassifiedAndUniqueSnapshotArtifactsUnderTheirOwnKeys() throws IOException {
        var directory = module("lib", "1.0", jar(classes("net/test/lib/Lib"), Map.of())).getParent();
        Files.write(directory.resolve("lib-1.0-all.jar"), jar(classes("net/test/lib/All"), Map.of()));
        snapshot("snap", "1.0", "20260101.120000", 1, jar(classes("net/test/snap/Snap"), Map.of()));
        workspace("dependencies { jij 'net.test:lib:1.0:all'; jij 'net.test:snap:1.0-SNAPSHOT' }");

        this.project.runner(args("reobfJar")).build();
        try (var outer = new ZipFile(this.projectDir.resolve(OUTER).toFile())) {
            assertThat(metadata(outer,
                    "META-INF/jij/net.test/lib-1.0-all.jar")).contains("Maven-Artifact: net.test:lib:1.0:all");
            assertThat(metadata(outer, "META-INF/jij/net.test/snap-1.0-SNAPSHOT.jar")).contains("Maven-Artifact: "
                            + "net.test:snap:1.0-SNAPSHOT");
        }
    }

    @Test
    void nestsTheSrgJarOfADeobfDependencyAndCompilesAgainstMcp() throws IOException {
        var raw = module("srglib", "1.0", jar(classes("net/test/srglib/SrgLib"), Map.of()));
        workspace("""
                  dependencies { jij deobf('net.test:srglib:1.0') }
                  tasks.register('printCompile') {
                      def files = configurations.compileClasspath.incoming.files
                      doLast { files.each { println 'COMPILE ' + it.name } }
                  }
                  """);

        var output = this.project.runner(args("reobfJar", "printCompile")).build().getOutput();
        assertThat(output).as(output).contains("COMPILE srglib-1.0-deobf.jar").doesNotContain("COMPILE srglib-1.0.jar");
        try (var outer = new ZipFile(this.projectDir.resolve(OUTER).toFile()); var nested = outer.getInputStream(
                outer.getEntry("META-INF/jij/net.test/srglib-1.0.jar"))) {
            assertThat(nested.readAllBytes()).isEqualTo(Files.readAllBytes(raw));
        }
    }

    @Test
    void nestsTheOriginalJarOfAnAccessTransformedDependency() throws IOException {
        var raw = module("atlib", "1.0", jar(classes("net/test/atlib/AtLib"), Map.of()));
        Files.writeString(this.projectDir.resolve("mod_at.cfg"), "public net.test.atlib.AtLib");
        workspace("""
                  dependencies { jij accessTransform('net.test:atlib:1.0') }
                  tasks.register('printCompile') {
                      def files = configurations.compileClasspath.incoming.files
                      doLast { files.each { println 'COMPILE ' + it } }
                  }
                  """);
        var build = this.projectDir.resolve("build.gradle");
        Files.writeString(build,
                Files.readString(build)
                        .replace("cleanroom.userdev('%s')".formatted(VERSION),
                                "cleanroom.userdev('%s') { accessTransformers.from('mod_at.cfg') }".formatted(VERSION)));

        var output = this.project.runner(args("reobfJar", "printCompile")).build().getOutput();
        var compiled = output.lines()
                .filter(line -> line.startsWith("COMPILE ") && line.endsWith("atlib-1.0.jar"))
                .map(line -> Path.of(line.substring("COMPILE ".length())))
                .findFirst()
                .orElseThrow(() -> new AssertionError(output));
        try (var zip = new ZipFile(compiled.toFile())) {
            assertThat(zip.getEntry("access-transformed.txt")).as("the compiled against copy").isNotNull();
        }
        try (var outer = new ZipFile(this.projectDir.resolve(OUTER).toFile()); var nested = outer.getInputStream(
                outer.getEntry("META-INF/jij/net.test/atlib-1.0.jar"))) {
            assertThat(nested.readAllBytes()).isEqualTo(Files.readAllBytes(raw));
        }
    }

    @Test
    void failsOnAnMcpNamedLibrary() throws IOException {
        var uses = calling("net/test/mcp/Uses", "net/minecraft/Block", "getName", "()Ljava/lang/String;");
        module("mcplib", "1.0", jar(Map.of("net/test/mcp/Uses.class", uses), Map.of()));
        Files.writeString(this.projectDir.resolve("mcp2srg.tsrg"), MCP_TO_SRG);
        workspace("""
                  dependencies { jij 'net.test:mcplib:1.0' }
                  tasks.named('reobfJar') { map.setFrom(file('mcp2srg.tsrg')) }
                  """);

        var failure = this.project.runner(args("reobfJar")).buildAndFail().getOutput();
        assertThat(failure).as(failure).contains("references Minecraft by MCP names");
        this.project.assertProblem("jij-mcp-named");
    }

    @Test
    void warnsOnSharedClassesAndTheOtherSide() throws IOException {
        module("first", "1.0", jar(classes("net/test/shared/Shared"), Map.of()));
        module("second", "1.0", jar(classes("net/test/shared/Shared"), Map.of("ModSide", "SERVER")));
        Files.writeString(Files.createDirectories(this.projectDir.resolve("src/main/resources")).resolve("mod.json"),
                "{\"id\":\"testmod\",\"version\":\"1.0\",\"side\":\"client\"}");
        workspace("dependencies { jij 'net.test:first:1.0'; jij 'net.test:second:1.0' }");

        var output = this.project.runner(args("reobfJar")).build().getOutput();
        assertThat(output)
                .as(output)
                .contains("hold the same classes, such as net/test/shared/Shared.class")
                .contains("is for the server side, but test-project-1.0.jar is for the client side");
    }

    @Test
    void failsWhenTwoJarsNestUnderOneKey() throws IOException {
        libs();
        workspace("""
                  dependencies {
                      jij cleanroom.jij.file('libs/x.jar', 'com.foo:x:1.2')
                      jij cleanroom.jij.file('libs/y.jar', 'com.foo:x:1.2')
                  }
                  """);

        var failure = this.project.runner(args("reobfJar")).buildAndFail().getOutput();
        assertThat(failure).as(failure).contains("both nest as com.foo:x");
        this.project.assertProblem("jij-clash");
    }

    @Test
    void failsWhenTheNestedVersionIsOutsideWhatItsRequestersAccept() throws IOException {
        module("dep", "0.9", jar(classes("net/test/dep/Dep"), Map.of()));
        module("dep", "1.0", jar(classes("net/test/dep/Dep"), Map.of()));
        module("lib", "1.0", jar(classes("net/test/lib/Lib"), Map.of()), "net.test:dep:1.0");
        workspace("""
                  dependencies { jij 'net.test:lib:1.0' }
                  configurations.configureEach { resolutionStrategy.force 'net.test:dep:0.9' }
                  """);

        var failure = this.project.runner(args("reobfJar")).buildAndFail().getOutput();
        assertThat(failure).as(failure).contains("net.test:dep resolved to 0.9").contains("asks for [1.0,)");
        this.project.assertProblem("jij-range");
    }

    @Test
    void warnsWhenALeafDependsOnWhatIsNotNested() throws IOException {
        module("dep", "1.0", jar(classes("net/test/dep/Dep"), Map.of()));
        module("carried", "1.0", jar(classes("net/test/carried/Carried"), Map.of()));
        var game = Map.of("net/test/game/Game.class", classBytes("net/test/game/Game", "net/minecraft/Block"));
        module("game", "1.0", jar(game, Map.of()), "net.test:dep:1.0");
        var nester = new LinkedHashMap<>(classes("net/test/nester/Nester"));
        nester.putAll(nested("carried", jar(classes("net/test/carried/Carried"), Map.of())));
        module("nester", "1.0", jar(nester, Map.of()), "net.test:carried:1.0");
        workspace("dependencies { jij 'net.test:game:1.0'; jij 'net.test:nester:1.0' }");

        var output = this.project.runner(args("reobfJar")).build().getOutput();
        assertThat(output)
                .as(output)
                .contains("net.test:game:1.0 depends on net.test:dep:1.0, which is not nested")
                .doesNotContain("depends on net.test:carried:1.0");
        try (var outer = new ZipFile(this.projectDir.resolve(OUTER).toFile())) {
            assertThat(outer.getEntry("META-INF/jij/net.test/dep-1.0.jar")).isNull();
            assertThat(outer.getEntry("META-INF/jij/net.test/carried-1.0.jar")).isNull();
        }
    }

    @Test
    void honoursExcludes() throws IOException {
        module("dep", "1.0", jar(classes("net/test/dep/Dep"), Map.of()));
        module("kept", "1.0", jar(classes("net/test/kept/Kept"), Map.of()));
        module("lib", "1.0", jar(classes("net/test/lib/Lib"), Map.of()), "net.test:dep:1.0", "net.test:kept:1.0");
        workspace("dependencies { jij('net.test:lib:1.0') { exclude module: 'dep' } }");

        this.project.runner(args("reobfJar")).build();
        try (var outer = new ZipFile(this.projectDir.resolve(OUTER).toFile())) {
            assertThat(outer.getEntry("META-INF/jij/net.test/kept-1.0.jar")).isNotNull();
            assertThat(outer.getEntry("META-INF/jij/net.test/dep-1.0.jar")).isNull();
        }
    }

    @Test
    void restoresReobfJarFromTheBuildCacheWithItsNestedJars() throws IOException {
        module("lib", "1.0", jar(classes("net/test/lib/Lib"), Map.of()));
        module("lib", "2.0", jar(classes("net/test/lib/Lib", "net/test/lib/Added"), Map.of()));
        workspace("dependencies { jij 'net.test:lib:1.0' }");
        var arguments = args("reobfJar", "--build-cache");

        this.project.runner(arguments).build();
        deleteBuildDirectory();
        var restored = this.project.runner(arguments).build().getOutput();
        assertThat(restored).as(restored).contains(":reobfJar FROM-CACHE");
        try (var outer = new ZipFile(this.projectDir.resolve(OUTER).toFile())) {
            assertThat(outer.getEntry("META-INF/jij/net.test/lib-1.0.jar")).isNotNull();
        }

        workspace("dependencies { jij 'net.test:lib:2.0' }");
        deleteBuildDirectory();
        var changed = this.project.runner(arguments).build().getOutput();
        assertThat(changed).as(changed).doesNotContain(":reobfJar FROM-CACHE");
        try (var outer = new ZipFile(this.projectDir.resolve(OUTER).toFile())) {
            assertThat(outer.getEntry("META-INF/jij/net.test/lib-2.0.jar")).isNotNull();
            assertThat(outer.getEntry("META-INF/jij/net.test/lib-1.0.jar")).isNull();
        }
    }

    @Test
    void digestsTheJarAfterNesting() throws IOException {
        module("lib", "1.0", jar(classes("net/test/lib/Lib"), Map.of()));
        var resources = Files.createDirectories(this.projectDir.resolve("src/main/resources"));
        Files.writeString(resources.resolve("mod.json"),
                "{\"id\": \"examplemod\", \"version\": \"${version}\", \"checkForTamper\": true}");
        workspace("dependencies { jij 'net.test:lib:1.0' }");

        this.project.runner(args("reobfJar")).build();
        var outer = this.projectDir.resolve(OUTER);
        try (var zip = new ZipFile(outer.toFile())) {
            assertThat(zip.getEntry("META-INF/jij/net.test/lib-1.0.jar")).isNotNull();
            try (var digest = zip.getInputStream(zip.getEntry(ModJar.DIGEST_FILE))) {
                assertThat(new String(digest.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(ModJar.digest(outer));
            }
        }
    }

    @Test
    void marksDirectDependenciesOptionalInThePom() throws IOException {
        module("lib", "1.0", jar(classes("net/test/lib/Lib"), Map.of()));
        plainProject();
        workspace("""
                  apply plugin: 'maven-publish'
                  dependencies { jij 'net.test:lib:1.0'; jij project(':plain') }
                  publishing { publications { mod(MavenPublication) { from components.java } } }
                  """);

        this.project.runner(args("generatePomFileForModPublication")).build();
        var pom = Files.readString(this.projectDir.resolve("build/publications/mod/pom-default.xml"));
        assertThat(pom)
                .as(pom)
                .containsPattern("<artifactId>lib</artifactId>(?:(?!</dependency>)[\\s\\S])*<optional>true</optional>")
                .containsPattern("<artifactId>plain</artifactId>(?:(?!</dependency>)[\\s\\S])*<optional>true</optional>");
    }

    @Test
    void failsOutsideUserdev() throws IOException {
        this.project.vanilla("""
                             repositories { mavenCentral() }
                             dependencies { jij 'com.google.code.gson:gson:2.11.0' }
                             """);

        var failure = this.project.runner("help", "--offline").buildAndFail().getOutput();
        assertThat(failure).as(failure).contains("jij dependencies are only nested in userdev mode");
    }

    @Test
    void failsOnOlderCleanroomVersions() throws IOException {
        this.project.build("""
                           dependencies {
                               implementation cleanroom.userdev('0.7.17-alpha')
                               jij 'net.test:lib:1.0'
                           }
                           """);

        var args = this.project.userdevModuleArgs("0.7.17-alpha", "help", "--offline");
        assertThat(this.project
                        .runner(args)
                        .buildAndFail()
                        .getOutput()).contains("Jar-in-Jar requires Cleanroom 0.8.0 or newer. Selected Cleanroom "
                        + "0.7.17-alpha.");
    }

    /** Publishes {@code net.test:<artifact>:<version>} with the given jar and dependencies to the fixture repo. */
    private Path module(String artifact, String version, byte[] jar, String... dependencies) throws IOException {
        var directory = directory(artifact, version);
        var file = directory.resolve(artifact + "-" + version + ".jar");
        Files.write(file, jar);
        var declared = new StringBuilder();
        for (var dependency : dependencies) {
            var parts = dependency.split(":");
            declared.append(
                    "<dependency><groupId>%s</groupId><artifactId>%s</artifactId><version>%s</version></dependency>".formatted(parts[0],
                            parts[1], parts[2]));
        }
        pom(directory.resolve(artifact + "-" + version + ".pom"), artifact, version, declared.toString());
        return file;
    }

    private Path directory(String artifact, String version) throws IOException {
        return Files.createDirectories(this.projectDir.resolve("fixture-repo/net/test/" + artifact + "/" + version));
    }

    private void libs() throws IOException {
        var libs = Files.createDirectories(this.projectDir.resolve("libs"));
        Files.write(libs.resolve("x.jar"), jar(classes("com/foo/X"), Map.of()));
        Files.write(libs.resolve("y.jar"), jar(classes("com/foo/Y"), Map.of()));
    }

    /** Includes {@code :plain}, a Java library without the plugin. */
    private void plainProject() throws IOException {
        Files.writeString(this.projectDir.resolve("settings.gradle"), "include 'plain'\n", StandardOpenOption.APPEND);
        var plain = Files.createDirectories(this.projectDir.resolve("plain/src/main/java/plain"));
        Files.writeString(plain.resolve("Plain.java"), "package plain; public class Plain { }");
        Files.writeString(this.projectDir.resolve("plain/build.gradle"),
                "plugins { id 'java' }\ngroup = 'com.example'\nversion = '1.0'\n"
                        + "java.toolchain.languageVersion = JavaLanguageVersion.of(25)\n");
    }

    private void workspace(String body) throws IOException {
        var source = this.projectDir.resolve("src/main/java/example/Mod.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package example; public class Mod { }");
        this.project.build(UserdevFixture.PREAMBLE
                        + """
                          version = '1.0'
                          repositories { maven { url = layout.projectDirectory.dir('fixture-repo') } }
                          dependencies { implementation cleanroom.userdev('%s') }
                          """.formatted(VERSION)
                        + body);
    }

    /** Publishes a unique snapshot, whose jar carries the timestamp in its file name. */
    private void snapshot(String artifact, String base, String timestamp, int build, byte[] jar) throws IOException {
        var version = base + "-SNAPSHOT";
        var unique = base + "-" + timestamp + "-" + build;
        var directory = directory(artifact, version);
        Files.write(directory.resolve(artifact + "-" + unique + ".jar"), jar);
        pom(directory.resolve(artifact + "-" + unique + ".pom"), artifact, version, "");
        Files.writeString(directory.resolve("maven-metadata.xml"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <metadata><groupId>net.test</groupId><artifactId>%1$s</artifactId><version>%2$s</version>
                <versioning><snapshot><timestamp>%3$s</timestamp><buildNumber>%4$d</buildNumber></snapshot>
                <lastUpdated>20260101120000</lastUpdated><snapshotVersions>
                <snapshotVersion><extension>jar</extension><value>%5$s</value><updated>20260101120000</updated></snapshotVersion>
                <snapshotVersion><extension>pom</extension><value>%5$s</value><updated>20260101120000</updated></snapshotVersion>
                </snapshotVersions></versioning></metadata>
                """.formatted(artifact, version, timestamp, build, unique));
    }

    /** Runs {@code runClient} with a main class that prints the list handed to Bedrock. */
    private String runClient(String body) throws IOException {
        var main = this.projectDir.resolve("src/main/java/example/Main.java");
        Files.createDirectories(main.getParent());
        Files.writeString(main,
                """
                package example;
                public final class Main {
                    public static void main(String[] args) throws Exception {
                        var list = java.nio.file.Path.of(System.getProperty("cleanroom.bedrock.jij"));
                        System.out.println("LIST " + java.nio.file.Files.readString(list).replace("\\r\\n ", ""));
                    }
                }
                """);
        workspace(body + "\ntasks.named('runClient') { mainClass = 'example.Main' }\n");
        var arguments = args("runClient", "-x", "downloadAssets", "-x", "downloadAssetIndex");
        this.project.seedLauncherMeta(this.projectDir.resolve(UserdevFixture.CACHE_DIRECTORY), "1.12.2",
                "{\"id\":\"1.12.2\",\"assetIndex\":{\"id\":\"1.12\"},\"libraries\":[]}");
        Files.createDirectories(this.projectDir.resolve(UserdevFixture.CACHE_DIRECTORY
                        + "/versions/1.12.2/natives/vanilla"));
        return this.project.runner(arguments).build().getOutput();
    }

    private void deleteBuildDirectory() throws IOException {
        try (var paths = Files.walk(this.projectDir.resolve("build"))) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    private String[] args(String... tasks) throws IOException {
        var all = new ArrayList<>(List.of(tasks));
        all.add("--offline");
        return this.project.userdevModuleArgs(VERSION, all.toArray(String[]::new));
    }

}
