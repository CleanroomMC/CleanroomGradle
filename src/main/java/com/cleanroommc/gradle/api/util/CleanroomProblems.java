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

import org.gradle.api.GradleException;
import org.gradle.api.problems.ProblemGroup;
import org.gradle.api.problems.ProblemId;
import org.gradle.api.problems.ProblemSpec;
import org.gradle.api.problems.Problems;

import java.util.List;
import java.util.function.Consumer;

/**
 * Structured problem identities and reporting helpers owned by CleanroomGradle.
 */
public final class CleanroomProblems {

    public static final ProblemGroup GROUP = ProblemGroup.create("cleanroom-gradle", "CleanroomGradle");

    public static final ProblemId MISSING_USERDEV = id("missing-userdev", "Missing Cleanroom userdev artifact");
    public static final ProblemId INVALID_VANILLA_ENVIRONMENT = id("invalid-vanilla-environment",
            "Invalid vanilla environment");
    public static final ProblemId INVALID_RUN = id("invalid-run", "Invalid run configuration");
    public static final ProblemId OFFLINE_ASSETS = id("offline-assets", "Minecraft assets unavailable offline");
    public static final ProblemId USERDEV_PIPELINE_OVERRIDE = id("userdev-pipeline-override",
            "Userdev pipeline input set by the buildscript");
    public static final ProblemId DEOBF_ON_COMPILE_CLASSPATH = id("deobf-on-compile-classpath",
            "Deobfuscated dependency on a compile classpath");
    public static final ProblemId JIJ_OUTSIDE_USERDEV = id("jij-outside-userdev", "Jar-in-Jar outside userdev mode");
    public static final ProblemId JIJ_NOT_LIBRARY = id("jij-not-library", "Jar-in-Jar declaration is not a library");
    public static final ProblemId JIJ_GAME_LIBRARY = id("jij-game-library",
            "Jar-in-Jar declaration ships with Cleanroom");
    public static final ProblemId JIJ_AGENT = id("jij-agent", "Nested Java agent");
    public static final ProblemId JIJ_SYSTEM_LOADER = id("jij-system-loader",
            "Nested jar uses the system class loader");
    public static final ProblemId JIJ_IDENTITY = id("jij-identity", "Nested jar without a valid identity");
    public static final ProblemId JIJ_CLASH = id("jij-clash", "Nested jars share an entry or identity");
    public static final ProblemId JIJ_NOT_JAR = id("jij-not-jar", "Jar-in-Jar artifact is not a jar");
    public static final ProblemId JIJ_SHADED = id("jij-shaded", "Nested jar is also shaded");
    public static final ProblemId JIJ_OVERLAP = id("jij-overlap", "Nested jars share classes");
    public static final ProblemId JIJ_MCP_NAMED = id("jij-mcp-named", "Nested jar is MCP-named");
    public static final ProblemId JIJ_DEOBF_FILES = id("jij-deobf-files", "Jar-in-Jar of deobfuscated files");
    public static final ProblemId JIJ_ACCESS_TRANSFORMED_FILES = id("jij-access-transformed-files",
            "Jar-in-Jar of access transformed files");
    public static final ProblemId JIJ_SIDE = id("jij-side", "Nested jar is for the other side");
    public static final ProblemId JIJ_RANGE = id("jij-range", "Nested version outside its requested range");
    public static final ProblemId JIJ_UNNESTED = id("jij-unnested", "Dependency of a nested jar is not nested");
    public static final ProblemId IGNORED_MANIFEST_ATTRIBUTE = id("ignored-manifest-attribute",
            "Manifest attribute ignored beside mod.json");
    public static final ProblemId MOD_ENTRYPOINT = id("mod-entrypoint", "Invalid mod entrypoint");
    public static final ProblemId DESCRIPTOR_VERSION = id("descriptor-version", "Unresolved descriptor version");
    public static final ProblemId INVALID_DESCRIPTOR = id("invalid-descriptor", "Invalid mod or stratum descriptor");
    public static final ProblemId DUPLICATE_DESCRIPTOR = id("duplicate-descriptor",
            "Descriptor declared in the buildscript and in the resources");
    public static final ProblemId JAR_CONTENT = id("jar-content", "Mod or stratum jar content Cleanroom rejects");
    public static final ProblemId STRATUM_PROJECT = id("stratum-project", "Invalid stratum project");
    public static final ProblemId SCALA_VERSION = id("scala-version", "Scala newer than Cleanroom supplies");

    private static final String DESCRIPTORS_DOCS = "https://github.com/CleanroomMC/CleanroomGradle#mod-descriptors";

    private CleanroomProblems() { }

    /**
     * Reports every finding, then fails once, so one build shows them all.
     *
     * @param problems the Problems service to report to
     * @param location the buildscript, where the jar's manifest and the descriptor blocks are set
     * @param summary  the first line of the failure message
     * @param findings every problem found, each reported on its own
     */
    public static RuntimeException failing(Problems problems, String location, String summary,
            List<ModJar.Finding> findings) {
        var reporter = problems.getReporter();
        var created = findings.stream()
                .map(finding -> reporter.create(finding.id(),
                        spec -> spec.contextualLabel(finding.label())
                                .details(finding.details())
                                .solution(finding.solution())
                                .documentedAt(DESCRIPTORS_DOCS)
                                .fileLocation(location)))
                .toList();
        var message = new StringBuilder(summary);
        for (var finding : findings) {
            message.append("\n  - ").append(finding.label()).append(". ").append(finding.solution());
        }
        return reporter.throwing(new GradleException(message.toString()), created);
    }

    public static RuntimeException throwing(Problems problems, Throwable failure, ProblemId id, String details,
            String solution) {
        return throwing(problems, failure, id, spec -> spec.details(details).solution(solution));
    }

    public static RuntimeException throwing(Problems problems, Throwable failure, ProblemId id,
            Consumer<ProblemSpec> configure) {
        return problems.getReporter().throwing(failure, id, spec -> {
            spec.stackLocation();
            configure.accept(spec);
        });
    }

    public static void warning(Problems problems, ProblemId id, String details, String solution) {
        problems.getReporter().report(id, spec -> spec.details(details).solution(solution));
    }

    private static ProblemId id(String name, String displayName) {
        return ProblemId.create(name, displayName, GROUP);
    }

}
