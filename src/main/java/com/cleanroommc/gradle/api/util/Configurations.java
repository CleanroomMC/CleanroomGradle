/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.util;

import org.gradle.api.NamedDomainObjectProvider;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.ModuleDependency;
import org.gradle.api.attributes.AttributeContainer;
import org.gradle.api.attributes.Category;
import org.gradle.api.attributes.LibraryElements;
import org.gradle.api.attributes.Usage;
import org.gradle.api.model.ObjectFactory;

public final class Configurations {

    private Configurations() { }

    public static NamedDomainObjectProvider<Configuration> resolvable(Project project, String name,
            String description) {
        return project.getConfigurations().register(name, config -> {
            config.setDescription(description);
            config.setCanBeConsumed(false);
            config.setCanBeResolved(true);
        });
    }

    public static NamedDomainObjectProvider<Configuration> archive(Project project, String name, String description,
            String defaultNotation) {
        var factory = project.getDependencyFactory();
        return project.getConfigurations().register(name, config -> {
            config.setDescription(description);
            config.setCanBeConsumed(false);
            config.setCanBeResolved(true);
            config.setTransitive(false);
            config.defaultDependencies(deps -> deps.add(factory.create(defaultNotation)));
        });
    }

    public static void javaRuntimeJar(ObjectFactory objects, AttributeContainer attributes) {
        attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.class, Usage.JAVA_RUNTIME));
        attributes.attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.class, Category.LIBRARY));
        attributes.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.class,
                        LibraryElements.JAR));
    }

    public static Dependency firstDependency(Configuration configuration) {
        var dependencies = configuration.getAllDependencies();
        if (dependencies.isEmpty()) {
            configuration.getIncoming().getDependencies();
            dependencies = configuration.getAllDependencies();
        }
        if (dependencies.isEmpty()) {
            throw new IllegalStateException("Configuration '" + configuration.getName() + "' has no dependencies.");
        }
        return dependencies.iterator().next();
    }

    public static String notation(Configuration configuration) {
        return notation(configuration, firstDependency(configuration));
    }

    private static String notation(Configuration configuration, Dependency dependency) {
        var version = dependency.getVersion();
        if (version == null) {
            throw new IllegalStateException("Dependency '" + dependency + "' of configuration '"
                            + configuration.getName() + "' has no version.");
        }
        return dependency.getGroup() + ":" + dependency.getName() + ":" + version;
    }

    /**
     * Like {@link #notation(Configuration)}, but keeps the classifier and extension the dependency declares.
     * A coordinate such as {@code de.oceanlabs.mcp:mcp_stable:39-1.12@zip} resolves to a different file
     * without them, so anything republished for another build to resolve has to carry them.
     *
     * @param configuration the configuration whose first dependency is read
     */
    public static String fullNotation(Configuration configuration) {
        var dependency = firstDependency(configuration);
        var base = notation(configuration, dependency);
        if (!(dependency instanceof ModuleDependency module) || module.getArtifacts().isEmpty()) {
            return base;
        }
        var artifact = module.getArtifacts().iterator().next();
        var classifier = artifact.getClassifier() == null ? "" : ":" + artifact.getClassifier();
        var extension = artifact.getExtension() == null ? "" : "@" + artifact.getExtension();
        return base + classifier + extension;
    }

}
