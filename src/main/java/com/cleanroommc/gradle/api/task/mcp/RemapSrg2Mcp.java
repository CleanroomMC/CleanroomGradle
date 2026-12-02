/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.task.mcp;

import com.cleanroommc.gradle.api.names.CsvNames;
import com.cleanroommc.gradle.api.names.NamesSource;
import com.cleanroommc.gradle.api.names.SourceRenamer;
import com.cleanroommc.gradle.api.util.IO;

import org.gradle.api.DefaultTask;
import org.gradle.api.InvalidUserDataException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputDirectory;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.HashSet;

@CacheableTask
public abstract class RemapSrg2Mcp extends DefaultTask {

    @InputDirectory
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract DirectoryProperty getSrgSource();

    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getFieldMappings();

    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getMethodMappings();

    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getParameterMappings();

    @Optional
    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getTinyMappings();

    @Optional
    @Input
    public abstract Property<String> getNamesId();

    @OutputDirectory
    public abstract DirectoryProperty getMcpSource();

    @TaskAction
    public void remapSrg2Mcp() {
        var names = new HashMap<String, String>();
        var docs = new HashMap<String, String>();

        if (this.getTinyMappings().isPresent()) {
            // Tiny2 names source: methods, fields and params merged into the same lookup the CSV path uses.
            var source = NamesSource.fromTiny2(this.getTinyMappings().get().getAsFile());
            names.putAll(source.flatNames());
            docs.putAll(source.docs());
        } else {
            var methodMappings = this.getMethodMappings().getFiles();
            if (methodMappings.isEmpty()) {
                throw new InvalidUserDataException("No method mappings were provided.");
            }
            var fieldMappings = this.getFieldMappings().getFiles();
            if (fieldMappings.isEmpty()) {
                throw new InvalidUserDataException("No field mappings were provided.");
            }
            var parameterMappings = this.getParameterMappings().getFiles();
            if (parameterMappings.isEmpty()) {
                throw new InvalidUserDataException("No parameter mappings were provided.");
            }

            var files = new HashSet<>(methodMappings);
            files.addAll(fieldMappings);
            files.addAll(parameterMappings);

            for (var file : files) {
                CsvNames.read(file.toPath(), names, docs);
            }
        }

        var mcpSourceDir = this.getMcpSource().get().getAsFile().toPath();

        this.getSrgSource().getAsFileTree().visit(fvd -> {
            if (fvd.isDirectory()) {
                return;
            }
            var file = fvd.getFile();
            if (!file.getName().endsWith(".java")) {
                this.getLogger().lifecycle("Skipping over {} when remapping.", file);
                return;
            }
            var target = mcpSourceDir.resolve(fvd.getRelativePath().getPathString());
            try {
                var data = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
                if (data.isEmpty()) {
                    this.getLogger().lifecycle("Skipping over {} when remapping. As file is empty.", file);
                } else {
                    IO.writeLines(target, SourceRenamer.rename(data, names, docs));
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to remap " + file, e);
            }
        });
    }

}
