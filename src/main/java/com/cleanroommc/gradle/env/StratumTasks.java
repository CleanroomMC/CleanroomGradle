/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.env;

import com.cleanroommc.gradle.api.ext.CleanroomExtension;
import com.cleanroommc.gradle.api.task.Tasks;
import com.cleanroommc.gradle.api.task.common.CheckJar;
import com.cleanroommc.gradle.api.task.common.WriteModDescriptor;
import com.cleanroommc.gradle.api.userdev.UserdevAttributes;
import com.cleanroommc.gradle.api.util.CleanroomProblems;
import com.cleanroommc.gradle.api.util.ModJar;
import com.cleanroommc.gradle.api.util.lazy.ProjectCoordinates;

import org.gradle.api.InvalidUserDataException;
import org.gradle.api.Project;
import org.gradle.api.attributes.Category;
import org.gradle.api.attributes.LibraryElements;
import org.gradle.api.attributes.Usage;
import org.gradle.api.plugins.BasePlugin;
import org.gradle.api.plugins.BasePluginExtension;
import org.gradle.api.problems.Problems;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.bundling.Jar;

import java.util.List;
import java.util.concurrent.Callable;

/**
 * A stratum project, which packs {@code src/main/resources} with {@code stratum.json} into a jar of data and assets.
 */
public final class StratumTasks {

    public final TaskProvider<Jar> jar;

    public StratumTasks(
        Project project, CleanroomExtension cleanroom, ProjectCoordinates coordinates, Problems problems) {
        // Its compile tasks would have nothing to build, and its runtimeElements would clash with stratumElements
        project.getPluginManager().withPlugin("java", _ -> {
            var message = "Project '" + project.getPath() + "' is a stratum, which holds no code, and applies the java plugin.";
            throw CleanroomProblems.throwing(problems, new InvalidUserDataException(message), CleanroomProblems.STRATUM_PROJECT, message, "Remove the java plugin. Code belongs in a mod, which is a userdev project declared with cleanroom.mod { }.");
        });
        project.getPluginManager().apply(BasePlugin.class);

        var resources = project.getLayout().getProjectDirectory().dir("src/main/resources");
        var version = coordinates.getVersion();
        var buildFile = project.getBuildFile().getAbsolutePath();
        var check = project.getObjects().newInstance(CheckJar.class, true, buildFile);
        var libs = project.getExtensions().getByType(BasePluginExtension.class).getLibsDirectory();
        this.jar = Tasks.register(project, "jar", Jar.class);
        this.jar.configure(task -> {
            task.getDestinationDirectory().convention(libs);
            task.setGroup(BasePlugin.BUILD_GROUP);
            task.setDescription("Assembles the stratum jar from src/main/resources.");
            task.from(resources);
            task.getInputs().property("cleanroomVersion", version);
            task.filesMatching(
                ModJar.STRATUM_FILE, details -> details.filter(line -> line.replace("${version}", version.get()))
            );
            task.doLast("checkStratumJar", check);
        });
        project.getTasks().named(BasePlugin.ASSEMBLE_TASK_NAME).configure(task -> task.dependsOn(this.jar));

        var objects = project.getObjects();
        project.getConfigurations().consumable("stratumElements", configuration -> {
            configuration.attributes(attributes -> {
                attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.class, Usage.JAVA_RUNTIME));
                attributes.attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.class, Category.LIBRARY));
                attributes.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.class, LibraryElements.JAR));
                attributes.attribute(UserdevAttributes.STRATA, true);
            });
            configuration.getOutgoing().artifact(this.jar);
        });

        cleanroom.onDescriptorDeclared(spec -> {
            spec.getVersion().convention(version);
            var write = Tasks.register(project, "writeStratumDescriptor", WriteModDescriptor.class);
            write.configure(task -> {
                task.setDescription("Writes the stratum.json that cleanroom.stratum { } declares.");
                task.getFileName().set(ModJar.STRATUM_FILE);
                task.getContent().set(project.provider(() -> WriteModDescriptor.format(spec.toJson())));
                task.getHandWritten().from(resources.file(ModJar.STRATUM_FILE));
                task.getBuildFile().set(buildFile);
                task.getOutput().set(project.getLayout().getBuildDirectory().dir("cleanroom/descriptor"));
            });
            // Without an id the block only selects the mode, and the resources hold stratum.json
            this.jar.configure(task -> task.from(
                (Callable<Object>) () -> spec.getId().isPresent() ? write : List.of()
            ));
        });
    }

}
