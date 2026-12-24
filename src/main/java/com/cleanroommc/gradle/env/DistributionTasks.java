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

import com.cleanroommc.gradle.api.Meta;
import com.cleanroommc.gradle.api.ext.CachesExtension;
import com.cleanroommc.gradle.api.ext.LoaderExtension;
import com.cleanroommc.gradle.api.ext.MinecraftExtension;
import com.cleanroommc.gradle.api.ext.PatchDevEnvironment;
import com.cleanroommc.gradle.api.ext.PatchesExtension;
import com.cleanroommc.gradle.api.schema.UserdevConfig;
import com.cleanroommc.gradle.api.task.IntermediateProcessor;
import com.cleanroommc.gradle.api.task.Tasks;
import com.cleanroommc.gradle.api.task.dist.PublishMmcPackZip;
import com.cleanroommc.gradle.api.task.dist.WriteInstallProfile;
import com.cleanroommc.gradle.api.task.dist.WriteUserdevConfig;
import com.cleanroommc.gradle.api.task.dist.WriteUserdevDiff;
import com.cleanroommc.gradle.api.task.mcp.WriteMappings;
import com.cleanroommc.gradle.api.task.patch.GenerateBinPatches;
import com.cleanroommc.gradle.api.task.sas.CheckSAS;
import com.cleanroommc.gradle.api.task.sas.StripSideOnlyJar;
import com.cleanroommc.gradle.api.userdev.StripHiddenFromUserdev;
import com.cleanroommc.gradle.api.userdev.UserdevAttributes;
import com.cleanroommc.gradle.api.util.Configurations;
import com.cleanroommc.gradle.api.util.Natives;
import com.cleanroommc.gradle.api.util.ProjectCoordinates;
import com.cleanroommc.gradle.api.util.Providers;
import com.cleanroommc.gradle.api.util.Strings;
import com.cleanroommc.gradle.api.util.dist.LibraryJson;
import com.cleanroommc.gradle.api.util.dist.MinecraftPackages;
import com.cleanroommc.gradle.api.util.dist.NativeJars;
import com.cleanroommc.gradle.api.util.dist.ResolvedLibraries;
import com.cleanroommc.launcherutils.Coordinate;
import com.cleanroommc.launcherutils.version.Library;
import com.cleanroommc.launcherutils.version.VersionJson;
import com.cleanroommc.platformutils.Platform;

import de.undercouch.gradle.tasks.download.Download;

import org.gradle.api.Action;
import org.gradle.api.GradleException;
import org.gradle.api.NamedDomainObjectProvider;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.repositories.MavenArtifactRepository;
import org.gradle.api.attributes.Bundling;
import org.gradle.api.attributes.Category;
import org.gradle.api.attributes.DocsType;
import org.gradle.api.attributes.LibraryElements;
import org.gradle.api.attributes.Usage;
import org.gradle.api.attributes.java.TargetJvmVersion;
import org.gradle.api.component.ConfigurationVariantDetails;
import org.gradle.api.component.SoftwareComponent;
import org.gradle.api.component.SoftwareComponentFactory;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.Provider;
import org.gradle.api.publish.PublishingExtension;
import org.gradle.api.publish.maven.MavenPublication;
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository;
import org.gradle.api.tasks.CompileClasspathNormalizer;
import org.gradle.api.tasks.Copy;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.Sync;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.bundling.Jar;
import org.gradle.api.tasks.javadoc.Javadoc;
import org.gradle.external.javadoc.MinimalJavadocOptions;
import org.gradle.nativeplatform.MachineArchitecture;
import org.gradle.nativeplatform.OperatingSystemFamily;

import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.renamer.gradle.RenameJar;
import net.minecraftforge.renamer.gradle.RenamerExtension;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

/**
 * Registers the Cleanroom release/distribution pipeline.
 * Only instantiated for {@code cleanroom { mode = 'loader' }}.
 */
public final class DistributionTasks {

    private static final String GROUP_NAME = "cleanroom distribution";
    private static final String ARTIFACT_ID = "cleanroom";
    private static final String PUBLICATION = "maven";
    private static final String OBFUSCATED_CLASSES = "*.class";
    private static final String USERDEV_DIFF = "userdev.diff";

    public final TaskProvider<WriteMappings> writeMcp2Srg;
    public final TaskProvider<WriteMappings> writeObf2SrgTsrg;
    public final TaskProvider<RenameJar> reobfJar;
    public final TaskProvider<RenameJar> reobfMinecraftJar;
    public final TaskProvider<Jar> universalJar;
    public final TaskProvider<Jar> userdevJar;
    public final TaskProvider<Jar> sourcesJar;
    public final TaskProvider<Jar> javadocJar;
    public final TaskProvider<StripSideOnlyJar> stripClientMinecraftJar;
    public final TaskProvider<StripSideOnlyJar> stripServerMinecraftJar;
    public final TaskProvider<GenerateBinPatches> genBinPatches;
    public final TaskProvider<WriteUserdevConfig> writeUserdevConfig;
    public final TaskProvider<Jar> userdevSourcesJar;
    public final TaskProvider<PublishMmcPackZip> publishMmcPackZip;
    public final TaskProvider<WriteInstallProfile> writeInstallProfile;
    public final TaskProvider<Jar> installerJar;

    private final Provider<List<String>> runtimeModules;
    private final SoftwareComponent userdevComponent;

