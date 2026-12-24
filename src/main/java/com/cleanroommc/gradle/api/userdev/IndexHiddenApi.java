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

import org.gradle.api.artifacts.transform.CacheableTransform;
import org.gradle.api.artifacts.transform.InputArtifact;
import org.gradle.api.artifacts.transform.TransformAction;
import org.gradle.api.artifacts.transform.TransformOutputs;
import org.gradle.api.artifacts.transform.TransformParameters;
import org.gradle.api.file.FileSystemLocation;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.TreeMap;

/** Writes what {@link StripHiddenFromDependency} has to know about the loader into one small jar. */
@CacheableTransform
public abstract class IndexHiddenApi implements TransformAction<IndexHiddenApi.Parameters> {

    public static final String OUTPUT = "hidden-api.jar";

    @InputArtifact
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract Provider<FileSystemLocation> getInputArtifact();

    @Override
    public void transform(TransformOutputs outputs) {
        var directory = getInputArtifact().get().getAsFile();
        try {
            Map<String, byte[]> classes = new TreeMap<>();
            HiddenApi.read(new File(directory, MaterializeUserdevClasses.MINECRAFT), classes);
            HiddenApi.read(new File(directory, MaterializeUserdevClasses.LOADER), classes);
            HiddenApi.of(classes, getParameters().getAnnotation().get()).writeIndex(outputs.file(OUTPUT));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to index what " + directory + " hides", e);
        }
    }

    public interface Parameters extends TransformParameters {

        @Input
        Property<String> getAnnotation();

    }

}
