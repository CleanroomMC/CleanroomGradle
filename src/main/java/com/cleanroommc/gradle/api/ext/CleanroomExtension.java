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

import com.cleanroommc.gradle.api.Meta;
import com.cleanroommc.gradle.api.deobf.DeobfHandler;
import com.cleanroommc.gradle.api.source.BundledVersionMetaValueSource;
import com.cleanroommc.gradle.api.source.VersionMetaValueSource;
import com.cleanroommc.gradle.api.userdev.UserdevDependency;
import com.cleanroommc.gradle.api.util.EnumValues;
import com.cleanroommc.gradle.env.UserDevTasks;

import org.gradle.api.Action;
import org.gradle.api.InvalidUserDataException;
import org.gradle.api.NamedDomainObjectContainer;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.inject.Inject;

public abstract class CleanroomExtension {

    private final Project project;
    private final CachesExtension caches;
    private final MinecraftExtension minecraft;
    private final MappingsExtension mappings;
    private final PatchesExtension patches;
    private final LoaderExtension loader;
    private final JijExtension jij;
    private final Property<ProjectMode> mode;
    private final List<Action<? super ProjectMode>> modeActions = new ArrayList<>();
    private final List<Action<? super StratumSpec>> descriptorActions = new ArrayList<>();

    private StratumSpec descriptor;

    @Inject
    public CleanroomExtension(Project project, ObjectFactory objects) {
        this.project = project;
        this.caches = objects.newInstance(CachesExtension.class);
        this.minecraft = objects.newInstance(MinecraftExtension.class);
        this.mappings = objects.newInstance(MappingsExtension.class);
        this.patches = objects.newInstance(PatchesExtension.class);
        this.loader = objects.newInstance(LoaderExtension.class);
        this.jij = objects.newInstance(JijExtension.class, project);
        this.mode = objects.property(ProjectMode.class);

        final var providers = project.getProviders();

        this.caches
                .getDirectory()
                .fileValue(new File(project.getGradle().getGradleUserHomeDir(), "caches/" + Meta.CG_FOLDER));
        this.caches
                .getVersionDirectory()
                .convention(this.caches.getDirectory().dir("versions/" + Meta.ONE_TRUE_MINECRAFT_VERSION));
        this.caches.getLocalDirectory().convention(project.getLayout().getBuildDirectory().dir(Meta.CG_FOLDER));

        this.caches
                .getDiscardIntermediates()
                .convention(this.getMode().map(mode -> mode != ProjectMode.LOADER).orElse(true));

        var versionMetaCacheFile = this.caches.getVersionDirectory().file("meta.json");
        var offline = project.getGradle().getStartParameter().isOffline();
        this.minecraft.getVersionMeta().convention(this.minecraft
                        .getVersionMetaUrl()
                        .flatMap(url -> providers.of(VersionMetaValueSource.class, spec -> {
                            spec.getParameters().getCacheFile().set(versionMetaCacheFile);
                            spec.getParameters().getVersionMetaUrl().set(url);
                            spec.getParameters().getOffline().set(offline);
                        }))
                        .orElse(providers.of(BundledVersionMetaValueSource.class, _ -> { })));

        this.patches.getDevelopInitial().convention(false);
        this.patches.getPatchDev().all(env -> env.registerTasks(project, this.caches.getLocalDirectory()));

        this.getVanilla().all(env -> env.register(project, this.caches, this.minecraft));
    }

    public static CleanroomExtension get(Project project) {
        return project.getExtensions().getByType(CleanroomExtension.class);
    }

    private static InvalidUserDataException removedUserdevContract() {
        return new InvalidUserDataException("The old cleanroom.userdev block was removed. Declare "
                        + "dependencies { implementation cleanroom.userdev('version') { accessTransformers.from(...) "
                        + "} } instead.");
    }

    private static InvalidUserDataException strataAreProjects() {
        return new InvalidUserDataException("A userdev project is a mod, which declares its mod.json with "
                        + "cleanroom.mod { }. A stratum holds no code, "
                        + "so it is a project of its own that uses cleanroom.stratum { } and no java plugin.");
    }

    public Provider<ProjectMode> getMode() {
        return mode;
    }

    public void setMode(String mode) {
        select(EnumValues.parse(ProjectMode.class, mode));
    }

    public void onModeSelected(Action<? super ProjectMode> action) {
        if (this.mode.isPresent()) {
            action.execute(this.mode.get());
            return;
        }
        this.modeActions.add(action);
    }

    public abstract NamedDomainObjectContainer<VanillaEnvironment> getVanilla();

    public abstract NamedDomainObjectContainer<RunConfiguration> getRuns();

    public abstract NamedDomainObjectContainer<NativeFamily> getNatives();

    public void runs(Action<? super NamedDomainObjectContainer<RunConfiguration>> action) {
        action.execute(getRuns());
    }