    public DistributionTasks(Project project, ProjectCoordinates coordinates, CachesExtension caches,
            MinecraftExtension minecraft, LoaderExtension loader, PatchesExtension patches, VanillaTasks vanilla,
            McpMappings mappings, MCPTasks mcp, IntermediateProcessor intermediates,
            SoftwareComponentFactory components) {
        var layout = project.getLayout();
        var providers = project.getProviders();
        var group = coordinates.getGroup();
        var version = coordinates.getVersion();
        var minecraftVersion = vanilla.minecraftVersion;
        var universal = group.zip(version, (id, number) -> Coordinate.of(id, ARTIFACT_ID, number)
                        .withClassifier("universal"));
        var titleProperty = "Cleanroom";
        var vendorProperty = "CleanroomMC";
        var timestampProperty = providers.environmentVariable("SOURCE_DATE_EPOCH")
                .map(Long::parseLong)
                .map(epoch -> OffsetDateTime.ofInstant(Instant.ofEpochSecond(epoch), ZoneOffset.UTC)
                        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ")))
                .orElse("1970-01-01T00:00:00+0000");

        var javaExtension = project.getExtensions().getByType(JavaPluginExtension.class);
        var targetJavaMajor = Providers.targetJavaMajor(project);
        var targetJavaName = Providers.targetJavaName(project);
        var mainSourceSet = javaExtension.getSourceSets().named(SourceSet.MAIN_SOURCE_SET_NAME);
        var jarTask = project.getTasks().named("jar", Jar.class);

        var archives = Tasks.archives(project);
        var resolvedRepositoryUrls = coordinates.getRepositoryUrls();
        // Registered by CleanroomTasks: the source patch set a mod workspace rebuilds Minecraft's sources from
        var minecraftPatches = patches.getPatchDev().named("minecraft").flatMap(PatchDevEnvironment::getPatches);

        var installerBase = Configurations.resolvable(project, "installerBase",
                "The Cleanroom Installer runtime that installerJar re-packages.");
        installerBase.configure(config -> config.setTransitive(false));
        project.getDependencies()
                .addProvider(installerBase.getName(),
                        loader.getInstallerVersion()
                                .map(installerVersion -> "com.cleanroommc:installer:" + installerVersion));

        var runtimeClasspath = project.getConfigurations().named(JavaPlugin.RUNTIME_CLASSPATH_CONFIGURATION_NAME);
        var distributionLibraries = Configurations.resolvable(project, "distributionLibraries",
                "Resolved classpath and native libraries shared by all Cleanroom distributions.");
        distributionLibraries.configure(config -> {
            config.extendsFrom(runtimeClasspath.get(),
                    project.getConfigurations().getByName(Natives.ALL_CONFIGURATION_NAME));
            config.exclude(Map.of("group", VanillaTasks.LWJGL2_GROUP));
            config.withDependencies(dependencies -> VanillaTasks.addDistributionLibraries(
                    project.getDependencyFactory(), dependencies, minecraft.getVersionMeta().get()));
            config.attributes(attributes -> Configurations.javaRuntimeJar(project.getObjects(), attributes));
        });
        var nativeJars = Natives.jars(project);
        var distributionLibraryArtifacts = ResolvedLibraries.artifacts(project.getObjects(), distributionLibraries,
                resolvedRepositoryUrls);

        var selectedDistributionVersions = providers.provider(() -> VanillaTasks.selectedVersions(distributionLibraries.get()));
        var distributionNatives = Configurations.resolvable(project, "distributionNatives",
                "Vanilla libraries extracted as natives by Cleanroom distributions, for every platform.");
        distributionNatives.configure(config -> {
            config.setTransitive(false);
            config.withDependencies(dependencies -> VanillaTasks.addDistributionNatives(project.getDependencyFactory(),
                    dependencies, minecraft.getVersionMeta().get(), selectedDistributionVersions.get()));
        });
        var manifestUrls = minecraft.getVersionMeta().map(meta -> {
            var urls = new HashMap<String, String>();
            for (var library : meta.libraries()) {
                if (library.artifact() != null && library.artifact().url() != null) {
                    urls.put(library.name(), library.artifact().url());
                }
                library.classifiers().forEach((classifier, download) -> {
                    if (download.url() != null) {
                        urls.put(library.name() + ":" + classifier, download.url());
                    }
                });
            }
            return urls;
        });
        var distributionNativeArtifacts = ResolvedLibraries.artifacts(project.getObjects(), distributionNatives,
                resolvedRepositoryUrls);
        var universalUrl = universalRepositoryUrl(project).zip(universal, (url,
                        coordinate) -> Strings.trailingSlash(url) + coordinate.path());

        this.writeMcp2Srg = mappings.write(project, caches, "writeMcp2Srg", WriteMappings.Direction.MCP_TO_SRG,
                UserdevConfig.MCP2SRG);
        this.writeObf2SrgTsrg = mappings.write(project, caches, "writeObf2SrgTsrg", WriteMappings.Direction.OBF_TO_SRG,
                "obf2srg.tsrg");
        this.reobfJar = Tasks.register(project, "reobfJar", RenameJar.class,
                project.getExtensions().getByType(RenamerExtension.class));
        this.reobfMinecraftJar = Tasks.register(project, "reobfMinecraftJar", RenameJar.class,
                project.getExtensions().getByType(RenamerExtension.class));
        this.stripClientMinecraftJar = Tasks.register(project, "stripClientMinecraftJar", StripSideOnlyJar.class);
        this.stripServerMinecraftJar = Tasks.register(project, "stripServerMinecraftJar", StripSideOnlyJar.class);
        this.genBinPatches = Tasks.register(project, "genBinPatches", GenerateBinPatches.class);
        this.universalJar = Tasks.register(project, "universalJar", Jar.class);
        this.userdevJar = Tasks.register(project, "userdevJar", Jar.class);
        this.userdevSourcesJar = Tasks.register(project, "userdevSourcesJar", Jar.class);
        var stripHiddenSources = Tasks.register(project, "stripHiddenSources", Sync.class);
        javaExtension.withSourcesJar();
        javaExtension.withJavadocJar();
        this.sourcesJar = project.getTasks().named("sourcesJar", Jar.class);
        this.javadocJar = project.getTasks().named("javadocJar", Jar.class);
        this.writeUserdevConfig = Tasks.register(project, "writeUserdevConfig", WriteUserdevConfig.class);
        this.publishMmcPackZip = Tasks.register(project, "publishMmcPackZip", PublishMmcPackZip.class);
        this.writeInstallProfile = Tasks.register(project, "writeInstallProfile", WriteInstallProfile.class);
        this.installerJar = Tasks.register(project, "installerJar", Jar.class);
        var clientTweakClass = loader.getClientTweakClass();
        var serverTweakClass = loader.getServerTweakClass();
        var clientLaunchClass = loader.getClientLaunchClass();
        var serverLaunchClass = loader.getServerLaunchClass();
        var obfToSrg = this.writeObf2SrgTsrg.flatMap(WriteMappings::getOutput);
        var vanillaFiles = MinecraftPackages.files(obfToSrg);
        Tasks.group("build", this.reobfJar);
        Tasks.group(GROUP_NAME, this.universalJar, this.userdevJar, this.userdevSourcesJar, this.sourcesJar,
                this.javadocJar, this.publishMmcPackZip, this.installerJar);
        project.getTasks()
                .named("assemble")
                .configure(task -> task.dependsOn(this.universalJar, this.userdevJar, this.userdevSourcesJar,
                        this.sourcesJar, this.javadocJar, this.publishMmcPackZip, this.installerJar));

        this.reobfJar.configure(task -> {
            task.getInput().set(jarTask.flatMap(Jar::getArchiveFile));
            task.getMap().setFrom(this.writeMcp2Srg.flatMap(WriteMappings::getOutput));
            task.getLibraries().setFrom(vanilla.vanillaConfig, mainSourceSet.map(SourceSet::getCompileClasspath));
            task.getOutput().set(caches.getLocalDirectory().file("dist/reobf/" + ARTIFACT_ID + "-srg.jar"));
        });
        this.reobfMinecraftJar.configure(task -> {
            // The loader classes are renamed along with Minecraft and ship that way. Coremods match obfuscated
            // descriptors in them, and the runtime remapper only resolves an inherited name through obfuscated
            // parents.
            task.setDescription("Renames the SRG named jar back to obfuscated names, for the universal jar and "
                            + "binpatch generation.");
            task.getInput().set(this.reobfJar.flatMap(RenameJar::getOutput));
            task.getMap().setFrom(this.writeObf2SrgTsrg.flatMap(WriteMappings::getOutput));
            task.getReverse().set(true);
            task.getLibraries().setFrom(vanilla.vanillaConfig, mainSourceSet.map(SourceSet::getCompileClasspath));
            task.getOutput().set(caches.getLocalDirectory().file("dist/reobf/" + ARTIFACT_ID + "-notch.jar"));
        });
        var notchMinecraftJar = Tasks.register(project, "notchMinecraftJar", Jar.class);
        notchMinecraftJar.configure(task -> {
            task.setDescription("Assembles the Minecraft classes of the obfuscated jar, for binpatch generation.");
            task.from(archives.zipTree(this.reobfMinecraftJar.flatMap(RenameJar::getOutput)), spec -> spec.include(
                            OBFUSCATED_CLASSES, Meta.MINECRAFT_PACKAGE_PATH + "**"));
            task.getDestinationDirectory().set(caches.getLocalDirectory().dir("dist/reobf"));
            task.getArchiveFileName().set("minecraft-notch.jar");
        });
        this.stripClientMinecraftJar.configure(task -> {
            task.getInputJar().set(notchMinecraftJar.flatMap(Jar::getArchiveFile));
            task.getTargetSide().set(Side.CLIENT);
            task.getOutputJar().set(caches.getLocalDirectory().file("dist/reobf/minecraft-client.jar"));
        });
        this.stripServerMinecraftJar.configure(task -> {
            task.getInputJar().set(notchMinecraftJar.flatMap(Jar::getArchiveFile));
            task.getTargetSide().set(Side.SERVER);
            task.getOutputJar().set(caches.getLocalDirectory().file("dist/reobf/minecraft-server.jar"));
        });
        this.genBinPatches.configure(task -> {
            task.setDescription("Generates the client and server binpatches Cleanroom ships to rebuild Minecraft.");

            task.getClientOriginalJar().fileProvider(vanilla.downloadClientJar.map(Download::getDest));
            task.getClientModifiedJar().set(this.stripClientMinecraftJar.flatMap(StripSideOnlyJar::getOutputJar));
            task.getClientPrefix().set(UserdevConfig.CLIENT_BINPATCHES);
            task.getServerOriginalJar().fileProvider(vanilla.downloadServerJar.map(Download::getDest));
            task.getServerModifiedJar().set(this.stripServerMinecraftJar.flatMap(StripSideOnlyJar::getOutputJar));
            task.getServerPrefix().set(UserdevConfig.SERVER_BINPATCHES);
            task.getObfuscationMappings().set(this.writeObf2SrgTsrg.flatMap(WriteMappings::getOutput));
            task.getSourcePatches().set(minecraftPatches);
            task.getBinpatches().set(caches.getLocalDirectory().file("binpatches/" + UserdevConfig.BINPATCHES));
        });
        this.universalJar.configure(task -> {
            task.setDescription("Assembles the Cleanroom universal jar (reobfuscated classes, binpatches and deobf "
                            + "data).");

            task.getArchiveBaseName().set(ARTIFACT_ID);
            task.getArchiveVersion().set(version);
            task.getArchiveClassifier().set("universal");
            task.setIncludeEmptyDirs(false);
            task.getInputs().property("manifestTimestamp", timestampProperty);

            task.from(archives.zipTree(this.reobfMinecraftJar.flatMap(RenameJar::getOutput)),
                    spec -> spec.exclude(OBFUSCATED_CLASSES).exclude(vanillaFiles));
            task.from(layout.getProjectDirectory(), spec -> spec.include("CREDITS.txt", "LICENSE.txt", "LICENSE",
                            "CHANGELOG.md", "LICENSE-Paulscode IBXM Library.txt",
                            "LICENSE-Paulscode SoundSystem CodecIBXM.txt"));
            task.from(this.writeObf2SrgTsrg.flatMap(WriteMappings::getOutput),
                    spec -> spec.rename(name -> "deobf_data-" + minecraftVersion.get() + ".tsrg"));
            task.from(this.genBinPatches.flatMap(GenerateBinPatches::getBinpatches));

            var forgeVersion = loader.getForgeVersion();
            task.doFirst("configureManifest", t -> {
                var jar = (Jar) t;

                // TODO needed? or leave to buildscript
                Map<String, Object> main = new LinkedHashMap<>();
                main.put("Timestamp", timestampProperty.get());
                // TODO
                main.put("Main-Class", "net.minecraftforge.fml.relauncher.ServerLaunchWrapper");
                main.put("Tweak-Class", clientTweakClass.get());
                jar.getManifest().attributes(main);

                Map<String, Object> forgeSection = new LinkedHashMap<>();
                forgeSection.put("Specification-Title", titleProperty);
                forgeSection.put("Specification-Vendor", vendorProperty);
                forgeSection.put("Specification-Version", specVersion(version.get()));
                forgeSection.put("Implementation-Title", group.get());
                forgeSection.put("Implementation-Version", forgeVersion.get());
                forgeSection.put("Implementation-Vendor", vendorProperty);
                jar.getManifest().attributes(forgeSection, "net/minecraftforge/common/"); // Don't ask... FIXME
            });
        });

        var hiddenAnnotation = loader.getHiddenAnnotation();
        stripHiddenSources.configure(task -> {
            task.setDescription("Copies the sources without what they hide from mods, for the sources and Javadoc "
                            + "jars.");
            task.from(mainSourceSet.map(SourceSet::getAllJava));
            task.into(caches.getLocalDirectory().dir("dist/stripped-sources"));
            task.getInputs().property("hiddenAnnotation", hiddenAnnotation);
            var libraries = project.files(mainSourceSet.map(SourceSet::getCompileClasspath));
            task.getInputs().files(libraries).withNormalizer(CompileClasspathNormalizer.class);
            task.doLast("stripHidden", t -> {
                var destination = ((Sync) t).getDestinationDir();
                try {
                    StripHiddenFromUserdev.stripSources(destination.toPath(), hiddenAnnotation.get(), libraries);
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to strip hidden sources in " + destination, e);
                }
            });
        });
        var committedDiff = loader.getUserdevDiff().map(List::of).orElse(List.of());
        Action<WriteUserdevDiff> compare = task -> {
            task.getLoaderJar().set(jarTask.flatMap(Jar::getArchiveFile));
            task.getLibraries().from(mainSourceSet.map(SourceSet::getCompileClasspath));
            task.getAnnotation().set(hiddenAnnotation);
        };
        Tasks.register(project, "writeUserdevDiff", WriteUserdevDiff.class).configure(task -> {
            task.setGroup(GROUP_NAME);
            task.setDescription("Updates the committed file that says what mods can't compile against.");
            compare.execute(task);
            task.getOutput().set(loader.getUserdevDiff());
        });
        var checkUserdevDiff = Tasks.register(project, "checkUserdevDiff", WriteUserdevDiff.class);
        checkUserdevDiff.configure(task -> {
            task.setGroup("verification");
            task.setDescription("Checks that mods can use what they compile against, and that the committed file "
                            + "is up to date.");
            compare.execute(task);
            task.getCommitted().from(committedDiff);
            task.getOutput().set(caches.getLocalDirectory().file("dist/" + USERDEV_DIFF));
        });
        project.getTasks()
                .named("check")
                .configure(task -> task.dependsOn(committedDiff.map(files -> files.isEmpty()
                        ? List.of()
                        : List.of(checkUserdevDiff))));
        var strippedSources = stripHiddenSources.map(Sync::getDestinationDir);

        var javadocTask = project.getTasks().named("javadoc", Javadoc.class);
        javadocTask.configure(task -> {
            task.setFailOnError(false);
            task.options(MinimalJavadocOptions::quiet);
            task.setSource(stripHiddenSources);
            // Visible sources can still name hidden types, which then resolve from the compiled classes
            task.setClasspath(task.getClasspath().plus(project.files(mainSourceSet.map(SourceSet::getOutput))));
        });

        this.writeUserdevConfig.configure(task -> {
            task.setDescription("Writes the metadata a mod developer's environment rebuilds itself from.");

            task.getCleanroomVersion().set(version);
            task.getForgeVersion().set(loader.getForgeVersion());
            task.getMcpConfig().set(mappings.mcpConfig.map(Configurations::notation));
            task.getMcpMappings().set(mappings.mcpMappings.map(Configurations::fullNotation));
            task.getInitialPatches().set(mcp.initialPatches.map(Configurations::fullNotation));
            task.getTools().set(ToolConfigs.sourceToolNotations(project));
            // Read out of the universal jar, which is the only artifact that ships them
            task.getBinpatches().set(UserdevConfig.BINPATCHES);
            task.getClientBinpatches().set(UserdevConfig.CLIENT_BINPATCHES);
            task.getServerBinpatches().set(UserdevConfig.SERVER_BINPATCHES);
            task.getSrg2Mcp().set(UserdevConfig.meta(UserdevConfig.SRG2MCP));
            task.getMcp2Srg().set(UserdevConfig.meta(UserdevConfig.MCP2SRG));
            task.getAccessTransformers()
                    .set(loader.getAccessTransformers()
                                    .getElements()
                                    .map(files -> files.stream()
                                            .map(file -> UserdevConfig.meta(UserdevConfig.ATS) + "/"
                                                    + file.getAsFile().getName())
                                            .toList()));
            task.getSideAnnotationStrippers().set(UserdevConfig.meta(UserdevConfig.SAS));
            task.getPatches().set(UserdevConfig.meta(UserdevConfig.PATCHES));
            task.getClientUrl().set(minecraft.getVersionMeta().map(meta -> meta.download(VersionJson.CLIENT).url()));
            task.getClientSha1().set(minecraft.getVersionMeta().map(meta -> meta.download(VersionJson.CLIENT).sha1()));
            task.getServerUrl().set(minecraft.getVersionMeta().map(meta -> meta.download(VersionJson.SERVER).url()));
            task.getServerSha1().set(minecraft.getVersionMeta().map(meta -> meta.download(VersionJson.SERVER).sha1()));
            task.getLoaderGroup().set(group);
            task.getHiddenAnnotation().set(loader.getHiddenAnnotation());
            task.getPrimerClass().set(loader.getPrimerClass());
            task.getClientLaunchClass().set(clientLaunchClass);
            task.getServerLaunchClass().set(serverLaunchClass);
            task.getClientTweakClass().set(clientTweakClass);
            task.getServerTweakClass().set(serverTweakClass);
            task.getJvmArgs().set(loader.getInstallerJvmArgs());
            task.getOutput().set(caches.getLocalDirectory().file("dist/" + UserdevConfig.FILE_NAME));
        });
        this.userdevJar.configure(task -> {
            task.setDescription("Assembles the userdev jar for mod developers.");

            task.getArchiveBaseName().set("cleanroom-userdev");
            task.getArchiveVersion().set(version);
            task.setIncludeEmptyDirs(false);

            // SRG-named
            task.from(archives.zipTree(this.reobfJar.flatMap(RenameJar::getOutput)),
                    spec -> spec.exclude(vanillaFiles));

            task.from(loader.getAccessTransformers(), spec -> spec.into(UserdevConfig.meta(UserdevConfig.ATS)));
            task.from(committedDiff, spec -> spec.into("META-INF/cleanroom").rename(_ -> USERDEV_DIFF));
            BiConsumer<Object, String> meta = (source, name) -> task.from(source,
                    spec -> spec.into(UserdevConfig.META).rename(_ -> name));
            meta.accept(mcp.checkSAS.flatMap(CheckSAS::getOutput), UserdevConfig.SAS);
            task.from(minecraftPatches, spec -> spec.into(UserdevConfig.meta(UserdevConfig.PATCHES)));
            meta.accept(mappings.writeSrg2Mcp.flatMap(WriteMappings::getOutput), UserdevConfig.SRG2MCP);
            meta.accept(this.writeObf2SrgTsrg.flatMap(WriteMappings::getOutput), UserdevConfig.OBF2SRG);
            meta.accept(mappings.access, UserdevConfig.ACCESS);
            meta.accept(mappings.constructors, UserdevConfig.CONSTRUCTORS);
            meta.accept(mappings.exceptions, UserdevConfig.EXCEPTIONS);
            meta.accept(mappings.methodMappings, UserdevConfig.METHODS);
            meta.accept(mappings.fieldMappings, UserdevConfig.FIELDS);
            meta.accept(mappings.parameterMappings, UserdevConfig.PARAMS);
            task.from(mcp.extractInitialPatches.map(Copy::getDestinationDir),
                    spec -> spec.into(UserdevConfig.meta(UserdevConfig.INITIAL_PATCHES)));
            task.from(mainSourceSet.map(SourceSet::getAllJava), spec -> {
                spec.exclude(vanillaFiles);
                spec.into(UserdevConfig.meta(UserdevConfig.LOADER_SOURCES));
            });
            meta.accept(this.writeMcp2Srg.flatMap(WriteMappings::getOutput), UserdevConfig.MCP2SRG);
            meta.accept(this.writeUserdevConfig.flatMap(WriteUserdevConfig::getOutput), UserdevConfig.FILE_NAME);
        });
        this.userdevSourcesJar.configure(task -> {
            task.setDescription("Packages the loader sources. Minecraft sources are built by each workspace.");
            task.from(stripHiddenSources, spec -> spec.exclude(vanillaFiles));
            task.getInputs().file(obfToSrg).withPathSensitivity(PathSensitivity.NONE);
            task.setIncludeEmptyDirs(false);
            task.getArchiveBaseName().set("cleanroom-userdev");
            task.getArchiveVersion().set(version);
            task.getArchiveClassifier().set("sources");
        });
        this.publishMmcPackZip.configure(task -> {
            task.setDescription("Publishes a minimal MultiMC/PrismLauncher import ZIP.");

            task.getInstanceName().set(titleProperty);
            task.getCleanroomVersion().set(version);
            task.getMainClass().set(clientLaunchClass);
            task.getTweakers().set(clientTweakClass.map(List::of));
            task.getJvmArgs().set(loader.getInstallerJvmArgs());
            task.getCompatibleJavaMajors().set(targetJavaMajor.map(List::of));
            task.getCompatibleJavaName().set(targetJavaName);
            task.getUniversalCoordinate().set(universal.map(Coordinate::toString));
            task.getUniversalUrl().set(universalUrl);
            task.getUniversalJar().set(this.universalJar.flatMap(Jar::getArchiveFile));
            task.getNativePlatforms().set(nativeJars.map(NativeJars::platforms));
            task.getLibraries().set(distributionLibraryArtifacts);
            // Library files arrive as plain values, so the jars of project and included build dependencies need this edge to get built
            task.dependsOn(distributionLibraries);
            task.getInheritedLibraries()
                    .set(minecraft.getVersionMeta()
                                    .map(meta -> meta.libraries()
                                            .stream()
                                            .map(Library::name)
                                            .collect(Collectors.toSet())));
            task.getMinecraftExcludeRules().set(distributionLibraries.map(ResolvedLibraries::excludeRules));
            task.getArchiveFile()
                    .set(layout.getBuildDirectory()
                                    .file(version.map(number -> "libs/" + ARTIFACT_ID + "-" + number + ".zip")));
            task.getInstallerArchiveFile().set(caches.getLocalDirectory().file("dist/mmc-installer.zip"));
        });
        this.writeInstallProfile.configure(task -> {
            task.setDescription("Writes install_profile.json and version.json for the Cleanroom installer.");

            task.getProfileName().set(titleProperty);
            task.getCleanroomVersion().set(version);
            task.getVersionId().set(version.map(number -> titleProperty + "-" + number));
            task.getMainClass().set(clientLaunchClass);
            task.getServerMainClass().set(serverLaunchClass);
            task.getTweakers().set(clientTweakClass.map(List::of));
            task.getServerTweakers().set(serverTweakClass.map(List::of));
            task.getJvmArgs().set(loader.getInstallerJvmArgs());
            task.getMinimumJava().set(targetJavaMajor);
            task.getRecommendedJava().set(targetJavaMajor);
            task.getUniversalCoordinate().set(universal.map(Coordinate::toString));
            task.getUniversalUrl().set(universalUrl);
            task.getUniversalJar().set(this.universalJar.flatMap(Jar::getArchiveFile));
            task.getNativePlatforms().set(nativeJars.map(NativeJars::platforms));
            task.getLibraries().set(distributionLibraryArtifacts);
            task.getNativeLibraries().set(distributionNativeArtifacts);
            task.dependsOn(distributionLibraries, distributionNatives);
            task.getLibraryExcludeRules().set(distributionLibraries.map(ResolvedLibraries::excludeRules));
            task.getManifestUrls().set(manifestUrls);
            task.getVersionMeta().set(minecraft.getVersionMeta());
            task.getReleaseTime().set(timestampProperty);
            task.getInstallProfile().set(caches.getLocalDirectory().map(dir -> dir.file("dist/install_profile.json")));
            task.getVersionJson().set(caches.getLocalDirectory().map(dir -> dir.file("dist/version.json")));
            task.getEmbeddedLibraries().set(caches.getLocalDirectory().dir("dist/maven-local"));
        });

        this.installerJar.configure(task -> {
            task.setDescription("Assembles the version-pinned Cleanroom installer jar.");

            task.getArchiveBaseName().set(ARTIFACT_ID);
            task.getArchiveVersion().set(version);
            task.getArchiveClassifier().set("installer");

            var installerRuntime = installerBase.flatMap(config -> config.getIncoming()
                    .getArtifacts()
                    .getResolvedArtifacts()
                    .map(artifacts -> {
                        if (artifacts.size() != 1) {
                            throw new IllegalStateException("Expected exactly one installer runtime jar on the "
                                            + "installerBase configuration, resolved " + artifacts.size()
                                            + ". Set cleanroom.loader.installerVersion to a published "
                                            + "com.cleanroommc:installer release.");
                        }
                        return artifacts.iterator().next().getFile();
                    }));
            task.from(archives.zipTree(installerRuntime), spec -> spec.exclude("META-INF/MANIFEST.MF", "META-INF/*.SF",
                            "META-INF/*.DSA", "META-INF/*.RSA"));
            task.from(this.writeInstallProfile.flatMap(WriteInstallProfile::getInstallProfile));
            task.from(this.writeInstallProfile.flatMap(WriteInstallProfile::getVersionJson));
            task.from(this.writeInstallProfile.flatMap(WriteInstallProfile::getEmbeddedLibraries),
                    spec -> spec.into("maven"));
            task.from(this.universalJar.flatMap(Jar::getArchiveFile), spec -> {
                spec.into(group.zip(version, (groupId, number) -> "maven/" + groupId.replace('.', '/') + "/"
                                + ARTIFACT_ID + "/" + number));
                spec.rename(_ -> universal.get().fileName());
            });
            task.from(this.publishMmcPackZip.flatMap(PublishMmcPackZip::getInstallerArchiveFile), spec -> {
                spec.into("mmc");
                spec.rename(_ -> "pack.zip");
            });
            task.doFirst("configureManifest", _ -> task.getManifest()
                            .attributes(Map.of("Main-Class", "com.cleanroommc.installer.Main", "Implementation-Version",
                                    version.get(), "Cleanroom-Version", version.get())));
        });

        this.sourcesJar.configure(task -> {
            task.setDescription("Packages the loader's own sources. Minecraft is left out, since a userdev "
                            + "workspace decompiles it under its own MCP names.");

            task.getArchiveBaseName().set(ARTIFACT_ID);
            task.getArchiveVersion().set(version);
            task.getArchiveClassifier().set("sources");

            task.include("**/*.java");
            task.exclude(vanillaFiles);
            task.getInputs().file(obfToSrg).withPathSensitivity(PathSensitivity.NONE);
            task.setIncludeEmptyDirs(false);
            // The java plugin's own spec copies the unstripped sources and cannot be taken out of the task
            task.from(stripHiddenSources);
            task.exclude(element -> !element.getFile().toPath().startsWith(strippedSources.get().toPath()));
        });

        this.javadocJar.configure(task -> {
            task.setDescription("Packages Javadoc into a jar.");

            task.getArchiveBaseName().set(ARTIFACT_ID);
            task.getArchiveVersion().set(version);
            task.getArchiveClassifier().set("javadoc");
        });

        var runtimeRoot = runtimeClasspath.flatMap(config -> config.getIncoming()
                .getResolutionResult()
                .getRootComponent());
        this.runtimeModules = ResolvedLibraries.modules(runtimeRoot)
                .zip(Natives.perPlatformOnly(project, runtimeRoot), (modules, perPlatform) -> modules.stream()
                                .filter(module -> !perPlatform.contains(module.substring(0, module.lastIndexOf(':'))))
                                .toList());
        this.userdevComponent = registerVariants(project, minecraft, components, targetJavaMajor);

        intermediates.discardAfterAll(List.of(this.reobfMinecraftJar, this.userdevJar),
                this.reobfJar.flatMap(RenameJar::getOutput));
        intermediates.after(mcp.discardCheckSAS, this.userdevJar);
        intermediates.discardAfterAll(List.of(notchMinecraftJar, this.universalJar),
                this.reobfMinecraftJar.flatMap(RenameJar::getOutput));
        intermediates.discardAfterAll(List.of(this.stripClientMinecraftJar, this.stripServerMinecraftJar),
                notchMinecraftJar.flatMap(Jar::getArchiveFile));
        intermediates.discardAfter(this.genBinPatches,
                this.stripClientMinecraftJar.flatMap(StripSideOnlyJar::getOutputJar),
                this.stripServerMinecraftJar.flatMap(StripSideOnlyJar::getOutputJar));
    }

    private static NamedDomainObjectProvider<Configuration> nativesVariant(Project project,
            MinecraftExtension minecraft, Provider<Integer> targetJavaMajor, Platform platform) {
        var id = platform.id();
        var suffix = Strings.camelCase(id);
        var natives = project.getConfigurations().register("cleanroomUserdev" + suffix, configuration -> {
            configuration.setCanBeConsumed(false);
            configuration.setCanBeResolved(false);
            configuration.setDescription("Native libraries a userdev workspace on " + id + " resolves.");
            configuration.getDependencies().addAllLater(minecraft.getVersionMeta().map(meta -> {
                        var dependencies = new ArrayList<Dependency>();
                        Natives.addFor(project, dependencies, platform);
                        VanillaTasks.addNativesFor(project.getDependencyFactory(), dependencies, meta, Map.of(),
                                platform);
                        ResolvedLibraries.removeExcluded(dependencies,
                                project.getConfigurations().getByName(JavaPlugin.RUNTIME_CLASSPATH_CONFIGURATION_NAME));
                        return dependencies;
                    }));
        });
        return project.getConfigurations().register("cleanroomUserdev" + suffix + "Elements", configuration -> {
            userdevVariant(project, configuration, Usage.JAVA_RUNTIME, Category.LIBRARY, UserdevAttributes.NATIVES,
                    targetJavaMajor);
            configuration.getAttributes()
                    .attribute(OperatingSystemFamily.OPERATING_SYSTEM_ATTRIBUTE, project.getObjects()
                                    .named(OperatingSystemFamily.class, platform.operatingSystem().id()));
            configuration.getAttributes()
                    .attribute(MachineArchitecture.ARCHITECTURE_ATTRIBUTE, project.getObjects()
                                    .named(MachineArchitecture.class, Natives.machineArchitecture(platform)));
            configuration.extendsFrom(natives.get());
        });
    }

    private static void userdevVariant(Project project, org.gradle.api.artifacts.Configuration configuration,
            String usage, String category, String role, Provider<Integer> targetJavaMajor) {
        configuration.setCanBeConsumed(true);
        configuration.setCanBeResolved(false);
        // LWJGL 2 only belongs to a production runtime. Published under every dependency, the exclude keeps
        // other libraries from bringing it into a workspace transitively.
        configuration.exclude(Map.of("group", VanillaTasks.LWJGL2_GROUP));
        configuration.getAttributes().attribute(Usage.USAGE_ATTRIBUTE, project.getObjects().named(Usage.class, usage));
        configuration.getAttributes()
                .attribute(Category.CATEGORY_ATTRIBUTE, project.getObjects().named(Category.class, category));
        configuration.getAttributes()
                .attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, project.getObjects()
                                .named(LibraryElements.class, LibraryElements.JAR));
        configuration.getAttributes()
                .attribute(Bundling.BUNDLING_ATTRIBUTE, project.getObjects().named(Bundling.class, Bundling.EXTERNAL));
        configuration.getAttributes().attributeProvider(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, targetJavaMajor);
        configuration.getAttributes().attribute(UserdevAttributes.ROLE, role);
    }

