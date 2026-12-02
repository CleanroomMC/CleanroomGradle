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

import com.cleanroommc.gradle.api.util.ModJar;

import org.junit.jupiter.api.Test;

import org.gradle.testkit.runner.BuildResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A userdev project's mod jar, judged and finished the way Cleanroom reads it.
 */
class ModDescriptorTest extends BaseFunctionalTest {

    private static final String USERDEV = "0.8.0";
    private static final String MCP_TO_SRG = """
                                             tsrg2 mcp srg
                                             net/minecraft/Block net/minecraft/Block
                                             \thardness field_1_a
                                             """;

    private static String read(Path jar, String entry) throws IOException {
        try (var zip = new ZipFile(jar.toFile())) {
            var found = zip.getEntry(entry);
            assertThat(found).as(() -> entry + " is missing from " + jar).isNotNull();
            try (var stream = zip.getInputStream(found)) {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
    }

    @Test
    void manifestAttributesBesideModJsonFailWithEveryFinding() throws IOException {
        buildScript("""
                    jar.manifest.attributes(FMLAT: 'examplemod_at.cfg', MixinConfigs: 'mixins.examplemod.json')
                    """);
        resource("mod.json", "{\"id\": \"examplemod\", \"version\": \"${version}\"}");

        var output = run(false, "jar").getOutput();

        assertThat(output)
                .contains("Cleanroom would reject examplemod-1.0.0-mcp.jar:")
                .contains("FMLAT in examplemod-1.0.0-mcp.jar is ignored beside mod.json. Remove FMLAT from "
                                + "jar.manifest "
                                + "and add \"accessTransformers\": [\"examplemod_at.cfg\"] to mod.json.")
                .contains("MixinConfigs in examplemod-1.0.0-mcp.jar is ignored beside mod.json");
        this.project.assertProblem("ignored-manifest-attribute");
        assertThat(Files.readString(
                this.projectDir.resolve("build/reports/problems/problems-report.html"))).contains("so examplemod_at.cfg never applies.");
    }

    @Test
    void theSrgJarCarriesSrgNamedAtsTheExpandedVersionAndItsDigest() throws IOException {
        buildScript("");
        resource("mod.json",
                """
                {"id": "examplemod", "version": "${version}", "checkForTamper": true,
                 "accessTransformers": ["examplemod_at.cfg"]}
                """);

        run(true, "assemble");

        var srg = this.projectDir.resolve("build/libs/examplemod-1.0.0.jar");
        var mcp = this.projectDir.resolve("build/libs/examplemod-1.0.0-mcp.jar");
        assertThat(read(srg, "META-INF/examplemod_at.cfg")).isEqualTo("public net.minecraft.Block field_1_a\n");
        assertThat(read(mcp, "META-INF/examplemod_at.cfg")).isEqualTo("public net.minecraft.Block hardness\n");
        assertThat(read(srg, "mod.json")).contains("\"version\": \"1.0.0\"");
        assertThat(read(srg, ModJar.DIGEST_FILE)).isEqualTo(ModJar.digest(srg));
        try (var zip = new ZipFile(mcp.toFile())) {
            assertThat(zip.getEntry(ModJar.DIGEST_FILE)).isNull();
        }

        PluginBuild.reused(run(true, "assemble").getOutput());
        run(true, "assemble", "-PmodVersion=2.0.0");
        assertThat(read(this.projectDir.resolve("build/libs/examplemod-2.0.0.jar"),
                "mod.json")).contains("\"version\": \"2.0.0\"");
    }

    @Test
    void noDigestIsWrittenWithoutCheckForTamper() throws IOException {
        buildScript("");
        resource("mod.json", "{\"id\": \"examplemod\", \"version\": \"${version}\"}");

        run(true, "assemble");

        try (var zip = new ZipFile(this.projectDir.resolve("build/libs/examplemod-1.0.0.jar").toFile())) {
            assertThat(zip.getEntry(ModJar.DIGEST_FILE)).isNull();
        }
    }

    @Test
    void anUnexpandedOrUnspecifiedVersionFails() throws IOException {
        buildScript("");
        resource("mod.json", "{\"id\": \"examplemod\", \"version\": \"${mod_version}\"}");
        assertThat(run(false,
                        "jar").getOutput()).contains("$.version '${mod_version}' still holds a placeholder the build "
                        + "should have expanded");
        this.project.assertProblem("descriptor-version");

        resource("mod.json", "{\"id\": \"examplemod\", \"version\": \"${version}\"}");
        assertThat(run(false, "jar", "-PmodVersion=unspecified").getOutput()).contains("$.version is 'unspecified'");
    }

    @Test
    void theModBlockWritesModJson() throws IOException {
        buildScript("""
                    cleanroom {
                        mod {
                            id = 'examplemod'
                            name = 'Example Mod'
                            summary = 'Example Mod.'
                            license = 'LGPL-3.0-only'
                            author 'CleanroomMC'
                            author('CleanroomMC') { role = 'Owner' }
                            links.put 'issues', 'https://github.com/example/examplemod/issues'
                            requires 'jei', '[4.16,)'
                            optional('jei') { version = '[4.16,)'; side = 'client' }
                            mixins.add 'mixins.examplemod.json'
                            checkForTamper = true
                            instance.add 'config/examplemod'
                            custom.put 'othermod:tab', [icon: 'minecraft:stone', order: 2]
                        }
                    }
                    """);

        run(true, "jar");

        assertThat(read(this.projectDir.resolve("build/libs/examplemod-1.0.0-mcp.jar"), "mod.json")).isEqualTo("""
                                                                                                               {
                                                                                                                 "schema": 1,
                                                                                                                 "id": "examplemod",
                                                                                                                 "version": "1.0.0",
                                                                                                                 "name": "Example Mod",
                                                                                                                 "summary": "Example Mod.",
                                                                                                                 "license": "LGPL-3.0-only",
                                                                                                                 "authors": [
                                                                                                                   "CleanroomMC",
                                                                                                                   {
                                                                                                                     "name": "CleanroomMC",
                                                                                                                     "role": "Owner"
                                                                                                                   }
                                                                                                                 ],
                                                                                                                 "links": {
                                                                                                                   "issues": "https://github.com/example/examplemod/issues"
                                                                                                                 },
                                                                                                                 "requires": {
                                                                                                                   "jei": "[4.16,)"
                                                                                                                 },
                                                                                                                 "optional": {
                                                                                                                   "jei": {
                                                                                                                     "version": "[4.16,)",
                                                                                                                     "side": "client"
                                                                                                                   }
                                                                                                                 },
                                                                                                                 "checkForTamper": true,
                                                                                                                 "mixins": [
                                                                                                                   "mixins.examplemod.json"
                                                                                                                 ],
                                                                                                                 "accessTransformers": [
                                                                                                                   "examplemod_at.cfg"
                                                                                                                 ],
                                                                                                                 "instance": [
                                                                                                                   "config/examplemod"
                                                                                                                 ],
                                                                                                                 "custom": {
                                                                                                                   "othermod:tab": {
                                                                                                                     "icon": "minecraft:stone",
                                                                                                                     "order": 2
                                                                                                                   }
                                                                                                                 }
                                                                                                               }
                                                                                                               """);
        PluginBuild.reused(run(true, "jar").getOutput());
    }

    @Test
    void theModBlockFailsBesideAHandWrittenModJson() throws IOException {
        buildScript("cleanroom.mod { id = 'examplemod' }\n");
        resource("mod.json", "{}");

        assertThat(run(false, "processResources").getOutput()).contains("mod.json sits beside cleanroom.mod { }");
        this.project.assertProblem("duplicate-descriptor");
    }

    @Test
    void theModBlockChecksItsValues() throws IOException {
        buildScript("cleanroom.mod { id = 'Example'; requires 'jei', '4.16' }\n");

        assertThat(run(false, "processResources").getOutput())
                .contains("$.id 'Example' must match")
                .contains("$.requires.jei '4.16' must be '*' or a range");
    }

    @Test
    void theModBlockRequiresCleanroom08() throws IOException {
        this.project.build("""
                           dependencies { implementation cleanroom.userdev('0.7.17-alpha') }
                           cleanroom.mod { id = 'examplemod' }
                           """);

        var args = this.project.userdevModuleArgs("0.7.17-alpha", "help", "--offline");
        assertThat(this.project
                        .runner(args)
                        .buildAndFail()
                        .getOutput()).contains("cleanroom.mod { } requires Cleanroom 0.8.0 or newer. Selected "
                        + "Cleanroom 0.7.17-alpha.");
    }

    @Test
    void theStratumBlockFailsInAUserdevProject() throws IOException {
        buildScript("cleanroom.stratum { id = 'examplepack' }\n");

        assertThat(run(false,
                        "help").getOutput()).contains("A userdev project is a mod, which declares its mod.json with "
                        + "cleanroom.mod { }");
    }

    private void buildScript(String body) throws IOException {
        this.project.build(UserdevFixture.PREAMBLE
                        + """
                          version = providers.gradleProperty('modVersion').getOrElse('1.0.0')
                          base.archivesName = 'examplemod'
                          dependencies {
                              implementation cleanroom.userdev('%s') {
                                  accessTransformers.from('src/main/resources/META-INF/examplemod_at.cfg')
                              }
                          }
                          """.formatted(USERDEV)
                        + body);
        resource("META-INF/examplemod_at.cfg", "public net.minecraft.Block hardness\n");
    }

    private void resource(String path, String content) throws IOException {
        var file = this.projectDir.resolve("src/main/resources").resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private BuildResult run(boolean succeeds, String... tasks) throws IOException {
        var repository = this.projectDir.resolve("local-maven");
        // Seeded once, since a rewritten artifact invalidates the configuration cache
        if (!Files.isDirectory(repository)) {
            var spec = new UserdevFixture.Spec();
            spec.mcpToSrg = MCP_TO_SRG;
            UserdevFixture.seed(this.projectDir, USERDEV, spec);
        }
        var arguments = new ArrayList<>(List.of(tasks));
        arguments.add("-Pcg.repos.enableLocal=true");
        arguments.add("-Dmaven.repo.local=" + repository);
        var runner = this.project.runner(arguments.toArray(String[]::new));
        return succeeds ? runner.build() : runner.buildAndFail();
    }

}
