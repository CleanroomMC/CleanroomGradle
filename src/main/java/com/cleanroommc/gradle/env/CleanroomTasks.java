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

import com.cleanroommc.gradle.api.ext.CachesExtension;
import com.cleanroommc.gradle.api.ext.LoaderExtension;
import com.cleanroommc.gradle.api.ext.MinecraftExtension;
import com.cleanroommc.gradle.api.ext.PatchDevEnvironment;
import com.cleanroommc.gradle.api.ext.PatchesExtension;
import com.cleanroommc.gradle.api.task.Tasks;
import com.cleanroommc.gradle.api.task.common.WriteBootList;
import com.cleanroommc.gradle.api.task.mc.NsightExec;
import com.cleanroommc.gradle.api.task.mc.RunMinecraft;
import com.cleanroommc.gradle.api.task.mcp.SplitJar;
import com.cleanroommc.gradle.api.task.mcp.WriteMappings;
import com.cleanroommc.gradle.api.task.patch.ApplyDiffs;
import com.cleanroommc.gradle.api.util.Environment;
import com.cleanroommc.gradle.api.util.Natives;
import com.cleanroommc.gradle.api.util.Property;
import com.cleanroommc.gradle.api.util.SourceSets;

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.tasks.Copy;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.api.tasks.testing.Test;
import org.gradle.language.jvm.tasks.ProcessResources;

import net.minecraftforge.fml.relauncher.Side;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

public final class CleanroomTasks {

    private static final String GROUP_NAME = "cleanroom";
    private static final String RUNS_GROUP_NAME = "cleanroom runs";

    public final TaskProvider<DefaultTask> setup;
    public final TaskProvider<WriteBootList> writeBootList;
    public final TaskProvider<RunMinecraft> runCleanroomClient;
    public final TaskProvider<RunMinecraft> runCleanroomServer;
    public final TaskProvider<NsightExec> runCleanroomNsightClient;

