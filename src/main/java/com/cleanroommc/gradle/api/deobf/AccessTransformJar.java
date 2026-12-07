/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.deobf;

import com.cleanroommc.gradle.api.schema.UserdevConfig;
import com.cleanroommc.gradle.api.userdev.AccessTransformers;
import com.cleanroommc.gradle.api.userdev.UserdevArchive;
import com.cleanroommc.gradle.api.util.IO;

import org.gradle.api.artifacts.transform.CacheableTransform;
import org.gradle.api.artifacts.transform.InputArtifact;
import org.gradle.api.artifacts.transform.TransformAction;
import org.gradle.api.artifacts.transform.TransformOutputs;
import org.gradle.api.artifacts.transform.TransformParameters;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.FileSystemLocation;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.process.ExecOperations;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import javax.inject.Inject;

/**
 * Applies the project's access transformers, with their SRG member names in MCP, to a jar that
 * {@code accessTransform(...)} opts in, when it holds a class they target. Every other jar passes through as it is.
 */
@CacheableTransform
public abstract class AccessTransformJar implements TransformAction<AccessTransformJar.Parameters> {

    @InputArtifact
    @PathSensitive(PathSensitivity.NAME_ONLY)
    public abstract Provider<FileSystemLocation> getInputArtifact();

    @Override
    public void transform(TransformOutputs outputs) {
        var input = getInputArtifact().get().getAsFile();
        var ats = List.copyOf(getParameters().getAccessTransformers().getFiles());
        try {
            if (!AccessTransformers.targets(ats, input)) {
                outputs.file(input);
                return;
            }
            var mappings = new ArrayList<>(getParameters()
                            .getMappings()
                            .getFiles()
                            .stream()
                            .filter(File::isFile)
                            .toList());
            for (var directory : getParameters().getUserdevInputs()) {
                mappings.add(new File(directory, UserdevConfig.SRG2MCP));
            }
            var work = Files.createTempDirectory("accesstransform");
            try {
                UserdevArchive.accessTransform(getExecOperations(), getParameters().getAccessTransformerClasspath(),
                        input, outputs.file(input.getName()), AccessTransformers.srgToMcp(ats, mappings, work),
                        work.toFile());
            } finally {
                IO.deleteDirectory(work);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to access transform " + input, e);
        }
    }

    @Inject
    protected abstract ExecOperations getExecOperations();

    public interface Parameters extends TransformParameters {

        @InputFiles
        @PathSensitive(PathSensitivity.NONE)
        ConfigurableFileCollection getMappings();

        @InputFiles
        @PathSensitive(PathSensitivity.RELATIVE)
        ConfigurableFileCollection getUserdevInputs();

        @InputFiles
        @PathSensitive(PathSensitivity.NONE)
        ConfigurableFileCollection getAccessTransformers();

        @Classpath
        ConfigurableFileCollection getAccessTransformerClasspath();

    }

}
