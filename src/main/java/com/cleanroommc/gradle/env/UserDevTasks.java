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
import com.cleanroommc.gradle.api.ext.CleanroomExtension;
import com.cleanroommc.gradle.api.ext.DeobfExtension;
import com.cleanroommc.gradle.api.ext.MinecraftExtension;
import com.cleanroommc.gradle.api.schema.UserdevConfig;
import com.cleanroommc.gradle.api.task.Tasks;
import com.cleanroommc.gradle.api.task.mc.RunMinecraft;
import com.cleanroommc.gradle.api.task.userdev.ExtractUserdevFile;
import com.cleanroommc.gradle.api.userdev.AccessTransformers;
import com.cleanroommc.gradle.api.userdev.JarInJar;
import com.cleanroommc.gradle.api.userdev.MaterializeUserdevClasses;
import com.cleanroommc.gradle.api.userdev.MaterializeUserdevSources;
import com.cleanroommc.gradle.api.userdev.PrepareUserdev;
import com.cleanroommc.gradle.api.userdev.SelectPrepared;
import com.cleanroommc.gradle.api.userdev.StripHiddenFromUserdev;
import com.cleanroommc.gradle.api.userdev.UserdevAttributes;
import com.cleanroommc.gradle.api.userdev.UserdevDependency;
import com.cleanroommc.gradle.api.util.Environment;
import com.cleanroommc.gradle.api.util.IO;
import com.cleanroommc.gradle.api.util.Natives;
import com.cleanroommc.gradle.api.util.Objects;
import com.cleanroommc.gradle.api.util.Property;
import com.cleanroommc.gradle.api.util.dist.Repository;
import com.cleanroommc.gradle.api.util.lazy.SourceSets;
import com.cleanroommc.platformutils.Platform;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.commons.lang3.StringUtils;

import org.gradle.api.NamedDomainObjectProvider;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.ExternalModuleDependency;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.type.ArtifactTypeDefinition;
import org.gradle.api.attributes.Category;
import org.gradle.api.attributes.DocsType;
import org.gradle.api.attributes.LibraryElements;
import org.gradle.api.attributes.Usage;
import org.gradle.api.component.AdhocComponentWithVariants;
import org.gradle.api.file.Directory;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Copy;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.bundling.Jar;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.nativeplatform.MachineArchitecture;
import org.gradle.nativeplatform.OperatingSystemFamily;
import org.gradle.plugins.ide.idea.model.IdeaModel;
import org.gradle.process.CommandLineArgumentProvider;

import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.renamer.gradle.RenameJar;
import net.minecraftforge.renamer.gradle.RenamerExtension;
import net.minecraftforge.srgutils.IMappingFile;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.util.List;
import java.util.Set;
import java.util.jar.Manifest;
import java.util.zip.ZipFile;

public final class UserDevTasks {

    private static final String RUNS_GROUP = "cleanroom runs";
    private static final String HIERARCHY_CONFIGURATION = "_cleanroomUserdevHierarchy";

    public final NamedDomainObjectProvider<Configuration> clientExtra;
    public final NamedDomainObjectProvider<Configuration> serverExtra;
    public final NamedDomainObjectProvider<Configuration> natives;
    public final TaskProvider<ExtractUserdevFile> extractMcpToSrg;
    public final TaskProvider<ExtractUserdevFile> extractSrgToMcp;
    public final TaskProvider<RenameJar> reobfJar;
    public final TaskProvider<RunMinecraft> runClient;
    public final TaskProvider<RunMinecraft> runServer;

    public UserDevTasks(
        Project project, CachesExtension caches, MinecraftExtension minecraft, UserdevDependency userdev,
        VanillaTasks vanilla) {
        var hierarchy = hierarchyConfiguration(project, userdev);
        registerTransforms(project, userdev, caches, hierarchy);

        this.clientExtra = sideConfiguration(project, userdev, UserdevAttributes.CLIENT_EXTRA);
        this.serverExtra = sideConfiguration(project, userdev, UserdevAttributes.SERVER_EXTRA);
        this.natives = nativesConfiguration(project, userdev);

        var sourceSets = SourceSets.container(project);
        var main = sourceSets.named(SourceSet.MAIN_SOURCE_SET_NAME);

        project.getDependencies().add(JavaPlugin.COMPILE_ONLY_CONFIGURATION_NAME, project.files(this.clientExtra));
        sourceSets.configureEach(sourceSet -> project.getConfigurations()
            .named(sourceSet.getCompileClasspathConfigurationName())
            .configure(configuration -> configuration.getAttributes()
                .attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.COMPILE)));

