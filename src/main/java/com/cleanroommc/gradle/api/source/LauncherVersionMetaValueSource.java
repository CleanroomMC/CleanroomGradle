/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.source;

import com.cleanroommc.gradle.api.util.IO;
import com.cleanroommc.launcherutils.manifest.VersionManifest;
import com.cleanroommc.launcherutils.version.VersionJson;

import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.ValueSource;
import org.gradle.api.provider.ValueSourceParameters;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;

/**
 * Resolves the {@link VersionJson} of an arbitrary Minecraft version through Mojang's launcher manifest:
 * {@code version_manifest_v2.json} -> version entry (url + sha1) -> version meta json.
 */
public abstract class LauncherVersionMetaValueSource
        implements ValueSource<VersionJson, LauncherVersionMetaValueSource.Parameters> {

    @Override
    public VersionJson obtain() {
        var params = this.getParameters();
        var version = params.getMinecraftVersion().get();
        var offline = params.getOffline().getOrElse(false);
        var cacheDirectory = params.getCacheDirectory().get().getAsFile();

        var manifestFile = new File(cacheDirectory, "version_manifest_v2.json");
        if (offline) {
            if (!manifestFile.isFile()) {
                var message = ("Gradle is offline and no cached launcher manifest exists at %s. "
                        + "Run the requested task once without --offline to resolve Minecraft %s from %s.").formatted(
                        manifestFile, version, params.getManifestUrl().get());
                throw new IllegalStateException(message);
            }
        } else {
            IO.downloadWithETag(params.getManifestUrl().get(), manifestFile);
        }

        var entry = IO.readJson(manifestFile, VersionManifest.class).find(version).orElseThrow(() -> {
            var message = "Minecraft version '%s' was not found in launcher manifest %s.".formatted(version,
                    manifestFile);
            return new IllegalArgumentException(message);
        });
        var metaUrl = entry.url();
        var metaSha1 = entry.sha1();

        var metaFile = new File(cacheDirectory, "versions/%s/meta.json".formatted(version));
        if (!IO.sha1Match(metaFile, metaSha1)) {
            if (offline) {
                var message = ("Gradle is offline and cached metadata for Minecraft %s is missing or corrupt at %s. "
                        + "Run the requested task once without --offline to download %s.").formatted(version, metaFile,
                        metaUrl);
                throw new IllegalStateException(message);
            }
            try {
                var metaPath = metaFile.toPath();
                Files.deleteIfExists(metaPath);
                Files.deleteIfExists(metaPath.resolveSibling(metaFile.getName() + ".etag"));
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to remove corrupt metadata cache at " + metaFile, e);
            }
            IO.downloadWithETag(metaUrl, metaFile);
            var actualSha1 = IO.sha1(metaFile);
            if (!actualSha1.equalsIgnoreCase(metaSha1)) {
                var message = "Downloaded metadata failed SHA-1 verification at %s: expected %s but got %s.".formatted(
                        metaFile, metaSha1, actualSha1);
                throw new IllegalStateException(message);
            }
        }
        return IO.readJson(metaFile, VersionJson.class);
    }

    public interface Parameters extends ValueSourceParameters {

        Property<String> getManifestUrl();

        Property<String> getMinecraftVersion();

        DirectoryProperty getCacheDirectory();

        Property<Boolean> getOffline();

    }

}
