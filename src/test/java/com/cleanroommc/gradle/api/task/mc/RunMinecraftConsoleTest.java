/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.task.mc;

import com.cleanroommc.gradle.api.util.Environment;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.gradle.testfixtures.ProjectBuilder;

import net.minecraftforge.fml.relauncher.Side;

import java.io.ByteArrayInputStream;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThatCode;

class RunMinecraftConsoleTest {

    @Test
    void serverSetupHandlesClosedStandardInputWithoutCrashing(@TempDir Path tempDir) {
        var project = ProjectBuilder.builder().withProjectDir(tempDir.resolve("project").toFile()).build();
        var runDir = tempDir.resolve("run").toFile();
        runDir.mkdirs();
        var task = project.getTasks().register("runServer", RunMinecraft.class).get();
        task.getSide().set(Side.SERVER);
        task.getEnv().set(Environment.VANILLA);
        task.getMinecraftVersion().set("1.12.2");
        task.setWorkingDir(runDir);
        task.getNatives().set(tempDir.resolve("natives").toFile());

        var originalIn = System.in;
        System.setIn(new ByteArrayInputStream(new byte[0]));
        try {
            assertThatCode(task::beforeExec).doesNotThrowAnyException();
        } finally {
            System.setIn(originalIn);
        }
    }

}
