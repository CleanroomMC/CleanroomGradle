/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.task.common;

import com.cleanroommc.gradle.api.util.CleanroomProblems;
import com.cleanroommc.gradle.api.util.IO;
import com.cleanroommc.gradle.api.util.ModJar;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.problems.Problems;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import javax.inject.Inject;

/**
 * Writes the {@code mod.json} or {@code stratum.json} a {@code cleanroom.mod { }} or {@code cleanroom.stratum { }}
 * block declares.
 */
@CacheableTask
public abstract class WriteModDescriptor extends DefaultTask {

    public static String format(JsonObject json) {
        return new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(json);
    }

    @Input
    public abstract Property<String> getFileName();

    @Input
    public abstract Property<String> getContent();

    @InputFiles
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract ConfigurableFileCollection getHandWritten();

    @Internal
    public abstract Property<String> getBuildFile();

    @OutputDirectory
    public abstract DirectoryProperty getOutput();

    @Inject
    public abstract Problems getProblems();

    @TaskAction
    public void write() {
        var file = getFileName().get();
        var block = file.equals(ModJar.MOD_FILE) ? "cleanroom.mod { }" : "cleanroom.stratum { }";
        var findings = getHandWritten()
            .getFiles()
            .stream()
            .filter(File::isFile)
            .map(existing -> new ModJar.Finding(
                CleanroomProblems.DUPLICATE_DESCRIPTOR, existing + " sits beside " + block,
                "Two sources of one " + file + " drift apart, and the jar can hold only one.",
                "Move its members into " + block + " and delete " + existing.getName() + ", or remove the block"
            ))
            .toList();
        if (findings.isEmpty()) {
            findings = ModJar.validate(JsonParser.parseString(getContent().get()).getAsJsonObject(), file, block);
        }
        if (!findings.isEmpty()) {
            throw CleanroomProblems.failing(
                getProblems(), getBuildFile().get(), block + " can't be written:", findings
            );
        }
        var output = getOutput().file(file).get().getAsFile().toPath();
        try {
            IO.writeString(output, getContent().get() + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write " + output, e);
        }
    }

}
