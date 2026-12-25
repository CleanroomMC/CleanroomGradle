/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class ModJarTest {

    private static final String MOD = "com/cleanroommc/cleanroom/mod/Mod";
    private static final String CLIENT_MOD = "com/cleanroommc/cleanroom/mod/ClientMod";
    private static final String PRIMER = "com/cleanroommc/cleanroom/boot/primer/Primer";
    private static final String MOD_JSON = "{\"id\": \"examplemod\", \"version\": \"1.0\"}";

    @TempDir Path directory;

    private static byte[] type(String name, int access, String superName, String... interfaces) {
        var writer = new ClassWriter(0);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | access, name, null, superName, interfaces);
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static List<String> labels(List<ModJar.Finding> findings) {
        return findings.stream().map(ModJar.Finding::label).toList();
    }

    /**
     * The expected value was computed once with Cleanroom's {@code ModDescriptors.digest}.
     */
    @Test
    void theDigestMatchesBedrock() throws IOException {
        var jar = jar("b.txt", "b", "a/", null, "a/x.txt", "x", ModJar.DIGEST_FILE, "stale", "Z.txt", "z");

        assertThat(ModJar.digest(jar)).isEqualTo("a98aa00441217601efc37cbaa2c97e06016c800d4ce71ce17d4931688ac3cf2f");
    }

    @Test
    void twoModImplementorsFail() throws IOException {
        var jar = jar("mod.json", MOD_JSON, "example/A.class", type("example/A", 0, "java/lang/Object", MOD),
                "example/B.class", type("example/B", 0, "java/lang/Object", MOD));

        assertThat(labels(ModJar.read(jar)
                        .checkMod(PRIMER))).containsExactly("examplemod.jar holds more than one Mod: example.A, "
                        + "example.B");
    }

    @Test
    void oneClassImplementingModAndClientModFails() throws IOException {
        var jar = jar("mod.json", MOD_JSON, "example/Both.class", type("example/Both", 0, "java/lang/Object", MOD,
                        CLIENT_MOD));

        assertThat(labels(ModJar.read(jar)
                        .checkMod(PRIMER))).containsExactly("example.Both in examplemod.jar implements more than one "
                        + "of " + "Mod, ClientMod, ServerMod and Primer");
    }

    @Test
    void anAbstractBaseWithOneConcreteSubclassPasses() throws IOException {
        var jar = jar("mod.json", MOD_JSON, "example/Base.class", type("example/Base", Opcodes.ACC_ABSTRACT,
                        "java/lang/Object", MOD),
                "example/Impl.class", type("example/Impl", 0, "example/Base"));

        assertThat(ModJar.read(jar).checkMod(PRIMER)).isEmpty();
    }

    @Test
    void anEntrypointWithoutModJsonFails() throws IOException {
        var jar = jar("example/A.class", type("example/A", 0, "java/lang/Object", MOD));

        assertThat(labels(ModJar.read(jar)
                        .checkMod(PRIMER))).containsExactly("examplemod.jar holds a Mod, ClientMod, ServerMod or "
                        + "Primer " + "and no mod.json");
    }

    @Test
    void aForgeModPasses() throws IOException {
        var manifest = "Manifest-Version: 1.0\nFMLAT: forge_at.cfg\nModType: FML\n\n";
        var jar = jar("META-INF/MANIFEST.MF", manifest, "mcmod.info", "[]");

        var read = ModJar.read(jar);
        assertThat(read.checkMod(PRIMER)).isEmpty();
        assertThat(read.accessTransformers()).containsExactly("forge_at.cfg");
    }

    @Test
    void everyOtherModProblemIsReported() throws IOException {
        var manifest = "Manifest-Version: 1.0\nModType: CRL\nFMLAT: examplemod_at.cfg\nMixinConfigs: a.json b.json\n\n";
        var jar = jar("META-INF/MANIFEST.MF", manifest, "mod.json",
                "{\"id\": \"examplemod\", \"version\": \"${mod_version}\", \"primer\": {}}", "stratum.json", "{}");

        var findings = ModJar.read(jar).checkMod(PRIMER);

        assertThat(labels(findings)).containsExactly("examplemod.jar holds both mod.json and stratum.json",
                "ModType in examplemod.jar is ignored beside mod.json",
                "FMLAT in examplemod.jar is ignored beside mod.json",
                "MixinConfigs in examplemod.jar is ignored beside mod.json",
                "mod.json in examplemod.jar: $.version '${mod_version}' still holds a placeholder the build should "
                        + "have expanded",
                "mod.json in examplemod.jar sets primer, and the jar holds no Primer");
        var fmlat = findings.get(2);
        assertThat(fmlat.id()).isEqualTo(CleanroomProblems.IGNORED_MANIFEST_ATTRIBUTE);
        assertThat(fmlat.details()).isEqualTo("Cleanroom reads a Cleanroom mod's access transformers from mod.json "
                        + "and ignores FMLAT, so " + "examplemod_at.cfg never applies.");
        assertThat(fmlat.solution()).isEqualTo("Remove FMLAT from jar.manifest and add \"accessTransformers\": "
                        + "[\"examplemod_at.cfg\"] to mod.json.");
        assertThat(findings.get(3).solution()).contains("\"mixins\": [\"a.json\", \"b.json\"]");
    }

    @Test
    void anUnspecifiedVersionFails() throws IOException {
        var jar = jar("mod.json", "{\"id\": \"examplemod\", \"version\": \"unspecified\"}");

        assertThat(labels(ModJar.read(jar)
                        .checkMod(PRIMER))).containsExactly("mod.json in examplemod.jar: $.version is 'unspecified'");
    }

    @Test
    void aPrimerSatisfiesThePrimerMember() throws IOException {
        var jar = jar("mod.json", "{\"id\": \"examplemod\", \"version\": \"1.0\", \"primer\": {}}",
                "example/Boot.class", type("example/Boot", 0, "java/lang/Object", PRIMER));

        assertThat(ModJar.read(jar).checkMod(PRIMER)).isEmpty();
    }

    @Test
    void accessTransformersComeFromModJsonBesideIt() throws IOException {
        var jar = jar("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nFMLAT: ignored_at.cfg\n\n", "mod.json",
                "{\"id\": \"examplemod\", \"version\": \"1.0\", \"accessTransformers\": [\"examplemod_at.cfg\"]}");

        assertThat(ModJar.read(jar).accessTransformers()).containsExactly("examplemod_at.cfg");
    }

    @Test
    void descriptorValuesAreCheckedAsBedrockChecksThem() throws IOException {
        var jar = jar("mod.json",
                """
                {
                    "id": "Example",
                    "version": "1.0",
                    "side": "client",
                    "network": {"server": "required"},
                    "requires": {"jei": "4.16", "hei": {"version": "[4.20,)"}},
                    "custom": {"tab": {}},
                    "primer": {"stage": "early", "coremods": {"before": ["x"]}}
                }
                """);

        assertThat(labels(ModJar.read(jar).checkMod(PRIMER))).containsExactly(
                "mod.json in examplemod.jar: $.id 'Example' must match " + "[a-z][a-z0-9_]{1,63}",
                "mod.json in examplemod.jar: $.requires.jei '4.16' must be '*' or a range",
                "mod.json in examplemod.jar: $.network requires the mod on the server, where 'side' keeps it from "
                        + "loading",
                "mod.json in examplemod.jar: $.custom.tab must be namespaced",
                "mod.json in examplemod.jar: $.primer.stage can't be set beside 'coremods', which puts the primer in "
                        + "the " + "legacy stage",
                "mod.json in examplemod.jar sets primer, and the jar holds no Primer");
    }

    @Test
    void descriptorTypesChoicesAndInstancePathsAreChecked() throws IOException {
        var jar = jar("mod.json",
                """
                {
                    "id": "examplemod",
                    "version": "1.0",
                    "name": 5,
                    "side": "Client",
                    "requires": {"jei": {"order": "first"}},
                    "authors": [{"role": "Art"}, 3],
                    "kind": "plugin",
                    "checkForTamper": "yes",
                    "mixins": "mixins.examplemod.json",
                    "instance": ["config/examplemod", "../escape"],
                    "priority": "10"
                }
                """);

        assertThat(labels(ModJar.read(jar).checkMod(PRIMER))).containsExactly(
                "mod.json in examplemod.jar: $.name must be a string",
                "mod.json in examplemod.jar: $.requires.jei.order 'first' must be one of [after, before, none]",
                "mod.json in examplemod.jar: $.side 'Client' must be one of [both, client, server]",
                "mod.json in examplemod.jar: $.authors[0].name is required",
                "mod.json in examplemod.jar: $.authors[1] must be a name or an object with a name",
                "mod.json in examplemod.jar: $.kind 'plugin' must be one of [mod, library, api]",
                "mod.json in examplemod.jar: $.checkForTamper must be true or false",
                "mod.json in examplemod.jar: $.mixins must be a list of strings",
                "mod.json in examplemod.jar: $.instance '../escape' must be a path inside the game directory, "
                        + "written with '/'",
                "mod.json in examplemod.jar: $.priority must be a number");

        var stratum = jar("stratum.json",
                "{\"id\": \"examplepack\", \"version\": \"1.0\", \"instance\": [\"config\"]}");
        assertThat(labels(ModJar.read(stratum)
                        .checkStratum())).containsExactly("stratum.json in examplemod.jar: $.instance is not allowed "
                        + "in a stratum, which holds no code");
    }

    @Test
    void aStratumHoldsOnlyItsDescriptorDataAndAssets() throws IOException {
        var valid = jar("stratum.json", "{\"id\": \"examplepack\", \"version\": \"1.0\"}", "data/examplepack/x.json",
                "{}");
        assertThat(ModJar.read(valid).checkStratum()).isEmpty();

        var invalid = jar("mod.json", MOD_JSON, "example/A.class", type("example/A", 0, "java/lang/Object"),
                "assets/examplepack/x.png", "");
        assertThat(labels(ModJar.read(invalid).checkStratum())).containsExactly("examplemod.jar holds no stratum.json",
                "examplemod.jar holds mod.json", "examplemod.jar holds 1 class");

        var modOnly = jar("stratum.json", "{\"id\": \"examplepack\", \"version\": \"1.0\", \"mixins\": []}");
        assertThat(labels(ModJar.read(modOnly)
                        .checkStratum())).containsExactly("stratum.json in examplemod.jar: $.mixins is not allowed "
                        + "in a stratum, which holds no code");
    }

    @Test
    void rejectsWildcardTargetsAndMalformedMavenRanges() throws IOException {
        var invalid = jar("mod.json",
                """
                {
                    "id": "examplemod",
                    "version": "1.0.0",
                    "requires": {"*": "*", "a": "[]", "b": "(1.0)", "c": "[1.0,2.0,3.0]", "d": "[2.0,1.0]"},
                    "before": ["*"],
                    "after": ["*"],
                    "primer": {
                        "before": ["*"],
                        "after": ["*"],
                        "coremods": {"before": ["*"], "after": ["*"]}
                    }
                }
                """,
                "example/TestPrimer.class", type("example/TestPrimer", 0, "java/lang/Object", PRIMER));

        assertThat(labels(ModJar.read(invalid).checkMod(PRIMER))).containsExactlyInAnyOrder(
                "mod.json in examplemod.jar: $.requires can't hold '*', name each mod instead",
                "mod.json in examplemod.jar: $.requires.a '[]' must be '*' or a range",
                "mod.json in examplemod.jar: $.requires.b '(1.0)' must be '*' or a range",
                "mod.json in examplemod.jar: $.requires.c '[1.0,2.0,3.0]' must be '*' or a range",
                "mod.json in examplemod.jar: $.requires.d '[2.0,1.0]' must be '*' or a range",
                "mod.json in examplemod.jar: $.before can't hold '*', name each mod instead",
                "mod.json in examplemod.jar: $.after can't hold '*', name each mod instead",
                "mod.json in examplemod.jar: $.primer.before can't hold '*', name each mod instead",
                "mod.json in examplemod.jar: $.primer.after can't hold '*', name each mod instead",
                "mod.json in examplemod.jar: $.primer.coremods.before can't hold '*', name each mod instead",
                "mod.json in examplemod.jar: $.primer.coremods.after can't hold '*', name each mod instead");

        var valid = jar("mod.json",
                """
                {
                    "id": "examplemod",
                    "version": "1.0.0",
                    "requires": {"a": "[1.0]", "b": "[1.0,)", "c": "(,2.0]", "d": "[1.0,1.5],[2.0,)"}
                }
                """);
        assertThat(ModJar.read(valid).checkMod(PRIMER)).isEmpty();
    }

    private Path jar(Map<String, Object> entries) throws IOException {
        var jar = this.directory.resolve("examplemod.jar");
        try (var output = new ZipOutputStream(Files.newOutputStream(jar))) {
            for (var entry : entries.entrySet()) {
                output.putNextEntry(new ZipEntry(entry.getKey()));
                if (entry.getValue() != null) {
                    output.write(entry.getValue() instanceof byte[] bytes
                                    ? bytes
                                    : entry.getValue().toString().getBytes(StandardCharsets.UTF_8));
                }
            }
        }
        return jar;
    }

    private Path jar(Object... pairs) throws IOException {
        var entries = new LinkedHashMap<String, Object>();
        for (var i = 0; i < pairs.length; i += 2) {
            entries.put((String) pairs[i], pairs[i + 1]);
        }
        return jar(entries);
    }

}
