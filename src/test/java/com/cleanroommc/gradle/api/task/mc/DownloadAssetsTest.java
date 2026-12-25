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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.gradle.api.Action;
import org.gradle.api.model.ObjectFactory;
import org.gradle.testfixtures.ProjectBuilder;
import org.gradle.workers.ClassLoaderWorkerSpec;
import org.gradle.workers.ProcessWorkerSpec;
import org.gradle.workers.WorkAction;
import org.gradle.workers.WorkParameters;
import org.gradle.workers.WorkQueue;
import org.gradle.workers.WorkerExecutor;
import org.gradle.workers.WorkerSpec;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DownloadAssetsTest {

    @Test
    void deduplicatesIdenticalAssetHashesBeforeSubmittingWorkers(@TempDir Path tempDir) throws Exception {
        var hash = "0123456789abcdef0123456789abcdef01234567";
        var indexFile = tempDir.resolve("1.12.json");
        Files.writeString(indexFile,
                """
                {
                  "objects": {
                    "minecraft/sounds/first.ogg": { "hash": "%s", "size": 12 },
                    "minecraft/sounds/second.ogg": { "hash": "%s", "size": 12 }
                  }
                }
                """.formatted(hash, hash));

        var project = ProjectBuilder.builder().withProjectDir(tempDir.resolve("project").toFile()).build();
        var submitted = new ArrayList<DownloadAssets.AssetParameters>();
        var executor = new RecordingWorkerExecutor(project.getObjects(), submitted);
        var task = project.getTasks().register("downloadAssets", StubDownloadAssets.class).get();
        task.setExecutor(executor);
        task.getAssetIndexFile().set(indexFile.toFile());
        task.getObjects().set(tempDir.resolve("objects").toFile());
        task.getOffline().set(false);

        task.downloadAssets();

        assertThat(submitted).hasSize(1);
    }

    public abstract static class StubDownloadAssets extends DownloadAssets {

        private WorkerExecutor executor;

        @Override
        public WorkerExecutor getWorkerExecutor() {
            return this.executor;
        }

        void setExecutor(WorkerExecutor executor) {
            this.executor = executor;
        }

    }

    private static final class RecordingWorkerExecutor implements WorkerExecutor {

        private final ObjectFactory objects;
        private final List<DownloadAssets.AssetParameters> submitted;

        private RecordingWorkerExecutor(ObjectFactory objects, List<DownloadAssets.AssetParameters> submitted) {
            this.objects = objects;
            this.submitted = submitted;
        }

        @Override
        public WorkQueue noIsolation() {
            return new WorkQueue() {

                @Override
                public <T extends WorkParameters> void submit(Class<? extends WorkAction<T>> action,
                        Action<? super T> parameterAction) {
                    var params = objects.newInstance(DownloadAssets.AssetParameters.class);
                    @SuppressWarnings("unchecked")
                    var typed = (Action<? super DownloadAssets.AssetParameters>) parameterAction;
                    typed.execute(params);
                    submitted.add(params);
                }

                @Override
                public void await() { }

            };
        }

        @Override
        public WorkQueue noIsolation(Action<? super WorkerSpec> action) {
            return noIsolation();
        }

        @Override
        public WorkQueue classLoaderIsolation() {
            return noIsolation();
        }

        @Override
        public WorkQueue classLoaderIsolation(Action<? super ClassLoaderWorkerSpec> action) {
            return noIsolation();
        }

        @Override
        public WorkQueue processIsolation() {
            return noIsolation();
        }

        @Override
        public WorkQueue processIsolation(Action<? super ProcessWorkerSpec> action) {
            return noIsolation();
        }

        @Override
        public void await() { }

    }

}
