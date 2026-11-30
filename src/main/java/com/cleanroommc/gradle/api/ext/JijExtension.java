/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.ext;

import org.gradle.api.InvalidUserDataException;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.SetProperty;

import javax.inject.Inject;

/**
 * {@code cleanroom.jij}, the settings of Jar-in-Jar that a dependency notation cannot carry.
 */
public abstract class JijExtension {

    private final Project project;

    @Inject
    public JijExtension(Project project) {
        this.project = project;
    }

    private static String module(String module) {
        var parts = module.split(":", -1);
        if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            throw new InvalidUserDataException("Expected group:name, got '" + module + "'.");
        }
        return module;
    }

    public abstract MapProperty<String, String> getFileIdentities();

    public abstract SetProperty<String> getAcknowledgedAgents();

    public abstract SetProperty<String> getAcknowledgedSystemLoaders();

    /**
     * A plain jar that nests under the given identity.
     *
     * @param path        the jar, as {@code Project.file} takes it
     * @param coordinates {@code group:name:version[:classifier]}
     */
    public Dependency file(Object path, String coordinates) {
        var parts = coordinates.split(":", -1);
        if (parts.length < 3 || parts.length > 4) {
            throw new InvalidUserDataException(
                "cleanroom.jij.file(" + path + ", '" + coordinates + "') needs group:name:version[:classifier]."
            );
        }
        var file = this.project.file(path);
        getFileIdentities().put(file.getAbsolutePath(), coordinates);
        return this.project.getDependencies().create(this.project.files(file));
    }

    /**
     * Nests a Java agent without failing the build. The agent is never attached.
     *
     * @param module {@code group:name}
     */
    public void acknowledgeAgent(String module) {
        getAcknowledgedAgents().add(module(module));
    }

    /**
     * Nests a jar that reaches for the system class loader without a warning.
     *
     * @param module {@code group:name}
     */
    public void acknowledgeSystemLoader(String module) {
        getAcknowledgedSystemLoaders().add(module(module));
    }

}
