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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.gradle.testfixtures.ProjectBuilder;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

class LauncherVersionMetaValueSourceTest {

    private static String sha1Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes));
    }

    private static void serveRequests(ServerSocket server, byte[] manifestJson, byte[] metaJson) {
        while (!server.isClosed()) {
            try (var socket = server.accept()) {
                var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                var requestLine = reader.readLine();
                if (requestLine == null) {
                    continue;
                }
                var path = requestLine.split(" ")[1];
                String ifNoneMatch = null;
                for (var header = reader.readLine(); header != null && !header.isEmpty(); header = reader.readLine()) {
                    if (header.toLowerCase(Locale.ROOT).startsWith("if-none-match:")) {
                        ifNoneMatch = header.substring("if-none-match:".length()).strip();
                    }
                }
                var out = socket.getOutputStream();
                if ("/manifest.json".equals(path)) {
                    writeResponse(out, "200 OK", "\"manifest-v1\"", manifestJson);
                } else if ("/1.12.2.json".equals(path)) {
                    if ("\"meta-v1\"".equals(ifNoneMatch)) {
                        out.write(
                                "HTTP/1.1 304 Not Modified\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    } else {
                        writeResponse(out, "200 OK", "\"meta-v1\"", metaJson);
                    }
                } else {
                    out.write(
                            "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                }
                out.flush();
            } catch (IOException ignored) {
                break;
            }
        }
    }

    private static void writeResponse(java.io.OutputStream out, String status, String etag, byte[] body)
            throws IOException {
        var headers = ("HTTP/1.1 " + status + "\r\nETag: " + etag + "\r\nContent-Length: " + body.length
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        out.write(headers);
        out.write(body);
    }

    @Test
    void redownloadsCorruptVersionMetaEvenWhenStaleEtagExists(@TempDir Path tempDir) throws Exception {
        var metaJson = """
                       {
                         "id": "1.12.2",
                         "type": "release",
                         "mainClass": "net.minecraft.client.main.Main",
                         "libraries": []
                       }
                       """.getBytes(StandardCharsets.UTF_8);
        var metaSha1 = sha1Hex(metaJson);

        try (var server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            var baseUrl = "http://127.0.0.1:" + server.getLocalPort();
            var manifestJson = """
                               {
                                 "versions": [
                                   {
                                     "id": "1.12.2",
                                     "url": "%s/1.12.2.json",
                                     "sha1": "%s"
                                   }
                                 ]
                               }
                               """.formatted(baseUrl, metaSha1).getBytes(StandardCharsets.UTF_8);
            var serverThread = Thread.ofVirtual().start(() -> serveRequests(server, manifestJson, metaJson));
            try {
                var cacheDir = tempDir.resolve("cache");
                var versionDir = cacheDir.resolve("versions/1.12.2");
                Files.createDirectories(versionDir);
                var metaFile = versionDir.resolve("meta.json");
                Files.writeString(metaFile, "corrupted-content");
                Files.writeString(versionDir.resolve("meta.json.etag"), "\"meta-v1\"");

                var project = ProjectBuilder.builder().withProjectDir(tempDir.resolve("project").toFile()).build();
                var meta = project.getProviders().of(LauncherVersionMetaValueSource.class, spec -> {
                    spec.getParameters().getManifestUrl().set(baseUrl + "/manifest.json");
                    spec.getParameters().getMinecraftVersion().set("1.12.2");
                    spec.getParameters().getCacheDirectory().set(cacheDir.toFile());
                    spec.getParameters().getOffline().set(false);
                }).get();

                assertThat(meta.id()).isEqualTo("1.12.2");
                assertThat(IO.sha1(metaFile)).isEqualTo(metaSha1);
            } finally {
                server.close();
                serverThread.join(2_000);
            }
        }
    }

}
