/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.task.dist;

import com.cleanroommc.gradle.api.userdev.UserdevDiff;
import com.cleanroommc.gradle.api.util.IO;

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.CompileClasspath;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Writes how the loader mods compile against differs from the one that runs. Fails when a mod would compile against
 * something that breaks at runtime, or when {@link #getCommitted} says something else.
 */
@CacheableTask
public abstract class WriteUserdevDiff extends DefaultTask {

    @Classpath
    public abstract RegularFileProperty getLoaderJar();

    @CompileClasspath
    public abstract ConfigurableFileCollection getLibraries();

    @Input
    public abstract Property<String> getAnnotation();

    @InputFiles
    @Optional
    @PathSensitive(PathSensitivity.NONE)
    public abstract ConfigurableFileCollection getCommitted();

    @OutputFile
    public abstract RegularFileProperty getOutput();

    @TaskAction
    public void write() {
        try {
            var diff = UserdevDiff.of(getLoaderJar().get().getAsFile(), getLibraries().getFiles(),
                    getAnnotation().get());
            IO.writeString(getOutput().get().getAsFile().toPath(), diff.text());
            if (!diff.problems().isEmpty()) {
                throw new GradleException("Mods would compile against the userdev and break at runtime:\n  "
                                + String.join("\n  ", diff.problems()));
            }
            for (var file : getCommitted()) {
                if (!file.isFile()
                        || !Files.readString(file.toPath(), StandardCharsets.UTF_8)
                                .replace("\r\n", "\n")
                                .equals(diff.text())) {
                    throw new GradleException("What mods can see has changed, and " + file + " doesn't say so. Run "
                                    + "writeUserdevDiff, and review the file along with the change.");
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to compare the userdev with the loader", e);
        }
    }

}
