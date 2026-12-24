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
import com.cleanroommc.gradle.api.ext.ModSpec;
import com.cleanroommc.gradle.api.schema.UserdevConfig;
import com.cleanroommc.gradle.api.task.Tasks;
import com.cleanroommc.gradle.api.task.common.CheckJar;
import com.cleanroommc.gradle.api.task.common.WriteModDescriptor;
import com.cleanroommc.gradle.api.task.mc.RunMinecraft;
import com.cleanroommc.gradle.api.task.userdev.ExtractUserdevFile;
import com.cleanroommc.gradle.api.userdev.AccessTransformers;
import com.cleanroommc.gradle.api.userdev.IndexHiddenApi;
import com.cleanroommc.gradle.api.userdev.JarInJar;
import com.cleanroommc.gradle.api.userdev.MaterializeUserdevClasses;
import com.cleanroommc.gradle.api.userdev.MaterializeUserdevSources;
import com.cleanroommc.gradle.api.userdev.PrepareUserdev;
import com.cleanroommc.gradle.api.userdev.SelectPrepared;
import com.cleanroommc.gradle.api.userdev.SelectUserdevClasses;
import com.cleanroommc.gradle.api.userdev.CheckScalaVersion;
import com.cleanroommc.gradle.api.userdev.StripHiddenFromDependency;
import com.cleanroommc.gradle.api.userdev.StripHiddenFromUserdev;
import com.cleanroommc.gradle.api.userdev.UserdevAttributes;
import com.cleanroommc.gradle.api.userdev.UserdevDependency;
import com.cleanroommc.gradle.api.util.Configurations;
import com.cleanroommc.gradle.api.util.Environment;
import com.cleanroommc.gradle.api.util.IO;
import com.cleanroommc.gradle.api.util.ModJar;
import com.cleanroommc.gradle.api.util.Natives;
import com.cleanroommc.gradle.api.util.ProjectCoordinates;
import com.cleanroommc.gradle.api.util.Property;
import com.cleanroommc.gradle.api.util.SourceSets;
import com.cleanroommc.gradle.api.util.Strings;
import com.cleanroommc.gradle.api.util.dist.Repository;
import com.cleanroommc.platformutils.Platform;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.gradle.api.Action;
import org.gradle.api.NamedDomainObjectProvider;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.ExternalModuleDependency;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.type.ArtifactTypeDefinition;
import org.gradle.api.attributes.Category;
import org.gradle.api.attributes.DocsType;
import org.gradle.api.component.AdhocComponentWithVariants;
import org.gradle.api.file.Directory;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.plugins.JvmToolchainsPlugin;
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
import org.gradle.language.jvm.tasks.ProcessResources;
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
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;

public final class UserDevTasks {

    private static final String RUNS_GROUP = "cleanroom runs";
    private static final String HIERARCHY_CONFIGURATION = "_cleanroomUserdevHierarchy";
    // Matches the version Cleanroom's ScalaProvider downloads, the userdev does not name it
    private static final String SCALA_PARSER_COMBINATORS = "2.5.0";

    public final NamedDomainObjectProvider<Configuration> clientExtra;
    public final NamedDomainObjectProvider<Configuration> serverExtra;
    public final NamedDomainObjectProvider<Configuration> natives;
    public final TaskProvider<ExtractUserdevFile> extractMcpToSrg;
    public final TaskProvider<ExtractUserdevFile> extractSrgToMcp;
    public final TaskProvider<RenameJar> reobfJar;
    public final TaskProvider<RunMinecraft> runClient;
    public final TaskProvider<RunMinecraft> runServer;

