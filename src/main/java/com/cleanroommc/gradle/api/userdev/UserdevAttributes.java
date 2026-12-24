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

import org.gradle.api.attributes.Attribute;
import org.gradle.api.attributes.AttributeCompatibilityRule;
import org.gradle.api.attributes.AttributeDisambiguationRule;
import org.gradle.api.attributes.CompatibilityCheckDetails;
import org.gradle.api.attributes.MultipleCandidatesDetails;

public final class UserdevAttributes {

    public static final Attribute<String> STAGE = Attribute.of("com.cleanroommc.userdev.stage", String.class);
    public static final Attribute<String> ROLE = Attribute.of("com.cleanroommc.userdev.role", String.class);
    public static final Attribute<String> VISIBILITY = Attribute.of("com.cleanroommc.userdev.visibility", String.class);
    public static final Attribute<String> MAPPINGS = Attribute.of("com.cleanroommc.mappings", String.class);
    public static final Attribute<Boolean> STRATA = Attribute.of("com.cleanroommc.strata", Boolean.class);

    public static final String RAW = "raw";
    public static final String MATERIALIZED = "materialized";
    public static final String CLASSES = "classes";
    public static final String SOURCES = "sources";
    public static final String CLIENT_EXTRA = "client-extra";
    public static final String SERVER_EXTRA = "server-extra";
    /** Carries no artifact of its own, only the platform's native library dependencies. */
    public static final String NATIVES = "natives";
    public static final String COMPILE = "compile";
    public static final String RUNTIME = "runtime";
    public static final String ANY = "any";
    public static final String SRG = "srg";
    public static final String MCP = "mcp";

    /** Artifact type of the directory {@link PrepareUserdev} produces. */
    public static final String PREPARED_TYPE = "cleanroom-userdev-prepared";
    /** Artifact type of the directory {@link MaterializeUserdevClasses} produces. */
    public static final String CLASSES_TYPE = "cleanroom-userdev-classes";
    /** Artifact type of what {@link IndexHiddenApi} produces. */
    public static final String HIDDEN_TYPE = "cleanroom-userdev-hidden";
    /** Artifact type of patched Minecraft in SRG names. */
    public static final String SRG_TYPE = "cleanroom-userdev-srg";

    private UserdevAttributes() { }

    public abstract static class PreferClasses implements AttributeDisambiguationRule<String> {

        @Override
        public void execute(MultipleCandidatesDetails<String> details) {
            if (details.getCandidateValues().contains(CLASSES)) {
                details.closestMatch(CLASSES);
            }
        }

    }

    public abstract static class AnyVisibility implements AttributeCompatibilityRule<String> {

        @Override
        public void execute(CompatibilityCheckDetails<String> details) {
            // Compiling takes the detour through StripHiddenFromDependency
            // DeobfuscateJar asks for it
            // Loader is only there as RUNTIME
            if (ANY.equals(details.getProducerValue()) && !COMPILE.equals(details.getConsumerValue())
                    || ANY.equals(details.getConsumerValue()) && RUNTIME.equals(details.getProducerValue())) {
                details.compatible();
            }
        }

    }

    public abstract static class SrgAcceptsMcp implements AttributeCompatibilityRule<String> {

        @Override
        public void execute(CompatibilityCheckDetails<String> details) {
            if (SRG.equals(details.getConsumerValue()) && MCP.equals(details.getProducerValue())) {
                details.compatible();
            }
        }

    }

    public abstract static class PreferMcp implements AttributeDisambiguationRule<String> {

        @Override
        public void execute(MultipleCandidatesDetails<String> details) {
            if (details.getConsumerValue() == null && details.getCandidateValues().contains(MCP)) {
                details.closestMatch(MCP);
            }
        }

    }

    public abstract static class PreferRuntime implements AttributeDisambiguationRule<String> {

        @Override
        public void execute(MultipleCandidatesDetails<String> details) {
            if (details.getCandidateValues().contains(RUNTIME)) {
                details.closestMatch(RUNTIME);
            }
        }

    }

}