        var jar = project.getTasks().named("jar", Jar.class);
        jar.configure(task -> task.getArchiveClassifier().convention("mcp"));
        for (var name : new String[] { "apiElements", "runtimeElements" }) {
            project.getConfigurations().named(name).configure(configuration -> {
                // Maven's main artifact is MCP even though the local archive has an MCP classifier.
                configuration.getOutgoing().getArtifacts().clear();
                configuration.getOutgoing().artifact(jar, artifact -> artifact.setClassifier(null));
            });
        }
        var renamer = project.getExtensions().getByType(RenamerExtension.class);
        var config = userdev.getConfig();

        this.extractMcpToSrg = Tasks.register(project, "extractUserdevMcpToSrg", ExtractUserdevFile.class);
        this.extractMcpToSrg.configure(task -> {
            task.getUserdevArtifact().set(userdev.getRawArtifact());
            task.getEntryPath().set(userdev.getMcpToSrgPath());
            task.getOutput().set(caches.getLocalDirectory().file("userdev/mcp2srg.tsrg"));
        });
        this.extractSrgToMcp = Tasks.register(project, "extractUserdevSrgToMcp", ExtractUserdevFile.class);
        this.extractSrgToMcp.configure(task -> {
            task.getUserdevArtifact().set(userdev.getRawArtifact());
            task.getEntryPath().set(userdev.getSrgToMcpPath());
            task.getOutput().set(caches.getLocalDirectory().file("userdev/srg2mcp.tsrg"));
        });
        var deobf = project.getExtensions().getByType(DeobfExtension.class);
        deobf.useUserdev(userdev.getRawConfiguration());
        deobf.getSrgLibraries().from(hierarchy);
        deobf.getSrgLibraries()
            .from(
                userdev.getRawConfiguration()
                    .getIncoming()
                    .artifactView(view -> view.getAttributes()
                        .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.SRG_TYPE))
                    .getFiles()
            );

        this.reobfJar = Tasks.register(project, "reobfJar", RenameJar.class, renamer);
        this.reobfJar.configure(task -> {
            task.setGroup("build");
            task.setDescription("Renames this project's jar from MCP to SRG names.");
            task.from(jar);
            task.getArchiveClassifier().set("");
            task.getMap().setFrom(this.extractMcpToSrg.flatMap(ExtractUserdevFile::getOutput));
            task.getLibraries().setFrom(main.map(SourceSet::getCompileClasspath));
            // FML only matches SRG names at runtime. The renamer's own AT support fails on "*()" wildcards.
            var mcpToSrg = this.extractMcpToSrg.flatMap(ExtractUserdevFile::getOutput);
            task.doLast("remapAccessTransformers", t -> {
                var output = ((RenameJar) t).getOutput().get().getAsFile().toPath();
                try (var archive = FileSystems.newFileSystem(output)) {
                    var manifest = archive.getPath("META-INF/MANIFEST.MF");
                    if (!Files.isRegularFile(manifest)) {
                        return;
                    }
                    String names;
                    try (var stream = Files.newInputStream(manifest)) {
                        names = new Manifest(stream).getMainAttributes().getValue("FMLAT");
                    }
                    if (names == null) {
                        return;
                    }
                    var mappings = IMappingFile.load(mcpToSrg.get().getAsFile());
                    for (var name : names.trim().split("\\s+")) {
                        var at = archive.getPath("META-INF", name);
                        if (Files.isRegularFile(at)) {
                            Files.writeString(at, AccessTransformers.remap(Files.readString(at), mappings));
                        }
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to remap the access transformers in " + output, e);
                }
            });
        });
        project.getTasks().named("assemble").configure(task -> task.dependsOn(this.reobfJar));

        var userdevGraph = project.getConfigurations()
            .named(HIERARCHY_CONFIGURATION)
            .flatMap(value -> value.getIncoming().getResolutionResult().getRootComponent());
        var jij = new JarInJar(project, CleanroomExtension.get(project).getJij(), userdevGraph);
        this.reobfJar.configure(task -> jij.nestInto(task, task.getOutput(), task.getMap()));
        project.getDependencies().getAttributesSchema().attribute(UserdevAttributes.MAPPINGS, strategy -> {
            strategy.getCompatibilityRules().add(UserdevAttributes.SrgAcceptsMcp.class);
            strategy.getDisambiguationRules().add(UserdevAttributes.PreferMcp.class);
        });
        var runtimeElements = project.getConfigurations().named(JavaPlugin.RUNTIME_ELEMENTS_CONFIGURATION_NAME);
        runtimeElements.configure(configuration -> {
            configuration.getAttributes().attribute(UserdevAttributes.MAPPINGS, UserdevAttributes.MCP);
            configuration.getOutgoing().getVariants().create(UserdevAttributes.SRG, variant -> {
                variant.artifact(this.reobfJar);
                variant.getAttributes().attribute(UserdevAttributes.MAPPINGS, UserdevAttributes.SRG);
            });
        });
        // Left out of the publication, whose SRG jar would clash with the main artifact, so it serves project dependencies only
        project.getComponents()
            .named("java", AdhocComponentWithVariants.class)
            .configure(component -> component.withVariantsFromConfiguration(runtimeElements.get(), details -> {
                if (UserdevAttributes.SRG.equals(details.getConfigurationVariant().getName())) {
                    details.skip();
                }
            }));
        sourceSets.configureEach(sourceSet -> {
            for (var name : List.of(
                sourceSet.getCompileClasspathConfigurationName(), sourceSet.getRuntimeClasspathConfigurationName()
            )) {
                project.getConfigurations()
                    .named(name)
                    .configure(configuration -> JarInJar.pin(project, configuration, userdevGraph));
            }
        });
        jij.classpath.configure(configuration -> JarInJar.pin(project, configuration, userdevGraph));

        var refmap = Property.USERDEV_REFMAP.value(project.getProviders()).filter(name -> !name.isBlank());
        if (refmap.isPresent()) {
            var graph = project.getConfigurations().named(HIERARCHY_CONFIGURATION);
            // The processors have to match the Mixin the loader runs, so the userdev's own graph picks the versions
            var processors = project.provider(() -> graph.get()
                .getIncoming()
                .getResolutionResult()
                .getAllComponents()
                .stream()
                .map(component -> component.getModuleVersion())
                .filter(id -> id != null &&
                    id.getGroup().equals("com.cleanroommc") &&
                    Set.of("cleanmix", "mixinextras-common").contains(id.getName()))
                .<Dependency>map(id -> project.getDependencyFactory()
                    .create(id.getGroup(), id.getName(), id.getVersion()))
                .toList());
            project.getConfigurations()
                .named(JavaPlugin.ANNOTATION_PROCESSOR_CONFIGURATION_NAME)
                .configure(configuration -> configuration.getDependencies().addAllLater(processors));
            project.getTasks().named(JavaPlugin.COMPILE_JAVA_TASK_NAME, JavaCompile.class).configure(task -> {
                var arguments = project.getObjects().newInstance(RefmapArguments.class);
                arguments.getMappings().set(this.extractMcpToSrg.flatMap(ExtractUserdevFile::getOutput));
                arguments.getRefmap().set(task.getDestinationDirectory().file(refmap));
                task.getOptions().getCompilerArgumentProviders().add(arguments);
            });
        }

        this.runClient = RunRegistry.register(project, "runClient", RunMinecraft.class);
        this.runServer = RunRegistry.register(project, "runServer", RunMinecraft.class);

        var offline = project.getGradle().getStartParameter().isOffline();
        var runDirectory = project.getLayout().getProjectDirectory().dir("run");
        var natives = vanilla.extractNatives.map(Copy::getDestinationDir);
        var runtimeClasspath = project.getObjects().fileCollection().from(main.map(SourceSet::getRuntimeClasspath));
        var client = config.map(value -> value.runs().client());
        var server = config.map(value -> value.runs().server());
        var srgToMcp = this.extractSrgToMcp.flatMap(ExtractUserdevFile::getOutput);
        var mcpToSrgFile = project.files(this.extractMcpToSrg.flatMap(ExtractUserdevFile::getOutput));

        RunRegistry.configure(project, this.runClient, task -> {
            task.setGroup(RUNS_GROUP);
            task.dependsOn(main.map(SourceSet::getClassesTaskName), vanilla.downloadAssets);
            configureRun(task, Side.CLIENT, userdev, caches, minecraft, offline, runDirectory.dir("client"), natives);
            task.classpath(runtimeClasspath, this.clientExtra, this.natives);
            jij.listForRun(task, main, caches.getLocalDirectory().file("jij/" + task.getName() + ".mf"), mcpToSrgFile);
            MinecraftRuns.fml(task, true, client.map(UserdevConfig.Run::launchClass), client.map(UserdevConfig.Run::tweakClass), client.map(UserdevConfig.Run::jvmArgs), srgToMcp);
        });
        RunRegistry.configure(project, this.runServer, task -> {
            task.setGroup(RUNS_GROUP);
            task.dependsOn(main.map(SourceSet::getClassesTaskName));
            configureRun(task, Side.SERVER, userdev, caches, minecraft, offline, runDirectory.dir("server"), natives);
            task.classpath(runtimeClasspath, this.serverExtra, this.natives);
            jij.listForRun(task, main, caches.getLocalDirectory().file("jij/" + task.getName() + ".mf"), mcpToSrgFile);
            MinecraftRuns.fml(task, false, server.map(UserdevConfig.Run::launchClass), server.map(UserdevConfig.Run::tweakClass), server.map(UserdevConfig.Run::jvmArgs), srgToMcp);
        });

        // The transforms cannot reach an IDE, which takes sources by classifier from a repository
        var wantsSources = project.getProviders()
            .systemProperty("idea.sync.active")
            .map(Boolean::parseBoolean)
            .orElse(Property.USERDEV_SOURCES.bool(project.getProviders()));
        project.afterEvaluate(_ -> {
            var raw = userdev.getRawArtifact().get().getAsFile();
            var name = raw.getName().substring(0, raw.getName().length() - ".jar".length());
            var mirror = Repository.userdevSourcesMirror(project)
                .dir("com/cleanroommc/cleanroom-userdev/" + name.substring("cleanroom-userdev-".length()))
                .getAsFile()
                .toPath();
            var marker = mirror.resolve("raw.sha1");
            var ats = userdev.getAccessTransformers().getFiles();
            var sha1 = IO.sha1(raw);
            for (var at : ats) {
                sha1 = IO.sha1(sha1 + IO.sha1(at));
            }
            try {
                var current = Files.isRegularFile(marker) && Files.readString(marker).equals(sha1);
                if (!current) {
                    // A republished artifact or a changed AT must not be shadowed by the copy made before it
                    project.delete(mirror);
                }
                if (current || !wantsSources.getOrElse(false)) {
                    return;
                }
                var sources = userdev.getModuleDependency().copy();
                sources.attributes(attributes -> attributes.attribute(
                    UserdevAttributes.ROLE, UserdevAttributes.SOURCES
                ));
                var configuration = project.getConfigurations().create(Repository.USERDEV_SOURCES_CONFIGURATION);
                configuration.setCanBeConsumed(false);
                configuration.getDependencies().add(sources);
                configuration.attributes(attributes -> {
                    attributes.attribute(
                        Category.CATEGORY_ATTRIBUTE,
                        project.getObjects().named(Category.class, Category.DOCUMENTATION)
                    );
                    attributes.attribute(
                        DocsType.DOCS_TYPE_ATTRIBUTE, project.getObjects().named(DocsType.class, DocsType.SOURCES)
                    );
                });
                var metadata = new File(raw.getParentFile(), name + ".module");
                // Gradle's module cache keeps each file of a version under its own hash directory
                var hashes = raw.getParentFile().getParentFile().listFiles(File::isDirectory);
                for (var i = 0; !metadata.isFile() && i < hashes.length; i++) {
                    metadata = new File(hashes[i], name + ".module");
                }
                if (!metadata.isFile()) {
                    project.getLogger().warn("Userdev sources were not attached: {}.module was not found.", name);
                    return;
                }
                // IntelliJ drops sources that come out of a transform, so the sources variant points at the finished jar
                var module = JsonParser.parseString(Files.readString(metadata.toPath())).getAsJsonObject();
                for (var variant : module.getAsJsonArray("variants")) {
                    var attributes = variant.getAsJsonObject().getAsJsonObject("attributes");
                    var role = attributes.get(UserdevAttributes.ROLE.getName());
                    if (role != null && role.getAsString().equals(UserdevAttributes.SOURCES)) {
                        attributes.addProperty(UserdevAttributes.STAGE.getName(), UserdevAttributes.MATERIALIZED);
                        var file = new JsonObject();
                        file.addProperty("name", name + "-sources.jar");
                        file.addProperty("url", name + "-sources.jar");
                        var files = new JsonArray();
                        files.add(file);
                        variant.getAsJsonObject().add("files", files);
                    }
                }
                Files.createDirectories(mirror);
                Files.writeString(mirror.resolve(name + ".module"), module.toString());
                Files.copy(raw.toPath(), mirror.resolve(raw.getName()));
                // Resolved past the mirror, whose metadata no longer leads to the transform. The mirror already
                // has to exist here: this resolves other configurations, and Gradle remembers a miss for the build.
                var materialized = configuration.filter(file -> file.getName().equals(MaterializeUserdevSources.OUTPUT))
                    .getSingleFile();
                var sourcesJar = mirror.resolve(name + "-sources.jar");
                Files.copy(materialized.toPath(), sourcesJar);
                // Applied here rather than in the transform, so an AT change does not decompile Minecraft again
                if (!ats.isEmpty()) {
                    IMappingFile names;
                    try (var zip = new ZipFile(raw)) {
                        names = IMappingFile.load(zip.getInputStream(zip.getEntry(userdev.getSrgToMcpPath().get())));
                    }
                    try (var archive = FileSystems.newFileSystem(sourcesJar)) {
                        for (var at : ats) {
                            AccessTransformers.applyToSources(
                                archive.getPath("/"), AccessTransformers.remap(Files.readString(at.toPath()), names)
                            );
                        }
                    }
                }
                Files.writeString(marker, sha1);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to mirror userdev sources into " + mirror, e);
            }
        });

        project.getPluginManager()
            .withPlugin(
                "idea", _ -> project.getExtensions().getByType(IdeaModel.class).getModule().setDownloadSources(true)
            );
    }

    public static void registerTransforms(
        Project project, UserdevDependency userdev, CachesExtension caches, FileCollection libraries) {
        var dependencies = project.getDependencies();
        dependencies.getArtifactTypes()
            .named(
                ArtifactTypeDefinition.JAR_TYPE,
                type -> type.getAttributes()
                    .attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW)
                    .attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.ANY)
            );
        var deobf = project.getExtensions().getByType(DeobfExtension.class);
        var accessTransformer = ToolConfigs.get(project, "accesstransformer");
        var mergeTool = ToolConfigs.get(project, "mergetool");
        var decompiler = ToolConfigs.get(project, "decompiler");
        // Every role starts from the same prepared directory, so Minecraft is rebuilt once per userdev artifact
        dependencies.registerTransform(PrepareUserdev.class, transform -> {
            transform.getFrom().attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE);
            transform.getTo().attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.PREPARED_TYPE);
            transform.getParameters().getUniversal().from(userdev.getUniversal());
            transform.getParameters().getLibraries().from(libraries);
            transform.getParameters().getRenamerClasspath().from(deobf.getRenamerClasspath());
            transform.getParameters().getAccessTransformerClasspath().from(accessTransformer);
            transform.getParameters().getMergeToolClasspath().from(mergeTool);
            transform.getParameters().getSharedCacheDirectory().set(caches.getDirectory());
            transform.getParameters().getOffline().set(project.getGradle().getStartParameter().isOffline());
        });
        dependencies.registerTransform(MaterializeUserdevClasses.class, transform -> {
            transform.getFrom().attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW).attribute(UserdevAttributes.ROLE, UserdevAttributes.CLASSES).attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.ANY).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.PREPARED_TYPE);
            transform.getTo().attribute(UserdevAttributes.STAGE, UserdevAttributes.MATERIALIZED).attribute(UserdevAttributes.ROLE, UserdevAttributes.CLASSES).attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.RUNTIME).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE);
            transform.getParameters().getAccessTransformers().from(userdev.getAccessTransformers());
            transform.getParameters().getLibraries().from(libraries);
            transform.getParameters().getRenamerClasspath().from(deobf.getRenamerClasspath());
            transform.getParameters().getAccessTransformerClasspath().from(accessTransformer);
        });
        dependencies.registerTransform(StripHiddenFromUserdev.class, transform -> {
            transform.getFrom().attribute(UserdevAttributes.STAGE, UserdevAttributes.MATERIALIZED).attribute(UserdevAttributes.ROLE, UserdevAttributes.CLASSES).attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.RUNTIME).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE);
            transform.getTo().attribute(UserdevAttributes.STAGE, UserdevAttributes.MATERIALIZED).attribute(UserdevAttributes.ROLE, UserdevAttributes.CLASSES).attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.COMPILE).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE);
            transform.getParameters().getAnnotation().set(userdev.getConfig().map(config -> config.loader().hiddenAnnotation()));
        });
        dependencies.registerTransform(MaterializeUserdevSources.class, transform -> {
            transform.getFrom().attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW).attribute(UserdevAttributes.ROLE, UserdevAttributes.SOURCES).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.PREPARED_TYPE);
            transform.getTo().attribute(UserdevAttributes.STAGE, UserdevAttributes.MATERIALIZED).attribute(UserdevAttributes.ROLE, UserdevAttributes.SOURCES).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE);
            transform.getParameters().getDecompilerClasspath().from(decompiler);
            transform.getParameters().getLibraries().from(libraries);
        });
        for (var side : List.of("client", "server")) {
            var role = side + "-extra";
            dependencies.registerTransform(SelectPrepared.class, transform -> {
                transform.getFrom().attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW).attribute(UserdevAttributes.ROLE, role).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.PREPARED_TYPE);
                transform.getTo().attribute(UserdevAttributes.STAGE, UserdevAttributes.MATERIALIZED).attribute(UserdevAttributes.ROLE, role).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE);
                transform.getParameters().getFile().set(role + ".jar");
            });
        }
        dependencies.registerTransform(SelectPrepared.class, transform -> {
            transform.getFrom().attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.PREPARED_TYPE);
            transform.getTo().attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.SRG_TYPE);
            transform.getParameters().getFile().set(PrepareUserdev.MINECRAFT_SRG);
        });
    }

    static String camelCase(String hyphenated) {
        var name = new StringBuilder();
        for (var part : hyphenated.split("-")) {
            name.append(StringUtils.capitalize(part));
        }
        return name.toString();
    }

    private static void configureRun(
        RunMinecraft task, Side side, UserdevDependency userdev, CachesExtension caches, MinecraftExtension minecraft,
        boolean offline, Directory runDirectory, Provider<File> natives) {
        MinecraftRuns.caches(task, caches, minecraft.getVersionMeta(), offline);
        task.getSide().set(side);
        task.getEnv().set(Environment.CLEANROOM);
        task.getMinecraftVersion().set(userdev.getMinecraftVersion());
        task.setWorkingDir(runDirectory);
        task.getNatives().fileProvider(natives);
    }

    private static NamedDomainObjectProvider<Configuration> sideConfiguration(
        Project project, UserdevDependency userdev, String role) {
        var configuration = Objects.config(
            project, "_cleanroomUserdev" + camelCase(role), "Internal " + role + " userdev resources."
        );
        configuration.configure(value -> value.attributes(attributes -> {
            attributes.attribute(UserdevAttributes.STAGE, UserdevAttributes.MATERIALIZED);
            attributes.attribute(UserdevAttributes.ROLE, role);
        }));
        var dependency = (ExternalModuleDependency) userdev.getModuleDependency().copy();
        dependency.attributes(attributes -> attributes.attribute(UserdevAttributes.ROLE, role));
        project.getDependencies().add(configuration.getName(), dependency);
        return configuration;
    }

    /**
     * The natives the published module lists for this machine's platform. LWJGL 3 loads them off the
     * classpath, and the module publishes one variant per classifier so only this platform's are resolved.
     */
    private static NamedDomainObjectProvider<Configuration> nativesConfiguration(
        Project project, UserdevDependency userdev) {
        var platform = Natives.canonical(Platform.current());
        var objects = project.getObjects();
        var configuration = Objects.config(
            project, "_cleanroomUserdevNatives", "Internal native libraries for " + platform.id() + "."
        );
        configuration.configure(value -> value.attributes(attributes -> {
            attributes.attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW);
            attributes.attribute(UserdevAttributes.ROLE, UserdevAttributes.NATIVES);
            attributes.attribute(
                OperatingSystemFamily.OPERATING_SYSTEM_ATTRIBUTE,
                objects.named(OperatingSystemFamily.class, platform.operatingSystem().id())
            );
            attributes.attribute(
                MachineArchitecture.ARCHITECTURE_ATTRIBUTE,
                objects.named(MachineArchitecture.class, Natives.machineArchitecture(platform))
            );
        }));
        project.getDependencies().add(configuration.getName(), rawDependency(userdev, UserdevAttributes.NATIVES));
        return configuration;
    }

    /**
     * The libraries the userdev module declares, which is the type hierarchy
     * the renamer resolves a published mod against. The module's own MCP-named jar is filtered out.
     * The SRG-named Minecraft hierarchy travels inside the artifact instead, extracted by {@code useUserdev}.
     */
    private static FileCollection hierarchyConfiguration(Project project, UserdevDependency userdev) {
        var objects = project.getObjects();
        var configuration = Objects.config(
            project, HIERARCHY_CONFIGURATION, "Internal libraries the deobf renamer resolves types against."
        );
        configuration.configure(value -> value.attributes(attributes -> {
            attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.class, Usage.JAVA_RUNTIME));
            attributes.attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.class, Category.LIBRARY));
            attributes.attribute(
                LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.class, LibraryElements.JAR)
            );
            attributes.attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW);
            attributes.attribute(UserdevAttributes.ROLE, UserdevAttributes.CLASSES);
        }));
        project.getDependencies().add(configuration.getName(), rawDependency(userdev, UserdevAttributes.CLASSES));
        var declared = userdev.getModuleDependency();
        return objects.fileCollection()
            .from(configuration.map(value -> value.getIncoming()
                .artifactView(view -> view.componentFilter(id -> !(id instanceof ModuleComponentIdentifier module) ||
                    !(declared.getName().equals(module.getModule()) && declared.getGroup().equals(module.getGroup()))))
                .getFiles()));
    }

    private static ExternalModuleDependency rawDependency(UserdevDependency userdev, String role) {
        var dependency = (ExternalModuleDependency) userdev.getModuleDependency().copy();
        dependency.attributes(attributes -> {
            attributes.attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW);
            attributes.attribute(UserdevAttributes.ROLE, role);
        });
        return dependency;
    }

    /**
     * Has the Mixin annotation processor write a refmap into the class output, where both jars pick it up.
     * The path is absolute because each of Mixin's processors writes the file, which the Filer allows once.
     */
    public abstract static class RefmapArguments implements CommandLineArgumentProvider {

        @InputFile
        @PathSensitive(PathSensitivity.NONE)
        public abstract RegularFileProperty getMappings();

        @OutputFile
        public abstract RegularFileProperty getRefmap();

        @Override
        public Iterable<String> asArguments() {
            return List.of(
                "-AmappingTypes=tsrg", "-AdefaultObfuscationEnv=searge",
                "-AreobfTsrgFile=" + this.getMappings().get().getAsFile().getAbsolutePath(),
                "-AoutRefMapFile=" + this.getRefmap().get().getAsFile().getAbsolutePath()
            );
        }

    }

}
