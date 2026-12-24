/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.source;

import com.cleanroommc.gradle.api.util.IO;

import com.google.gson.JsonParser;

import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ValueSource;
import org.gradle.api.provider.ValueSourceParameters;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/**
 * Reads the version of Cleanroom's Scala provider out of a userdev artifact, null when it has none.
 */
public abstract class ScalaVersionValueSource implements ValueSource<String, ScalaVersionValueSource.Parameters> {

    /** The mod id Cleanroom gives its Scala provider. */
    public static final String SCALA_PROVIDER = "scala";
    private static final String BUILTIN_MODS = "META-INF/cleanroom/builtin-mods.json";

    @Override
    public String obtain() {
        var jar = getParameters().getUserdevJar().getAsFile().get();
        try {
            var json = IO.readEntry(jar, BUILTIN_MODS);
            if (json == null) {
                return null;
            }
            for (var mod : JsonParser.parseString(new String(json, StandardCharsets.UTF_8)).getAsJsonArray()) {
                if (mod.getAsJsonObject().get("id").getAsString().equals(SCALA_PROVIDER)) {
                    return mod.getAsJsonObject().get("version").getAsString();
                }
            }
            return null;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read " + BUILTIN_MODS + " from " + jar, e);
        }
    }

    public interface Parameters extends ValueSourceParameters {

        RegularFileProperty getUserdevJar();

    }

}