    /**
     * The specification version: the last release tag, i.e. the project version with any {@code +build...} suffix removed.
     */
    private static String specVersion(String version) {
        var idx = version.indexOf('+');
        return idx == -1 ? version : version.substring(0, idx);
    }

    private static Provider<String> universalRepositoryUrl(Project project) {
        return project.getProviders().provider(() -> {
            var publishing = project.getExtensions().getByType(PublishingExtension.class);
            var urls = publishing.getRepositories()
                    .withType(MavenArtifactRepository.class)
                    .stream()
                    .map(repository -> Strings.trailingSlash(repository.getUrl().toString()))
                    .collect(Collectors.toSet());
            if (urls.size() != 1) {
                throw new GradleException("Cleanroom distribution requires exactly one Maven publication repository; "
                                + "found " + urls);
            }
            return urls.iterator().next();
        });
    }

    public void registerPublications(Project project, ProjectCoordinates coordinates) {
        var version = coordinates.getVersion();
        var runtimeModules = this.runtimeModules;
        var publishing = project.getExtensions().getByType(PublishingExtension.class);
        publishing.getPublications().register(PUBLICATION, MavenPublication.class, publication -> {
            publication.setArtifactId(ARTIFACT_ID);
            publication.setVersion(version.get());
            publication.artifact(this.publishMmcPackZip.flatMap(PublishMmcPackZip::getArchiveFile),
                    artifact -> artifact.setExtension("zip"));
            publication.artifact(this.universalJar);
            publication.artifact(this.sourcesJar);
            publication.artifact(this.javadocJar);
            publication.artifact(this.installerJar);
            // The published jars are reobfuscated, so there is no java component whose dependencies match them
            publication.getPom().withXml(xml -> {
                var dependencies = xml.asNode().appendNode("dependencies");
                for (var module : runtimeModules.get()) {
                    var parts = module.split(":");
                    var dependency = dependencies.appendNode("dependency");
                    dependency.appendNode("groupId", parts[0]);
                    dependency.appendNode("artifactId", parts[1]);
                    dependency.appendNode("version", parts[2]);
                    dependency.appendNode("scope", "runtime");
                }
            });
        });

        // The pack only links the universal jar's Maven url when this same build uploads the jar there
        var mmcPackZip = this.publishMmcPackZip;
        project.getGradle().getTaskGraph().whenReady(graph -> {
            for (var task : graph.getAllTasks()) {
                if (!(task instanceof PublishToMavenRepository publish) || task.getProject() != project) {
                    continue;
                }
                if (PUBLICATION.equals(publish.getPublication().getName())
                        && !LibraryJson.isLocalRepository(publish.getRepository().getUrl().toString())) {
                    mmcPackZip.configure(pack -> pack.getEmbedUniversalJar().set(false));
                }
            }
        });

        publishing.getPublications().register("cleanroomUserdev", MavenPublication.class, publication -> {
            publication.setArtifactId("cleanroom-userdev");
            publication.setVersion(version.get());
            publication.from(this.userdevComponent);
            publication.artifact(this.userdevSourcesJar.flatMap(Jar::getArchiveFile), artifact -> {
                artifact.setClassifier("sources");
                artifact.setExtension("jar");
            });
        });
    }

