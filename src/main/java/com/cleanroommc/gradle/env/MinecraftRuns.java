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
import com.cleanroommc.gradle.api.task.mc.RunMinecraft;
import com.cleanroommc.gradle.api.util.IO;
import com.cleanroommc.launcherutils.version.VersionJson;

import com.google.gson.JsonObject;

import org.gradle.api.provider.Provider;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

/**
 * Shared wiring for {@link RunMinecraft} tasks so they do not look up the project extension.
 */
public final class MinecraftRuns {

    private static final String MOJANG_PLAYER_API = "https://api.mojang.com/users/profiles/minecraft/";

    private MinecraftRuns() { }

    public static void caches(RunMinecraft task, CachesExtension caches, Provider<VersionJson> versionMeta,
            boolean offline) {
        var assets = caches.getDirectory().dir("assets");
        var uuidCache = caches.getDirectory().file("uuid_cache.properties");
        task.getVanillaAssetsLocation().set(assets);
        task.getUuidCache().set(uuidCache);
        task.getOffline().set(offline);
        task.getVersionMeta().convention(versionMeta);
        task.getAssetIndexVersion().convention(versionMeta.map(meta -> meta.assetIndex().id()));
        task.getUUID()
                .convention(task.getUsername()
                                .zip(uuidCache,
                                        (user, cache) -> resolveUuid(offline, cache.getAsFile().toPath(),
                                                user).toString()));
    }

    public static void fml(RunMinecraft task, boolean client, Provider<String> launchClass, Provider<String> tweakClass,
            Provider<List<String>> jvmArgs, Provider<?> srgToMcp) {
        task.getMainClass().set(launchClass);
        task.getJvmArgumentProviders().add(jvmArgs::get);
        task.args("--tweakClass", tweakClass);
        task.systemProperty("net.minecraftforge.gradle.GradleStart.srg.srg-mcp", srgToMcp);
        task.dependsOn(srgToMcp);
        if (client) {
            task.jvmArgs("-Dmixin.debug.export=true", "-Dmixin.checks.interfaces=true");
        }
    }

    private static UUID resolveUuid(boolean offline, Path cachePath, String username) {
        var cacheProperties = new Properties();
        if (Files.exists(cachePath)) {
            try (var is = Files.newInputStream(cachePath)) {
                cacheProperties.load(is);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        if (cacheProperties.containsKey(username)) {
            return UUID.fromString(cacheProperties.getProperty(username));
        }
        UUID uuid = null;
        if (!offline) {
            try {
                var url = new URI(MOJANG_PLAYER_API + URLEncoder.encode(username, StandardCharsets.UTF_8));
                var request = HttpRequest.newBuilder(url).GET().build();
                var json = IO.httpClient()
                        .send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                        .body();
                var root = IO.readJson(json, JsonObject.class);
                if (root != null && root.has("id")) {
                    var dashed = root.get("id")
                            .getAsString()
                            .replaceFirst("(\\p{XDigit}{8})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}+)",
                                    "$1-$2-$3-$4-$5");
                    uuid = UUID.fromString(dashed);
                    cacheProperties.setProperty(username, uuid.toString());
                    Files.createDirectories(cachePath.toAbsolutePath().getParent());
                    try (var os = Files.newOutputStream(cachePath)) {
                        cacheProperties.store(os, "Mojang's Username => UUID Mapping");
                    }
                }
            } catch (IOException ignore) {
                // No network or an unreadable response, the deterministic fallback below covers it
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (URISyntaxException e) {
                throw new IllegalArgumentException(e);
            }
        }
        return uuid == null ? UUID.nameUUIDFromBytes(username.getBytes(StandardCharsets.UTF_8)) : uuid;
    }

}
