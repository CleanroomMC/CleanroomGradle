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
import com.cleanroommc.gradle.api.util.ModJar;

import org.gradle.api.Action;
import org.gradle.api.Task;
import org.gradle.api.problems.Problems;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.bundling.AbstractArchiveTask;

import java.io.IOException;
import java.io.UncheckedIOException;
import javax.inject.Inject;

/**
 * Fails an archive task on the problems Cleanroom would find in its jar at launch.
 */
public abstract class CheckJar implements Action<Task> {

    private final boolean stratum;
    private final String buildFile;

    @Inject
    public CheckJar(boolean stratum, String buildFile) {
        this.stratum = stratum;
        this.buildFile = buildFile;
    }

    @Inject
    public abstract Problems getProblems();

    public abstract Property<String> getPrimerClass();

    @Override
    public void execute(Task task) {
        var path = ((AbstractArchiveTask) task).getArchiveFile().get().getAsFile().toPath();
        ModJar jar;
        try {
            jar = ModJar.read(path);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read " + path, e);
        }
        var findings = this.stratum ? jar.checkStratum() : jar.checkMod(getPrimerClass().get());
        if (!findings.isEmpty()) {
            throw CleanroomProblems.failing(getProblems(), this.buildFile, "Cleanroom would reject " + jar.name() + ":",
                    findings);
        }
    }

}
