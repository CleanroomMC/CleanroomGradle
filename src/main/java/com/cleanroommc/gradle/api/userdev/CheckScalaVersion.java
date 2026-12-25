/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.userdev;

import com.cleanroommc.gradle.api.util.CleanroomProblems;
import com.cleanroommc.gradle.api.util.ModJar;

import org.gradle.api.DefaultTask;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.component.ModuleComponentSelector;
import org.gradle.api.artifacts.result.ResolvedComponentResult;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;
import org.gradle.api.problems.Problems;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.inject.Inject;

/**
 * Fails when a dependency raises a library of Cleanroom's Scala provider, since players still get Cleanroom's.
 */
@DisableCachingByDefault(because = "Verification task with no outputs")
public abstract class CheckScalaVersion extends DefaultTask {

    /** The version Cleanroom supplies of each {@code group:name}. */
    @Input
    public abstract MapProperty<String, String> getSupplied();

    @Input
    public abstract ListProperty<ResolvedComponentResult> getRoots();

    @Input
    public abstract Property<String> getBuildFile();

    @Inject
    public abstract Problems getProblems();

    @TaskAction
    public void check() {
        var supplied = getSupplied().get();
        // Each newer module by its label, with whoever asked for the newer version
        Map<String, Set<String>> newer = new TreeMap<>();
        var solutions = new TreeMap<String, String>();
        var queue = new ArrayDeque<>(getRoots().get());
        var seen = new HashSet<ResolvedComponentResult>();
        while (!queue.isEmpty()) {
            var component = queue.pop();
            if (!seen.add(component)) {
                continue;
            }
            // A supplied library raising another is already reported as itself
            var fromSupplied = component.getId() instanceof ModuleComponentIdentifier id
                    && supplied.containsKey(id.getModuleIdentifier().toString());
            for (var dependency : component.getDependencies()) {
                if (!(dependency instanceof ResolvedDependencyResult resolved)) {
                    continue;
                }
                queue.add(resolved.getSelected());
                if (fromSupplied || !(resolved.getRequested() instanceof ModuleComponentSelector requested)) {
                    continue;
                }
                var module = requested.getModuleIdentifier().toString();
                var cleanroom = supplied.get(module);
                var selected = resolved.getSelected().getModuleVersion();
                if (cleanroom == null
                        || selected == null
                        || JarInJar.compareVersions(selected.getVersion(), cleanroom) <= 0) {
                    continue;
                }
                var label = module + " resolved to " + selected.getVersion() + ", Cleanroom supplies " + cleanroom;
                var requesters = newer.computeIfAbsent(label, _ -> new TreeSet<>());
                if (JarInJar.compareVersions(requested.getVersion(), cleanroom) > 0) {
                    requesters.add(component.getId().getDisplayName());
                }
                solutions.put(label,
                        "Update Cleanroom to a version that supplies " + selected.getVersion()
                                + ", or depend on versions built for " + cleanroom + ".");
            }
        }
        if (newer.isEmpty()) {
            return;
        }
        var findings = newer.entrySet().stream().map(entry -> {
            var requesters = entry.getValue().isEmpty()
                    ? ""
                    : "Requested by " + String.join(", ", entry.getValue()) + ". ";
            return new ModJar.Finding(CleanroomProblems.SCALA_VERSION, entry.getKey(),
                    "Players get Cleanroom's version, so a mod built against a newer one can fail at launch.",
                    requesters + solutions.get(entry.getKey()));
        }).toList();
        throw CleanroomProblems.failing(getProblems(), getBuildFile().get(),
                "Cleanroom's Scala is older than what this mod resolves:", findings);
    }

}