    public void natives(Action<? super NamedDomainObjectContainer<NativeFamily>> action) {
        action.execute(getNatives());
    }

    /**
     * Reaches the same handler as the bare {@code deobf(...)} notation, for scripts outside a dependencies block.
     *
     * @param notation the dependency notation to deobfuscate
     */
    public Dependency deobf(Object notation) {
        return deobfHandler().call(notation);
    }

    public CachesExtension getCaches() {
        return caches;
    }

    public MinecraftExtension getMinecraft() {
        return minecraft;
    }

    public MappingsExtension getMappings() {
        return mappings;
    }

    public PatchesExtension getPatches() {
        return patches;
    }

    public LoaderExtension getLoader() {
        return loader;
    }

    public JijExtension getJij() {
        return jij;
    }

    public void caches(Action<CachesExtension> action) {
        action.execute(caches);
    }

    public void minecraft(Action<MinecraftExtension> action) {
        action.execute(minecraft);
    }

    public void mappings(Action<MappingsExtension> action) {
        action.execute(mappings);
    }

    public void patches(Action<PatchesExtension> action) {
        action.execute(patches);
    }

    public void loader(Action<LoaderExtension> action) {
        action.execute(loader);
    }

    public void jij(Action<JijExtension> action) {
        action.execute(jij);
    }

    public UserdevDependency userdev(String version) {
        return userdev(version, _ -> { });
    }

    public UserdevDependency userdev(String version, Action<? super UserdevDependency> action) {
        if (getRegisteredUserdev().isPresent()) {
            throw new IllegalStateException("A Cleanroom userdev dependency is already registered for this project.");
        }
        var dependency = new UserdevDependency(this.project, version);
        action.execute(dependency);
        getRegisteredUserdev().set(dependency);
        select(ProjectMode.USERDEV);
        return dependency;
    }

    @Deprecated
    public void userdev(Action<?> ignored) {
        throw removedUserdevContract();
    }

    public abstract Property<UserdevDependency> getRegisteredUserdev();

    /**
     * Declares this userdev project's {@code mod.json}.
     *
     * @param action configures the members of {@code mod.json}
     */
    public void mod(Action<? super ModSpec> action) {
        onModeSelected(selected -> {
            if (selected != ProjectMode.USERDEV) {
                throw new InvalidUserDataException("cleanroom.mod { } declares a mod, which needs a userdev project. "
                                + "Declare " + "dependencies { implementation cleanroom.userdev('version') }.");
            }
        });
        if (this.descriptor == null) {
            declare(this.project.getObjects().newInstance(ModSpec.class), action);
        } else {
            action.execute((ModSpec) this.descriptor);
        }
    }

    /**
     * Makes this project a stratum. With {@code id} set, the block also declares its {@code stratum.json}.
     *
     * @param action configures the members of {@code stratum.json}
     */
    public void stratum(Action<? super StratumSpec> action) {
        if (this.mode.isPresent() && this.mode.get() == ProjectMode.USERDEV) {
            throw strataAreProjects();
        }
        select(ProjectMode.STRATUM);
        if (this.descriptor == null) {
            declare(this.project.getObjects().newInstance(StratumSpec.class), action);
        } else {
            action.execute(this.descriptor);
        }
    }

    public void stratum(String cleanroomVersion, Action<? super StratumSpec> action) {
        stratum(action);
        UserDevTasks.registerStratumRuns(this.project, this, cleanroomVersion);
    }

    /**
     * Runs {@code action} once a {@code mod { }} or {@code stratum { }} block is used.
     *
     * @param action receives the block's spec, a {@link ModSpec} in a userdev project
     */
    public void onDescriptorDeclared(Action<? super StratumSpec> action) {
        if (this.descriptor != null) {
            action.execute(this.descriptor);
            return;
        }
        this.descriptorActions.add(action);
    }

    private <T extends StratumSpec> void declare(T spec, Action<? super T> action) {
        this.descriptor = spec;
        action.execute(spec);
        for (var pending : this.descriptorActions) {
            pending.execute(spec);
        }
        this.descriptorActions.clear();
    }

    private void select(ProjectMode selected) {
        if (this.mode.isPresent()) {
            var current = this.mode.get();
            if (current == selected) {
                return;
            }
            if (current == ProjectMode.STRATUM && selected == ProjectMode.USERDEV) {
                throw strataAreProjects();
            }
            throw new InvalidUserDataException("Cleanroom environment '" + current.name().toLowerCase(Locale.ROOT)
                            + "' is already registered. A project can register only one Cleanroom environment.");
        }
        this.mode.set(selected);
        var pending = List.copyOf(this.modeActions);
        this.modeActions.clear();
        for (var action : pending) {
            action.execute(selected);
        }
    }

    private DeobfHandler deobfHandler() {
        return this.project.getDependencies().getExtensions().getByType(DeobfHandler.class);
    }

}
