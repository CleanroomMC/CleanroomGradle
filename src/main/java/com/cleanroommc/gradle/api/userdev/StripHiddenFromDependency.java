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
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.FileSystemLocation;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Takes what the loader hides out of the types of a jar or class directory on the compile classpath. The compiler
 * can't use a legacy mod's event otherwise, because it can't find the hidden class the event extends. An archive that
 * names nothing hidden is handed on as it is.
 */
@CacheableTransform
public abstract class StripHiddenFromDependency implements TransformAction<StripHiddenFromDependency.Parameters> {

    private static void copy(File input, File output, Map<String, byte[]> stripped) throws IOException {
        var root = input.toPath();
        try (var files = Files.walk(root)) {
            for (var file : files.filter(Files::isRegularFile).toList()) {
                var name = root.relativize(file).toString().replace(File.separatorChar, '/');
                var target = output.toPath().resolve(name);
                Files.createDirectories(target.getParent());
                var bytes = name.endsWith(".class") ? stripped.get(HiddenApi.name(name)) : null;
                Files.write(target, bytes == null ? Files.readAllBytes(file) : bytes);
            }
        }
    }

    @InputArtifact
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract Provider<FileSystemLocation> getInputArtifact();

    @Override
    public void transform(TransformOutputs outputs) {
        var input = getInputArtifact().get().getAsFile();
        try {
            Map<String, byte[]> index = new TreeMap<>();
            for (var jar : getParameters().getHiddenApi()) {
                HiddenApi.read(jar, index);
            }
            var api = HiddenApi.of(index, getParameters().getAnnotation().get());
            Map<String, byte[]> classes = new TreeMap<>();
            if (!api.isEmpty() && input.exists()) {
                HiddenApi.read(input, classes);
            }
            var stripper = new HiddenStripper(api, classes, _ -> null);
            Map<String, byte[]> stripped = new HashMap<>();
            for (var name : classes.keySet()) {
                var bytes = stripper.strip(name);
                if (bytes != null) {
                    stripped.put(name, bytes);
                }
            }
            if (stripped.isEmpty()) {
                if (input.isDirectory()) {
                    outputs.dir(getInputArtifact());
                } else {
                    outputs.file(getInputArtifact());
                }
            } else if (input.isDirectory()) {
                copy(input, outputs.dir(input.getName()), stripped);
            } else {
                HiddenStripper.copy(input, outputs.file(input.getName()), stripped, _ -> false, Set.of());
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to strip what the loader hides from " + input, e);
        }
    }

    public interface Parameters extends TransformParameters {

        /** What {@link IndexHiddenApi} wrote. */
        @InputFiles
        @PathSensitive(PathSensitivity.NONE)
        ConfigurableFileCollection getHiddenApi();

        @Input
        Property<String> getAnnotation();

    }

}
