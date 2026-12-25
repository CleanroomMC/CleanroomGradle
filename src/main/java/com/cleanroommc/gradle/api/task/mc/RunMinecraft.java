/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.task.mc;

import com.cleanroommc.gradle.api.task.LazilyConstructedJavaExec;
import com.cleanroommc.gradle.api.util.EnumValues;
import com.cleanroommc.gradle.api.util.Environment;
import com.cleanroommc.gradle.api.util.IO;
import com.cleanroommc.gradle.api.util.LaunchArguments;
import com.cleanroommc.launcherutils.version.VersionJson;
import com.cleanroommc.platformutils.Platform;

import org.gradle.api.GradleException;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.ProjectLayout;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputDirectory;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.UntrackedTask;
import org.gradle.work.DisableCachingByDefault;

import net.minecraftforge.fml.relauncher.Side;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Scanner;
import java.util.Set;
import java.util.function.Supplier;
import javax.inject.Inject;

@UntrackedTask(because = "Launches the game")
@DisableCachingByDefault(because = "Launches the game")
public abstract class RunMinecraft extends LazilyConstructedJavaExec {

    /**
     * Codes are filtered here so every time we quit, gradle doesn't report the task as errored.
     *
     * <p>The following is reported as a (reasonably) normal exit.
     * <ul>
     *     <li>0: Normal exit</li>
     *     <li>130: 128 (JVM) + 2 (SIGINT)</li>
     *     <li>143: 128 (JVM) + 15 (SIGTERM)</li>
     *     <li>-1073741510: (0xC000013A) STATUS_CONTROL_C_EXIT</li>
     * </ul>
     */
    private static final Set<Integer> STOPPED_EXITS = Set.of(0, 130, 143, -1073741510);

    private final Property<Side> side;
    private final Property<Environment> env;

    private boolean setCustomWorkingDir = false;

    @Inject
    public RunMinecraft(ObjectFactory objects) {
        this.side = objects.property(Side.class);
        this.env = objects.property(Environment.class);
        this.getAccessToken().convention("0");
        this.getUsername().convention("Developer");
        this.getOffline().convention(false);
        this.getLauncherVersion().convention("dev");
        this.getMainClass()
                .convention(this.getSide()
                                .map(side -> side.isClient()
                                        ? "net.minecraft.client.main.Main"
                                        : "net.minecraft.server.MinecraftServer"));

        this.setStandardInput(System.in);
        this.setStandardOutput(System.out);
        this.setErrorOutput(System.err);
        this.setIgnoreExitValue(true);

        this.jvmArgs("-Dfile.encoding=UTF-8");

        this.setMinHeapSize("1G");
        this.setMaxHeapSize("1G");
    }

    private static boolean consoleInput() throws IOException {
        var scanner = new Scanner(System.in);
        if (!scanner.hasNextLine()) {
            throw new EOFException("Standard input is closed");
        }
        var userInput = scanner.nextLine().trim();
        return userInput.startsWith("y") || userInput.startsWith("Y");
    }

    private static String joinLibraryPath(String existing, File extra) {
        var added = extra.getAbsolutePath();
        if (Platform.current().isWindows()) {
            added = added.replace("\"", "\\\"");
        }
        if (existing == null || existing.isBlank()) {
            return added;
        }
        return existing + File.pathSeparator + added;
    }

    @Inject
    public abstract ProjectLayout getProjectLayout();

    @Input
    public abstract Property<String> getMinecraftVersion();

    @Input
    public Property<Side> getSide() {
        return side;
    }

    public void setSide(String side) {
        this.side.set(EnumValues.parse(Side.class, side));
    }

    @Input
    public Property<Environment> getEnv() {
        return env;
    }

    public void setEnv(String env) {
        this.env.set(EnumValues.parse(Environment.class, env));
    }

    @InputDirectory
    @Optional
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract DirectoryProperty getNatives();

    @Internal
    public abstract DirectoryProperty getVanillaAssetsLocation();

    @Input
    public abstract Property<String> getAssetIndexVersion();

    @Input
    @Optional
    public abstract Property<String> getUsername();

    @Input
    @Optional
    public abstract Property<String> getUUID();

    @Input
    @Optional
    public abstract Property<String> getAccessToken();

    @Input
    @Optional
    public abstract Property<Boolean> getOffline();

    @Internal
    public abstract RegularFileProperty getUuidCache();

    @Internal
    public abstract Property<VersionJson> getVersionMeta();

    @Input
    public abstract Property<String> getLauncherVersion();

    @Override
    public void setWorkingDir(File dir) {
        this.setCustomWorkingDir = true;
        super.setWorkingDir(dir);
    }

    @Override
    public void setWorkingDir(Object dir) {
        this.setCustomWorkingDir = true;
        super.setWorkingDir(dir);
    }

    @Override
    public JavaExec workingDir(Object dir) {
        this.setCustomWorkingDir = true;
        return super.workingDir(dir);
    }

