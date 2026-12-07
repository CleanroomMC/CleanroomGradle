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

import org.gradle.api.InvalidUserDataException;
import org.gradle.api.artifacts.ConfigurationContainer;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.ExternalModuleDependency;
import org.gradle.api.artifacts.FileCollectionDependency;
import org.gradle.api.artifacts.dsl.DependencyHandler;
import org.gradle.api.model.ObjectFactory;

import java.util.HashSet;
import java.util.Set;
import javax.inject.Inject;

/**
 * Registration facade for {@code accessTransform(...)}, which applies the project's access transformers to a
 * dependency's jars. Minecraft, the loader and {@code deobf(...)} dependencies have them applied already.
 */
public class AccessTransformHandler {

    private final DependencyHandler dependencies;
    private final ConfigurationContainer configurations;
    private final ObjectFactory objects;
    private final DeobfHandler deobf;
    private final Set<Dependency> fileDependencies = new HashSet<>();

    @Inject
    public AccessTransformHandler(DependencyHandler dependencies, ConfigurationContainer configurations,
            ObjectFactory objects, DeobfHandler deobf) {
        this.dependencies = dependencies;
        this.configurations = configurations;
        this.objects = objects;
        this.deobf = deobf;
    }

    public boolean isAccessTransformed(Dependency dependency) {
        return this.fileDependencies.contains(dependency)
                || dependency instanceof ExternalModuleDependency module
                        && Boolean.TRUE.equals(module.getAttributes().getAttribute(DeobfAttributes.ACCESS_TRANSFORMED));
    }

    public Dependency call(Object notation) {
        var dependency = this.dependencies.create(notation);
        if (this.deobf.isDeobfuscated(dependency)) {
            throw new InvalidUserDataException("accessTransform(...) is not needed around deobf(...), which applies "
                            + "the access transformers itself.");
        }
        if (dependency instanceof FileCollectionDependency files) {
            // A file dependency cannot carry attributes of its own, as with deobf(files(...))
            var transformed = this.configurations
                    .detachedConfiguration(files)
                    .getIncoming()
                    .artifactView(view -> view.getAttributes().attribute(DeobfAttributes.ACCESS_TRANSFORMED, true))
                    .getFiles();
            var result = this.dependencies.create(this.objects.fileCollection().from(transformed));
            this.fileDependencies.add(result);
            return result;
        }
        if (!(dependency instanceof ExternalModuleDependency module)) {
            throw new InvalidUserDataException("accessTransform(...) only accepts external module and file "
                            + "notations, got " + notation + " which resolves to "
                            + dependency.getClass().getSimpleName() + ".");
        }
        module.attributes(attributes -> attributes.attribute(DeobfAttributes.ACCESS_TRANSFORMED, true));
        return module;
    }

    /**
     * Groovy resolves {@code accessTransform(...)} through {@link #call}, Kotlin DSL resolves it through this
     * operator.
     *
     * @param notation the dependency notation, as {@link #call} takes it
     */
    public Dependency invoke(Object notation) {
        return call(notation);
    }

}