    public CleanroomTasks(Project project, CachesExtension caches, MinecraftExtension minecraft, LoaderExtension loader,
            PatchesExtension patches, VanillaTasks vanilla, MCPTasks mcp, McpMappings mappings) {
        var mainSourceSet = SourceSets.container(project).named(SourceSet.MAIN_SOURCE_SET_NAME);
        SourceSets.extendFromConfiguration(project, mainSourceSet, vanilla.vanillaConfig);
        var minecraftPatchDev = patches.getPatchDev().register("minecraft", env -> {
            var module = project.getLayout().getProjectDirectory().dir("module/minecraft");
            env.getInput().set(mcp.mcpSourceDirectory);
            env.getPatches().set(module.dir("patches"));
            env.getOutput().set(module.dir("src/main/java"));
            env.dependsOn(mcp.remapSrg2Mcp.getName());
            env.getSourceSet().configure(sourceSet -> sourceSet.getJava().setSrcDirs(List.of()));
        });

        this.setup = Tasks.register(project, "setup");
        this.setup.configure(task -> {
            task.setDescription("Creates the loader environment by decompiling Minecraft and applying current "
                            + "patches.");
            task.dependsOn(minecraftPatchDev.map(PatchDevEnvironment::getApplyDiffs), mcp.prepareMcpInjectedSources);
        });

        mainSourceSet.configure(sourceSet -> {
            sourceSet.getJava().srcDir(mcp.prepareMcpInjectedSources.map(Copy::getDestinationDir));
            sourceSet.getJava()
                    .srcDir(minecraftPatchDev.flatMap(env -> env.getInitializeDiffs()
                            .flatMap(ApplyDiffs::getModifiedDirectory)));
            project.getTasks().named(sourceSet.getCompileJavaTaskName(), JavaCompile.class).configure(task -> {
                task.dependsOn(minecraftPatchDev.map(PatchDevEnvironment::getPrepareEnvironment),
                        mcp.prepareMcpInjectedSources);
                task.mustRunAfter(minecraftPatchDev.map(PatchDevEnvironment::getApplyDiffs));
            });
        });

        var bootLibraries = loader.getBootLibraries();
        var everyPlatform = project.provider(() -> {
            Natives.requireEveryPlatform(project, bootLibraries.get());
            return true;
        });
        this.writeBootList = Tasks.register(project, "writeBootList", WriteBootList.class);
        this.writeBootList.configure(task -> {
            task.setDescription("Writes the boot list, which names what Cleanroom's library loader defines.");
            // The boot list ships to every platform, so it names the jars distributions ship rather than this platform's
            task.getLibraries().set(everyPlatform.zip(project.getConfigurations()
                            .named("distributionLibraries")
                            .flatMap(configuration -> configuration.getIncoming()
                                    .artifactView(view -> view.componentFilter(component -> component instanceof ModuleComponentIdentifier id
                                            && bootLibraries.get().contains(id.getGroup() + ":" + id.getModule())))
                                    .getArtifacts()
                                    .getResolvedArtifacts())
                            .map(artifacts -> {
                                var names = new ArrayList<String>();
                                var perPlatform = new LinkedHashMap<String, List<String>>();
                                for (var artifact : artifacts) {
                                    var id = (ModuleComponentIdentifier) artifact.getId().getComponentIdentifier();
                                    var name = artifact.getFile().getName();
                                    if (name.equals(id.getModule() + "-" + id.getVersion() + ".jar")) {
                                        names.add(name);
                                    } else {
                                        perPlatform.computeIfAbsent(id.getModuleIdentifier().toString(),
                                                _ -> new ArrayList<>())
                                                .add(name);
                                    }
                                }
                                perPlatform.values()
                                        .forEach(jars -> names.add(String.join(" ", jars.stream().sorted().toList())));
                                return names;
                            }),
                    (checked, names) -> names));
            task.getResources().set(loader.getBootResources());
            task.getAnnotation().set(loader.getBootAnnotation());
            task.getClasses().set(mainSourceSet.flatMap(sourceSet -> sourceSet.getJava().getClassesDirectory()));
            task.getOutput().set(project.getLayout().getBuildDirectory().dir("generated/bootList"));
        });
        mainSourceSet.configure(sourceSet -> sourceSet.getResources().srcDir(this.writeBootList));

        project.getTasks()
                .named(JavaPlugin.PROCESS_RESOURCES_TASK_NAME, ProcessResources.class)
                .configure(task -> task.doLast("checkBootList", t -> {
                    if (!new File(((ProcessResources) t).getDestinationDir(), WriteBootList.PATH).isFile()) {
                        throw new GradleException(WriteBootList.PATH
                                        + " is missing from the resources. Add to sourceSets.main.resources.srcDirs "
                                        + "instead of assigning it.");
                    }
                }));

        // The loader's log4j configuration writes logs/ next to the working directory, which Gradle
        // leaves at the project root for tests
        var testDir = project.getLayout().getBuildDirectory().dir("test").get().getAsFile();
        project.getTasks().withType(Test.class).configureEach(task -> {
            task.setWorkingDir(testDir);
            task.doFirst("create the working directory", unused -> testDir.mkdirs());
        });

        var runDir = project.getLayout().getProjectDirectory().dir("run");
        var offline = project.getGradle().getStartParameter().isOffline();
        var natives = vanilla.extractNatives.map(Copy::getDestinationDir);
        var srgToMcp = mappings.writeSrg2Mcp.flatMap(WriteMappings::getOutput);

        this.runCleanroomClient = RunRegistry.register(project, "runCleanroomClient", RunMinecraft.class);
        this.runCleanroomServer = RunRegistry.register(project, "runCleanroomServer", RunMinecraft.class);
        this.runCleanroomNsightClient = RunRegistry.register(project, "runCleanroomNsightClient", NsightExec.class);
        Tasks.group(GROUP_NAME, this.setup);
        Tasks.group(RUNS_GROUP_NAME, this.runCleanroomClient, this.runCleanroomServer, this.runCleanroomNsightClient);

        RunRegistry.configure(project, this.runCleanroomClient, task -> {
            task.dependsOn(mainSourceSet.map(SourceSet::getClassesTaskName), vanilla.downloadAssets,
                    mappings.writeSrg2Mcp);
            MinecraftRuns.caches(task, caches, minecraft.getVersionMeta(), offline);
            task.getSide().set(Side.CLIENT);
            task.getEnv().set(Environment.CLEANROOM);
            task.getMinecraftVersion().set(vanilla.minecraftVersion);
            task.setWorkingDir(runDir.dir("client"));
            task.getNatives().fileProvider(natives);
            task.classpath(mainSourceSet.map(SourceSet::getRuntimeClasspath),
                    mcp.splitClientJar.flatMap(SplitJar::getExtraJar));
            MinecraftRuns.fml(task, true, loader.getClientLaunchClass(), loader.getClientTweakClass(),
                    loader.getInstallerJvmArgs(), srgToMcp);
        });

        RunRegistry.configure(project, this.runCleanroomServer, task -> {
            task.dependsOn(mainSourceSet.map(SourceSet::getClassesTaskName), mappings.writeSrg2Mcp);
            MinecraftRuns.caches(task, caches, minecraft.getVersionMeta(), offline);
            task.getSide().set(Side.SERVER);
            task.getEnv().set(Environment.CLEANROOM);
            task.getMinecraftVersion().set(vanilla.minecraftVersion);
            task.setWorkingDir(runDir.dir("server"));
            task.getNatives().fileProvider(natives);
            task.classpath(mainSourceSet.map(SourceSet::getRuntimeClasspath),
                    mcp.splitServerJar.flatMap(SplitJar::getExtraJar));
            MinecraftRuns.fml(task, false, loader.getServerLaunchClass(), loader.getServerTweakClass(),
                    loader.getInstallerJvmArgs(), srgToMcp);
        });

        RunRegistry.configure(project, this.runCleanroomNsightClient, task -> {
            task.dependsOn(mainSourceSet.map(SourceSet::getClassesTaskName), vanilla.downloadAssets,
                    vanilla.extractNatives, mappings.writeSrg2Mcp);
            task.getActivity().set(Property.NSIGHT_ACTIVITY.value(project.getProviders()));
            task.getNgfxPath().set(Property.NSIGHT_NGFX_PATH.value(project.getProviders()));
            task.getRunTaskName().set(this.runCleanroomClient.getName());
            task.getGradleWrapperJar()
                    .set(project.getLayout().getProjectDirectory().file("gradle/wrapper/gradle-wrapper.jar"));
            task.getJavaExecutable()
                    .set(this.runCleanroomClient
                                    .flatMap(RunMinecraft::getJavaLauncher)
                                    .map(launcher -> launcher.getExecutablePath().getAsFile().getAbsolutePath()));
        });
    }

}