    public UserDevTasks(Project project, CleanroomExtension cleanroom, ProjectCoordinates coordinates,
            UserdevDependency userdev, VanillaTasks vanilla) {
        var caches = cleanroom.getCaches();
        var bedrock = userdev.supportsBedrock();
        var hierarchy = hierarchyConfiguration(project, userdev);
        registerTransforms(project, userdev, caches, hierarchy);

        this.clientExtra = sideConfiguration(project, userdev, UserdevAttributes.CLIENT_EXTRA);
        this.serverExtra = sideConfiguration(project, userdev, UserdevAttributes.SERVER_EXTRA);
        this.natives = nativesConfiguration(project, userdev);

        var sourceSets = SourceSets.container(project);
        var main = sourceSets.named(SourceSet.MAIN_SOURCE_SET_NAME);

        project.getDependencies().add(JavaPlugin.COMPILE_ONLY_CONFIGURATION_NAME, project.files(this.clientExtra));
        stripDependencies(project, userdev);
        // The variant other projects compile against. Gradle publishes the configuration's own attributes, not these.
        project.getConfigurations()
                .named(JavaPlugin.API_ELEMENTS_CONFIGURATION_NAME)
                .configure(configuration -> configuration.getOutgoing()
                        .getVariants()
                        .configureEach(variant -> variant.getAttributes()
                                .attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.ANY)));
        sourceSets.configureEach(sourceSet -> project.getConfigurations()
                .named(sourceSet.getCompileClasspathConfigurationName())
                .configure(configuration -> configuration.getAttributes()
                        .attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.COMPILE)));
        // IntelliJ merges both classpaths into one library
        if (project.getProviders().systemProperty("idea.sync.active").map(Boolean::parseBoolean).getOrElse(false)) {
            sourceSets.configureEach(sourceSet -> project.getConfigurations()
                    .named(sourceSet.getRuntimeClasspathConfigurationName())
                    .configure(configuration -> configuration.getAttributes()
                            .attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.COMPILE)));
        }

        var buildFile = project.getBuildFile().getAbsolutePath();
        var primerClass = userdev.getConfig().map(config -> config.loader().primerClass());
        var checkModJar = project.getObjects().newInstance(CheckJar.class, false, buildFile);
        checkModJar.getPrimerClass().set(primerClass);
        var jar = project.getTasks().named("jar", Jar.class);
        jar.configure(task -> {
            task.getArchiveClassifier().convention("mcp");
            task.getInputs().property("cleanroomBedrock", bedrock);
            task.getInputs().property("cleanroomPrimerClass", primerClass);
            task.doLast("checkModJar", archive -> {
                if (bedrock.get()) {
                    checkModJar.execute(archive);
                }
            });
        });
        var version = coordinates.getVersion();
        project.getTasks().named(JavaPlugin.PROCESS_RESOURCES_TASK_NAME, ProcessResources.class).configure(task -> {
            task.getInputs().property("cleanroomVersion", version);
            task.getInputs().property("cleanroomBedrock", bedrock);
            task.filesMatching(List.of(ModJar.MOD_FILE, ModJar.STRATUM_FILE), details -> {
                if (bedrock.get()) {
                    details.filter(line -> line.replace("${version}", version.get()));
                }
            });
        });
        for (var name : new String[] { "apiElements", "runtimeElements" }) {
            project.getConfigurations().named(name).configure(configuration -> {
                // Maven's main artifact is MCP even though the local archive has an MCP classifier.
                configuration.getOutgoing().getArtifacts().clear();
                configuration.getOutgoing().artifact(jar, artifact -> artifact.setClassifier(null));
            });
        }
        var renamer = project.getExtensions().getByType(RenamerExtension.class);
        this.extractMcpToSrg = extractMappings(project, caches, userdev, "extractUserdevMcpToSrg", "mcp2srg.tsrg",
                userdev.getMcpToSrgPath());
        this.extractSrgToMcp = extractMappings(project, caches, userdev, "extractUserdevSrgToMcp", "srg2mcp.tsrg",
                userdev.getSrgToMcpPath());
        var deobf = project.getExtensions().getByType(DeobfExtension.class);
        deobf.useUserdev(userdev.getRawConfiguration());
        deobf.getAccessTransformers().from(userdev.getAccessTransformers());
        deobf.getAccessTransformerClasspath().from(ToolConfigs.get(project, "accesstransformer"));
        deobf.getJarInJar().set(bedrock);
        deobf.getSrgLibraries().from(hierarchy);
        deobf.getSrgLibraries()
                .from(userdev.getRawConfiguration()
                                .getIncoming()
                                .artifactView(view -> view.getAttributes()
                                        .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE,
                                                UserdevAttributes.SRG_TYPE))
                                .getFiles());

        var userdevGraph = project.getConfigurations()
                .named(HIERARCHY_CONFIGURATION)
                .flatMap(value -> value.getIncoming().getResolutionResult().getRootComponent());
        var jij = new JarInJar(project, cleanroom.getJij(), userdevGraph, bedrock);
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
                try {
                    var names = ModJar.read(output).accessTransformers(bedrock.get());
                    if (names.isEmpty()) {
                        return;
                    }
                    var mappings = IMappingFile.load(mcpToSrg.get().getAsFile());
                    try (var archive = FileSystems.newFileSystem(output)) {
                        for (var name : names) {
                            var at = archive.getPath("META-INF", name);
                            if (Files.isRegularFile(at)) {
                                Files.writeString(at, AccessTransformers.remap(Files.readString(at), mappings));
                            }
                        }
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to remap the access transformers in " + output, e);
                }
            });
            jij.nestInto(task, task.getOutput(), task.getMap());
            // Last, so it hashes the final bytes. Bedrock skips the check in development, so only this jar needs it.
            task.doLast("writeDigest", t -> {
                if (!bedrock.get()) {
                    return;
                }
                var output = ((RenameJar) t).getOutput().get().getAsFile().toPath();
                try {
                    if (!ModJar.read(output).checkForTamper()) {
                        return;
                    }
                    var digest = ModJar.digest(output);
                    try (var archive = FileSystems.newFileSystem(output)) {
                        var entry = archive.getPath(ModJar.DIGEST_FILE);
                        Files.createDirectories(entry.getParent());
                        Files.writeString(entry, digest);
                        Files.setLastModifiedTime(entry, FileTime.fromMillis(JarInJar.CONSTANT_TIME));
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to write the digest of " + output, e);
                }
            });
        });
        project.getTasks().named("assemble").configure(task -> task.dependsOn(this.reobfJar));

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
            for (var name : List.of(sourceSet.getCompileClasspathConfigurationName(),
                    sourceSet.getRuntimeClasspathConfigurationName())) {
                project.getConfigurations().named(name).configure(configuration -> {
                    configuration.getAttributes().attributeProvider(UserdevAttributes.STRATA, bedrock);
                    JarInJar.pin(project, configuration, userdevGraph);
                });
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
                    .filter(id -> id != null
                            && id.getGroup().equals("com.cleanroommc")
                            && Set.of("cleanmix", "mixinextras-common").contains(id.getName()))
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

        var scala = project.getObjects().property(Boolean.class).convention(false);
        // Gradle picks the Scala compiler's version from scala3-library_3, which brings scala-library along
        var scalaLibraries = scala.filter(enabled -> enabled)
                .flatMap(_ -> userdev.getScalaVersion())
                .map(scalaVersion -> List.<Dependency>of(
                        project.getDependencyFactory().create("org.scala-lang", "scala3-library_3", scalaVersion),
                        project.getDependencyFactory()
                                .create("org.scala-lang.modules", "scala-parser-combinators_3",
                                        SCALA_PARSER_COMBINATORS)))
                .orElse(List.of());
        // Cleanroom takes Scala off the classpath when it is there, so a debugger sees the jars the IDE indexes
        project.getConfigurations()
                .named(JavaPlugin.IMPLEMENTATION_CONFIGURATION_NAME)
                .configure(configuration -> configuration.getDependencies().addAllLater(scalaLibraries));
        cleanroom.onDescriptorDeclared(declared -> {
            project.afterEvaluate(_ -> {
                userdev.requireBedrock("cleanroom.mod { }");
                var scalaVersion = userdev.getScalaVersion().getOrNull();
                if (!scala.get() || scalaVersion == null) {
                    return;
                }
                var check = Tasks.register(project, "checkScalaVersion", CheckScalaVersion.class);
                check.configure(task -> {
                    task.setDescription("Fails when a dependency needs a newer Scala than Cleanroom supplies.");
                    task.getSupplied()
                            .set(Map.of("org.scala-lang:scala-library", scalaVersion, "org.scala-lang:scala3-library_3",
                                    scalaVersion, "org.scala-lang.modules:scala-parser-combinators_3",
                                    SCALA_PARSER_COMBINATORS));
                    for (var name : List.of(JavaPlugin.COMPILE_CLASSPATH_CONFIGURATION_NAME,
                            JavaPlugin.RUNTIME_CLASSPATH_CONFIGURATION_NAME)) {
                        task.getRoots()
                                .add(project.getConfigurations()
                                        .named(name)
                                        .flatMap(configuration -> configuration.getIncoming()
                                                .getResolutionResult()
                                                .getRootComponent()));
                    }
                    task.getBuildFile().set(buildFile);
                });
                project.getTasks()
                        .named(JavaPlugin.COMPILE_JAVA_TASK_NAME)
                        .configure(task -> task.dependsOn(check));
            });
            var spec = (ModSpec) declared;
            scala.set(spec.getScala().convention(false));
            spec.getScalaVersion().convention(userdev.getScalaVersion());
            var output = project.getLayout().getBuildDirectory().dir("cleanroom/descriptor");
            // The block's own output is a resources directory too, and never a hand-written descriptor
            var resourceDirectories = project.provider(() -> main.get()
                    .getResources()
                    .getSrcDirs()
                    .stream()
                    .filter(directory -> !directory.equals(output.get().getAsFile()))
                    .toList());
            spec.getVersion().convention(version);
            spec.getAccessTransformers()
                    .convention(resourceDirectories.map(directories -> userdev.getAccessTransformers()
                            .getFiles()
                            .stream()
                            .filter(at -> directories.stream()
                                    .anyMatch(directory -> new File(directory, "META-INF/" + at.getName()).equals(at)))
                            .map(File::getName)
                            .toList()));
            var write = Tasks.register(project, "writeModDescriptor", WriteModDescriptor.class);
            write.configure(task -> {
                task.setDescription("Writes the mod.json that cleanroom.mod { } declares.");
                task.getFileName().set(ModJar.MOD_FILE);
                task.getContent().set(project.provider(() -> WriteModDescriptor.format(spec.toJson())));
                task.getHandWritten()
                        .from(resourceDirectories.map(directories -> directories.stream()
                                .map(directory -> new File(directory, ModJar.MOD_FILE))
                                .toList()));
                task.getBuildFile().set(buildFile);
                task.getOutput().set(output);
            });
            main.configure(sourceSet -> sourceSet.getResources().srcDir(write));
        });

        var runtimeClasspath = project.getObjects().fileCollection().from(main.map(SourceSet::getRuntimeClasspath));
        var srgToMcp = this.extractSrgToMcp.flatMap(ExtractUserdevFile::getOutput);
        var mcpToSrgFile = project.files(this.extractMcpToSrg.flatMap(ExtractUserdevFile::getOutput));
        Action<RunMinecraft> modRun = task -> {
            task.dependsOn(main.map(SourceSet::getClassesTaskName));
            task.systemProperty("cleanroom.scala", scala);
            jij.listForRun(task, main, caches.getLocalDirectory().file("jij/" + task.getName() + ".mf"), mcpToSrgFile);
        };
        this.runClient = registerRun(project, cleanroom, userdev, vanilla, Side.CLIENT, srgToMcp, project.files(
                        runtimeClasspath, this.clientExtra, this.natives),
                modRun);
        this.runServer = registerRun(project, cleanroom, userdev, vanilla, Side.SERVER, srgToMcp, project.files(
                        runtimeClasspath, this.serverExtra, this.natives),
                modRun);

        // The transforms cannot reach an IDE, which takes sources by classifier from a repository
        var wantsSources = project.getProviders()
                .systemProperty("idea.sync.active")
                .map(Boolean::parseBoolean)
                .orElse(Property.USERDEV_SOURCES.bool(project.getProviders()));
        project.afterEvaluate(_ -> {
            var raw = userdev.getRawArtifact().get().getAsFile();
            if (!project.getConfigurations().getByName(JarInJar.CONFIGURATION).getAllDependencies().isEmpty()) {
                userdev.requireBedrock("Jar-in-Jar");
            }
            var name = raw.getName().substring(0, raw.getName().length() - ".jar".length());
            var mirror = Repository.userdevSourcesMirror(project)
                    .dir("com/cleanroommc/cleanroom-userdev/" + name.substring("cleanroom-userdev-".length()))
                    .getAsFile()
                    .toPath();
            var marker = mirror.resolve("raw.sha1");
            var ats = userdev.getAccessTransformers().getFiles();
            // Another plugin version may write other sources from the same artifact
            var sha1 = IO.sha1(IO.sha1(raw) + UserDevTasks.class.getPackage().getImplementationVersion());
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
                sources.attributes(attributes -> attributes.attribute(UserdevAttributes.ROLE,
                        UserdevAttributes.SOURCES));
                var configuration = project.getConfigurations().create(Repository.USERDEV_SOURCES_CONFIGURATION);
                configuration.setCanBeConsumed(false);
                configuration.getDependencies().add(sources);
                configuration.attributes(attributes -> {
                    attributes.attribute(Category.CATEGORY_ATTRIBUTE, project.getObjects()
                                    .named(Category.class, Category.DOCUMENTATION));
                    attributes.attribute(DocsType.DOCS_TYPE_ATTRIBUTE, project.getObjects()
                                    .named(DocsType.class, DocsType.SOURCES));
                });
                var metadata = new File(raw.getParentFile(), name + ".module");
                // Gradle's module cache keeps each file of a version under its own hash directory
                var hashes = raw.getParentFile().getParentFile().listFiles(File::isDirectory);
                if (hashes != null) {
                    for (var i = 0; !metadata.isFile() && i < hashes.length; i++) {
                        metadata = new File(hashes[i], name + ".module");
                    }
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
                            AccessTransformers.applyToSources(archive.getPath("/"), AccessTransformers.remap(
                                            Files.readString(at.toPath()), names));
                        }
                    }
                }
                Files.writeString(marker, sha1);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to mirror userdev sources into " + mirror, e);
            }
        });

        project.getPluginManager()
                .withPlugin("idea",
                        _ -> project.getExtensions().getByType(IdeaModel.class).getModule().setDownloadSources(true));
    }

    public static void registerStratumRuns(Project project, CleanroomExtension cleanroom, String version) {
        project.getPluginManager().apply(JvmToolchainsPlugin.class);
        project.getDependencies().getArtifactTypes().maybeCreate(ArtifactTypeDefinition.JAR_TYPE);
        var caches = cleanroom.getCaches();
        var userdev = new UserdevDependency(project, version);
        cleanroom.getRegisteredUserdev().set(userdev);
        project.afterEvaluate(_ -> userdev.requireBedrock("Running a stratum"));
        registerTransforms(project, userdev, caches, hierarchyConfiguration(project, userdev));
        var vanilla = new VanillaTasks(project, caches, cleanroom.getMinecraft());
        var mappings = extractMappings(project, caches, userdev, "extractUserdevSrgToMcp", "srg2mcp.tsrg",
                userdev.getSrgToMcpPath()).flatMap(ExtractUserdevFile::getOutput);
        var game = Configurations.resolvable(project, "_cleanroomStratumGame", "Cleanroom for stratum runs.");
        game.configure(configuration -> configuration.attributes(attributes -> {
            Configurations.javaRuntimeJar(project.getObjects(), attributes);
            attributes.attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.RUNTIME);
        }));
        project.getDependencies().add(game.getName(), userdev.getModuleDependency());
        var jar = project.getTasks().named("jar", Jar.class);
        var natives = nativesConfiguration(project, userdev);
        for (var side : Side.values()) {
            var extra = sideConfiguration(project, userdev,
                    side.isClient() ? UserdevAttributes.CLIENT_EXTRA : UserdevAttributes.SERVER_EXTRA);
            registerRun(project, cleanroom, userdev, vanilla, side, mappings, project.files(game, jar, extra, natives),
                    task -> task.systemProperty("cleanroom.scala", false));
        }
    }

    public static void registerTransforms(Project project, UserdevDependency userdev, CachesExtension caches,
            FileCollection libraries) {
        var dependencies = project.getDependencies();
        dependencies.getArtifactTypes()
                .named(ArtifactTypeDefinition.JAR_TYPE, type -> type.getAttributes()
                                .attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW)
                                .attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.ANY));
        var deobf = project.getExtensions().getByType(DeobfExtension.class);
        var accessTransformer = ToolConfigs.get(project, "accesstransformer");
        var mergeTool = ToolConfigs.get(project, "mergetool");
        var decompiler = ToolConfigs.get(project, "decompiler");
        // Every role starts from the same prepared directory, so Minecraft is rebuilt once per userdev artifact
        dependencies.registerTransform(PrepareUserdev.class, transform -> {
            transform.getFrom()
                    .attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW)
                    .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE);
            transform.getTo()
                    .attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW)
                    .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.PREPARED_TYPE);
            transform.getParameters().getUniversal().from(userdev.getUniversal());
            transform.getParameters().getLibraries().from(libraries);
            transform.getParameters().getRenamerClasspath().from(deobf.getRenamerClasspath());
            transform.getParameters().getAccessTransformerClasspath().from(accessTransformer);
            transform.getParameters().getMergeToolClasspath().from(mergeTool);
            transform.getParameters().getSharedCacheDirectory().set(caches.getDirectory());
            transform.getParameters().getOffline().set(project.getGradle().getStartParameter().isOffline());
        });
        dependencies.registerTransform(MaterializeUserdevClasses.class, transform -> {
            transform.getFrom()
                    .attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW)
                    .attribute(UserdevAttributes.ROLE, UserdevAttributes.CLASSES)
                    .attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.ANY)
                    .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.PREPARED_TYPE);
            transform.getTo()
                    .attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW)
                    .attribute(UserdevAttributes.ROLE, UserdevAttributes.CLASSES)
                    .attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.ANY)
                    .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.CLASSES_TYPE);
            transform.getParameters().getAccessTransformers().from(userdev.getAccessTransformers());
            transform.getParameters().getLibraries().from(libraries);
            transform.getParameters().getRenamerClasspath().from(deobf.getRenamerClasspath());
            transform.getParameters().getAccessTransformerClasspath().from(accessTransformer);
        });
        var hiddenAnnotation = userdev.getConfig().map(config -> config.loader().hiddenAnnotation());
        dependencies.registerTransform(SelectUserdevClasses.class, transform -> {
            transform.getFrom()
                    .attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW)
                    .attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.ANY)
                    .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.CLASSES_TYPE);
            transform.getTo()
                    .attribute(UserdevAttributes.STAGE, UserdevAttributes.MATERIALIZED)
                    .attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.RUNTIME)
                    .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE);
        });
        dependencies.registerTransform(IndexHiddenApi.class, transform -> {
            transform.getFrom()
                    .attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.ANY)
                    .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.CLASSES_TYPE);
            transform.getTo().attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.HIDDEN_TYPE);
            transform.getParameters().getAnnotation().set(hiddenAnnotation);
        });
        dependencies.registerTransform(StripHiddenFromUserdev.class, transform -> {
            transform.getFrom()
                    .attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW)
                    .attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.ANY)
                    .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.CLASSES_TYPE);
            transform.getTo()
                    .attribute(UserdevAttributes.STAGE, UserdevAttributes.MATERIALIZED)
                    .attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.COMPILE)
                    .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE);
            transform.getParameters().getAnnotation().set(hiddenAnnotation);
        });
        dependencies.registerTransform(MaterializeUserdevSources.class, transform -> {
            transform.getFrom()
                    .attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW)
                    .attribute(UserdevAttributes.ROLE, UserdevAttributes.SOURCES)
                    .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.PREPARED_TYPE);
            transform.getTo()
                    .attribute(UserdevAttributes.STAGE, UserdevAttributes.MATERIALIZED)
                    .attribute(UserdevAttributes.ROLE, UserdevAttributes.SOURCES)
                    .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE);
            transform.getParameters().getDecompilerClasspath().from(decompiler);
            transform.getParameters().getLibraries().from(libraries);
        });
        for (var side : List.of("client", "server")) {
            var role = side + "-extra";
            dependencies.registerTransform(SelectPrepared.class, transform -> {
                transform.getFrom()
                        .attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW)
                        .attribute(UserdevAttributes.ROLE, role)
                        .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.PREPARED_TYPE);
                transform.getTo()
                        .attribute(UserdevAttributes.STAGE, UserdevAttributes.MATERIALIZED)
                        .attribute(UserdevAttributes.ROLE, role)
                        .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE);
                transform.getParameters().getFile().set(role + ".jar");
            });
        }
        dependencies.registerTransform(SelectPrepared.class, transform -> {
            transform.getFrom()
                    .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.PREPARED_TYPE);
            transform.getTo().attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.SRG_TYPE);
            transform.getParameters().getFile().set(PrepareUserdev.MINECRAFT_SRG);
        });
    }

    /**
     * Other mods on the compile classpath extend and name what the loader hides, so it has to go from them as well.
     */
    private static void stripDependencies(Project project, UserdevDependency userdev) {
        var dependencies = project.getDependencies();
        var index = Configurations.resolvable(project, "_cleanroomUserdevHidden",
                "Internal index of what the loader hides.");
        index.configure(configuration -> {
            configuration.setTransitive(false);
            configuration.attributes(attributes -> {
                Configurations.javaRuntimeJar(project.getObjects(), attributes);
                attributes.attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW);
                attributes.attribute(UserdevAttributes.ROLE, UserdevAttributes.CLASSES);
            });
        });
        dependencies.add(index.getName(), rawDependency(userdev, UserdevAttributes.CLASSES));
        var hidden = index.map(configuration -> configuration.getIncoming()
                .artifactView(view -> view.getAttributes()
                        .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, UserdevAttributes.HIDDEN_TYPE))
                .getFiles());
        for (var type : List.of(ArtifactTypeDefinition.JAR_TYPE, ArtifactTypeDefinition.JVM_CLASS_DIRECTORY)) {
            dependencies.registerTransform(StripHiddenFromDependency.class, transform -> {
                transform.getFrom()
                        .attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.ANY)
                        .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, type);
                transform.getTo()
                        .attribute(UserdevAttributes.VISIBILITY, UserdevAttributes.COMPILE)
                        .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, type);
                transform.getParameters().getHiddenApi().from(hidden);
                transform.getParameters()
                        .getAnnotation()
                        .set(userdev.getConfig().map(config -> config.loader().hiddenAnnotation()));
            });
        }
    }

    private static TaskProvider<ExtractUserdevFile> extractMappings(Project project, CachesExtension caches,
            UserdevDependency userdev, String taskName, String output, Provider<String> entry) {
        var extract = Tasks.register(project, taskName, ExtractUserdevFile.class);
        extract.configure(task -> {
            task.getUserdevArtifact().set(userdev.getRawArtifact());
            task.getEntryPath().set(entry);
            task.getOutput().set(caches.getLocalDirectory().file("userdev/" + output));
        });
        return extract;
    }

    private static TaskProvider<RunMinecraft> registerRun(Project project, CleanroomExtension cleanroom,
            UserdevDependency userdev, VanillaTasks vanilla, Side side, Provider<?> srgToMcp, FileCollection classpath,
            Action<RunMinecraft> configure) {
        var client = side.isClient();
        var run = RunRegistry.register(project, client ? "runClient" : "runServer", RunMinecraft.class);
        var config = userdev.getConfig().map(value -> client ? value.runs().client() : value.runs().server());
        var offline = project.getGradle().getStartParameter().isOffline();
        var directory = project.getLayout().getProjectDirectory().dir(client ? "run/client" : "run/server");
        var natives = vanilla.extractNatives.map(Copy::getDestinationDir);
        RunRegistry.configure(project, run, task -> {
            task.setGroup(RUNS_GROUP);
            if (client) {
                task.dependsOn(vanilla.downloadAssets);
            }
            configureRun(task, side, userdev, cleanroom.getCaches(), cleanroom.getMinecraft(), offline, directory,
                    natives);
            task.classpath(classpath);
            configure.execute(task);
            MinecraftRuns.fml(task, client, config.map(UserdevConfig.Run::launchClass),
                    config.map(UserdevConfig.Run::tweakClass), config.map(UserdevConfig.Run::jvmArgs), srgToMcp);
        });
        return run;
    }

    private static void configureRun(RunMinecraft task, Side side, UserdevDependency userdev, CachesExtension caches,
            MinecraftExtension minecraft, boolean offline, Directory runDirectory, Provider<File> natives) {
        MinecraftRuns.caches(task, caches, minecraft.getVersionMeta(), offline);
        task.getSide().set(side);
        task.getEnv().set(Environment.CLEANROOM);
        task.getMinecraftVersion().set(userdev.getMinecraftVersion());
        task.setWorkingDir(runDirectory);
        task.getNatives().fileProvider(natives);
    }

    private static NamedDomainObjectProvider<Configuration> sideConfiguration(Project project,
            UserdevDependency userdev, String role) {
        var configuration = Configurations.resolvable(project, "_cleanroomUserdev" + Strings.camelCase(role),
                "Internal " + role + " userdev resources.");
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
    private static NamedDomainObjectProvider<Configuration> nativesConfiguration(Project project,
            UserdevDependency userdev) {
        var platform = Natives.canonical(Platform.current());
        var objects = project.getObjects();
        var configuration = Configurations.resolvable(project, "_cleanroomUserdevNatives",
                "Internal native libraries for " + platform.id() + ".");
        configuration.configure(value -> value.attributes(attributes -> {
            attributes.attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW);
            attributes.attribute(UserdevAttributes.ROLE, UserdevAttributes.NATIVES);
            attributes.attribute(OperatingSystemFamily.OPERATING_SYSTEM_ATTRIBUTE, objects.named(
                            OperatingSystemFamily.class, platform.operatingSystem().id()));
            attributes.attribute(MachineArchitecture.ARCHITECTURE_ATTRIBUTE, objects.named(MachineArchitecture.class,
                            Natives.machineArchitecture(platform)));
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
        var configuration = Configurations.resolvable(project, HIERARCHY_CONFIGURATION,
                "Internal libraries the deobf renamer resolves types against.");
        configuration.configure(value -> value.attributes(attributes -> {
            Configurations.javaRuntimeJar(objects, attributes);
            attributes.attribute(UserdevAttributes.STAGE, UserdevAttributes.RAW);
            attributes.attribute(UserdevAttributes.ROLE, UserdevAttributes.CLASSES);
        }));
        project.getDependencies().add(configuration.getName(), rawDependency(userdev, UserdevAttributes.CLASSES));
        var declared = userdev.getModuleDependency();
        return objects.fileCollection()
                .from(configuration.map(value -> value.getIncoming()
                        .artifactView(view -> view.componentFilter(id -> !(id instanceof ModuleComponentIdentifier module)
                                || !(declared.getName().equals(module.getModule())
                                        && declared.getGroup().equals(module.getGroup()))))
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
            return List.of("-AmappingTypes=tsrg", "-AdefaultObfuscationEnv=searge",
                    "-AreobfTsrgFile=" + this.getMappings().get().getAsFile().getAbsolutePath(),
                    "-AoutRefMapFile=" + this.getRefmap().get().getAsFile().getAbsolutePath());
        }

    }

}
