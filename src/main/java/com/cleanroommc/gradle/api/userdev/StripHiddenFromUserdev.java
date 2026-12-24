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
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * Leaves out of the compile classpath whatever the loader hides, so mods can't compile against it while it still
 * exists at runtime. {@link HiddenApi} decides what is hidden and {@link HiddenStripper} rewrites the rest.
 * {@link #stripSources} applies the same rules to sources.
 */
@CacheableTransform
public abstract class StripHiddenFromUserdev implements TransformAction<StripHiddenFromUserdev.Parameters> {

    /**
     * Removes from the sources under {@code root}, in place, what {@link #strip} removes from their classes. A removed
     * declaration takes its javadoc with it, and a file left without a type is deleted. The {@code package-info} of
     * each package lists the types it lost, and a package that lost them all is deleted unless a source that stays
     * names one of them.
     *
     * @param root       directory of {@code .java} files, laid out by package
     * @param annotation simple name of the annotation that hides what it marks
     */
    public static void stripSources(Path root, String annotation) throws IOException {
        stripSources(root, annotation, List.of());
    }

    public static void stripSources(Path root, String annotation, Iterable<File> libraries) throws IOException {
        HiddenSourceStripper.strip(root, annotation, libraries);
    }

    /**
     * Writes the archives without what they hide, asking for outputs only when something is hidden.
     *
     * @param inputs the loader's jars, which hide things from each other
     * @return whether anything was hidden
     */
    static boolean strip(List<File> inputs, UnaryOperator<File> outputs, String annotation) throws IOException {
        Map<String, byte[]> classes = new TreeMap<>();
        for (var input : inputs) {
            HiddenApi.read(input, classes);
        }
        var api = HiddenApi.of(classes, annotation);
        if (api.isEmpty()) {
            return false;
        }
        new HiddenStripper(api, classes, _ -> null).write(inputs, outputs);
        return true;
    }

    @InputArtifact
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract Provider<FileSystemLocation> getInputArtifact();

    @Override
    public void transform(TransformOutputs outputs) {
        var directory = getInputArtifact().get().getAsFile();
        var inputs = Stream.of(MaterializeUserdevClasses.MINECRAFT, MaterializeUserdevClasses.LOADER)
                .map(name -> new File(directory, name))
                .toList();
        try {
            // Nothing is hidden, so the jars are handed on as they are instead of being copied
            if (!strip(inputs, input -> outputs.file(input.getName()), getParameters().getAnnotation().get())) {
                inputs.forEach(outputs::file);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to strip hidden members from " + directory, e);
        }
    }

    public interface Parameters extends TransformParameters {

        @Input
        Property<String> getAnnotation();

    }

}