    @Override
    protected void beforeExec() {
        var logger = this.getLogger();
        var side = this.getSide().get();

        this.setClasspath(this.getProjectLayout().files(this.getClasspath().filter(File::exists).getFiles()));

        if (this.getNatives().isPresent()) {
            this.systemProperty("java.library.path", joinLibraryPath(System.getProperty("java.library.path"),
                            this.getNatives().get().getAsFile()));
        }

        if (!this.setCustomWorkingDir) {
            var dir = new File(this.getProjectLayout().getProjectDirectory().getAsFile(),
                    "run/" + this.getMinecraftVersion().get() + "/" + this.getEnv().get() + "/"
                            + side.name().toLowerCase(Locale.ENGLISH));
            dir.mkdirs();
            super.setWorkingDir(dir);
        }

        var consumerArgs = new ArrayList<>(this.getArgs());
        this.setArgs(new ArrayList<>());
        this.generateArguments(side);
        if (!consumerArgs.isEmpty()) {
            this.args(consumerArgs);
        }

        // Thanks to RetroFuturaGradle for this QoL
        if (side.isServer()) {
            this.args("nogui");

            var serverProperties = new File(this.getWorkingDir(), "server.properties");
            if (!serverProperties.exists()) {
                logger.warn("Start the server in offline mode? If yes, type 'y': ");
                try {
                    IO.writeString(serverProperties.toPath(), "online-mode=" + !consoleInput());
                } catch (IOException e) {
                    logger.error("Issue writing online mode to file, it will be set to true at runtime by default.", e);
                }
            }
            var eula = new File(this.getWorkingDir(), "eula.txt");
            if (!eula.exists()) {
                logger.warn("Do you accept the Minecraft EULA (https://www.minecraft.net/en-us/eula)? If yes, type "
                                + "'y': ");
                try {
                    IO.writeString(eula.toPath(), "eula=" + consoleInput());
                } catch (IOException e) {
                    logger.error("Issue accepting EULA!", e);
                }
            }
        }
    }

    @Override
    protected void afterExec() {
        var result = this.getExecutionResult().getOrNull();
        if (result != null && !STOPPED_EXITS.contains(result.getExitValue())) {
            throw new GradleException("Minecraft crashed (exit code " + result.getExitValue()
                            + "). See the log above and the crash-reports directory.");
        }
    }

    private void generateArguments(Side side) {
        if (side.isClient() && this.getEnv().get() == Environment.VANILLA) {
            var meta = this.getVersionMeta().get();
            var launch = new LaunchArguments(meta, buildSubstitutions(meta), Platform.current(),
                    this.getLogger()::warn);
            if (launch.hasGameArguments()) {
                this.args(launch.gameArguments().toArray());
                var jvm = launch.jvmArguments();
                if (!jvm.isEmpty()) {
                    this.jvmArgs(jvm);
                }
                return;
            }
            this.getLogger()
                    .warn("Version meta for {} declares neither 'arguments' nor 'minecraftArguments'; using legacy "
                                    + "launch arguments.",
                            this.getMinecraftVersion().get());
        }
        appendLegacyArguments(side);
    }

    /**
     * The pre-1.13 hardcoded argument list, resolved from the same properties as before (lazily, at exec time).
     * A dedicated server has no session and no assets, so it only takes the two arguments FML reads.
     */
    private void appendLegacyArguments(Side side) {
        this.args("--gameDir", (Supplier<File>) this::getWorkingDir, "--version", this.getMinecraftVersion());
        if (side.isServer()) {
            return;
        }
        this.args("--assetIndex", this.getAssetIndexVersion(), "--assetsDir", this.getVanillaAssetsLocation(),
                "--username", this.getUsername(), "--uuid", this.getUUID(), "--accessToken", this.getAccessToken());
    }

    private Map<String, String> buildSubstitutions(VersionJson meta) {
        var substitutions = new LinkedHashMap<String, String>();
        substitutions.put("auth_player_name", getUsername().get());
        substitutions.put("version_name", getMinecraftVersion().get());
        substitutions.put("game_directory", getWorkingDir().getAbsolutePath());
        substitutions.put("assets_root", getVanillaAssetsLocation().get().getAsFile().getAbsolutePath());
        substitutions.put("assets_index_name", getAssetIndexVersion().get());
        substitutions.put("auth_uuid", getUUID().get());
        substitutions.put("auth_access_token", getAccessToken().get());
        substitutions.put("user_type", "legacy");
        substitutions.put("version_type", meta.type() != null ? meta.type() : "release");
        substitutions.put("natives_directory", getNatives().get().getAsFile().getAbsolutePath());
        substitutions.put("clientid", "0");
        substitutions.put("auth_xuid", "0");
        substitutions.put("user_properties", "{}");
        substitutions.put("launcher_name", "cleanroomgradle");
        substitutions.put("launcher_version", getLauncherVersion().get());
        return substitutions;
    }

}