    private SoftwareComponent registerVariants(Project project, MinecraftExtension minecraft,
            SoftwareComponentFactory components, Provider<Integer> targetJavaMajor) {
        var configurations = project.getConfigurations();
        var javaApiElements = configurations.named(JavaPlugin.API_ELEMENTS_CONFIGURATION_NAME);
        var javaRuntimeElements = configurations.named(JavaPlugin.RUNTIME_ELEMENTS_CONFIGURATION_NAME);

        var minecraftLibraries = configurations.register("cleanroomUserdevMinecraftLibraries", configuration -> {
            configuration.setCanBeConsumed(false);
            configuration.setCanBeResolved(false);
            configuration.setDescription("Vanilla libraries the published userdev module depends on.");
            configuration.getDependencies().addAllLater(minecraft.getVersionMeta().map(meta -> {
                        var dependencies = new ArrayList<Dependency>();
                        VanillaTasks.addDistributionLibraries(project.getDependencyFactory(), dependencies, meta);
                        ResolvedLibraries.removeExcluded(dependencies,
                                configurations.getByName(JavaPlugin.RUNTIME_CLASSPATH_CONFIGURATION_NAME));
                        return dependencies;
                    }));
        });

        var apiElements = configurations.register("cleanroomUserdevApiElements", configuration -> {
            userdevVariant(project, configuration, Usage.JAVA_API, Category.LIBRARY, UserdevAttributes.CLASSES,
                    targetJavaMajor);
            configuration.extendsFrom(javaApiElements.get(), minecraftLibraries.get());
        });
        var runtimeElements = configurations.register("cleanroomUserdevRuntimeElements", configuration -> {
            userdevVariant(project, configuration, Usage.JAVA_RUNTIME, Category.LIBRARY, UserdevAttributes.CLASSES,
                    targetJavaMajor);
            configuration.extendsFrom(minecraftLibraries.get());
            // The project's runtime is copied rather than extended. It carries LWJGL 2 through the vanilla
            // libraries, and an inherited dependency cannot be dropped.
            configuration.getDependencies()
                    .addAllLater(project.provider(() -> javaRuntimeElements.get()
                            .getAllDependencies()
                            .stream()
                            .filter(dependency -> !VanillaTasks.LWJGL2_GROUP.equals(dependency.getGroup()))
                            .toList()));
            configuration.getDependencyConstraints()
                    .addAllLater(project.provider(() -> List.copyOf(javaRuntimeElements.get()
                                    .getAllDependencyConstraints())));
            project.afterEvaluate(evaluated -> {
                for (var parent : javaRuntimeElements.get().getHierarchy()) {
                    for (var rule : parent.getExcludeRules()) {
                        var exclude = new HashMap<String, String>();
                        if (rule.getGroup() != null) {
                            exclude.put("group", rule.getGroup());
                        }
                        if (rule.getModule() != null) {
                            exclude.put("module", rule.getModule());
                        }
                        configuration.exclude(exclude);
                    }
                }
            });
        });
        var sourcesElements = configurations.register("cleanroomUserdevSourcesElements", configuration -> {
            userdevVariant(project, configuration, Usage.JAVA_RUNTIME, Category.DOCUMENTATION,
                    UserdevAttributes.SOURCES, targetJavaMajor);
            configuration.getAttributes()
                    .attribute(DocsType.DOCS_TYPE_ATTRIBUTE, project.getObjects()
                                    .named(DocsType.class, DocsType.SOURCES));
            configuration.extendsFrom(minecraftLibraries.get());
        });
        var clientExtraElements = configurations.register("cleanroomUserdevClientExtraElements",
                configuration -> userdevVariant(project, configuration, Usage.JAVA_RUNTIME, Category.LIBRARY,
                        UserdevAttributes.CLIENT_EXTRA, targetJavaMajor));
        var serverExtraElements = configurations.register("cleanroomUserdevServerExtraElements",
                configuration -> userdevVariant(project, configuration, Usage.JAVA_RUNTIME, Category.LIBRARY,
                        UserdevAttributes.SERVER_EXTRA, targetJavaMajor));

        var rawArtifact = project.getArtifacts().add(apiElements.getName(), this.userdevJar);
        for (var elements : List.of(runtimeElements, sourcesElements, clientExtraElements, serverExtraElements)) {
            elements.configure(configuration -> configuration.getOutgoing().getArtifacts().add(rawArtifact));
        }

        var userdev = components.adhoc("cleanroomUserdev");
        project.getComponents().add(userdev);
        userdev.addVariantsFromConfiguration(apiElements.get(), details -> details.mapToMavenScope("compile"));
        userdev.addVariantsFromConfiguration(runtimeElements.get(), details -> details.mapToMavenScope("runtime"));
        userdev.addVariantsFromConfiguration(sourcesElements.get(), ConfigurationVariantDetails::mapToOptional);
        userdev.addVariantsFromConfiguration(clientExtraElements.get(), ConfigurationVariantDetails::mapToOptional);
        userdev.addVariantsFromConfiguration(serverExtraElements.get(), ConfigurationVariantDetails::mapToOptional);
        for (var platform : Natives.NATIVE_PLATFORMS) {
            userdev.addVariantsFromConfiguration(nativesVariant(project, minecraft, targetJavaMajor, platform).get(),
                    ConfigurationVariantDetails::mapToOptional);
        }
        return userdev;
    }

}
