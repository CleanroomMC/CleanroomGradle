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

import com.cleanroommc.gradle.api.schema.UserdevConfig;
import com.cleanroommc.gradle.api.util.IO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.gradle.api.artifacts.transform.TransformOutputs;
import org.gradle.api.file.FileSystemLocation;
import org.gradle.api.provider.Provider;
import org.gradle.process.ExecOperations;
import org.gradle.testfixtures.ProjectBuilder;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class PrepareUserdevTest {

    private static String sha1Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes));
    }

    private static byte[] emptyZipBytes() throws IOException {
        var temp = Files.createTempFile("empty", ".jar");
        try {
            try (var zip = new ZipOutputStream(Files.newOutputStream(temp))) {
                zip.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
                zip.write("Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            return Files.readAllBytes(temp);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void serveRequests(ServerSocket server, byte[] clientBytes, CountDownLatch clientDownloadStarted,
            CountDownLatch releaseClientDownload) {
        while (!server.isClosed()) {
            try (var socket = server.accept()) {
                var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                var requestLine = reader.readLine();
                if (requestLine == null) {
                    continue;
                }
                var path = requestLine.split(" ")[1];
                for (var header = reader.readLine(); header != null && !header.isEmpty(); header = reader.readLine()) {
                    // consume headers
                }
                var out = socket.getOutputStream();
                if ("/client.jar".equals(path)) {
                    clientDownloadStarted.countDown();
                    releaseClientDownload.await(5, TimeUnit.SECONDS);
                    var headers = ("HTTP/1.1 200 OK\r\nContent-Length: " + clientBytes.length
                            + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                    out.write(headers);
                    out.write(clientBytes);
                } else {
                    var body = "missing".getBytes(StandardCharsets.UTF_8);
                    var headers = ("HTTP/1.1 404 Not Found\r\nContent-Length: " + body.length
                            + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                    out.write(headers);
                    out.write(body);
                }
                out.flush();
            } catch (IOException | InterruptedException ignored) {
                break;
            }
        }
    }

    private static Throwable runTransform(org.gradle.api.Project project, Path userdevJar, Path cacheDir,
            Path outRoot) {
        var params = project.getObjects().newInstance(PrepareUserdev.Parameters.class);
        params.getSharedCacheDirectory().set(cacheDir.toFile());
        params.getOffline().set(false);
        var inputProvider = project.getLayout()
                .file(project.provider(userdevJar::toFile))
                .map(FileSystemLocation.class::cast);
        var action = new StubPrepareUserdev(params, inputProvider);
        try {
            action.transform(new TransformOutputs() {

                @Override
                public File dir(Object path) {
                    var dir = outRoot.resolve(path.toString()).toFile();
                    dir.mkdirs();
                    return dir;
                }

                @Override
                public File file(Object path) {
                    return outRoot.resolve(path.toString()).toFile();
                }

            });
            return null;
        } catch (Throwable t) {
            return t;
        }
    }

    @Test
    void concurrentAcquiresInSameJvmWaitInsteadOfOverlappingLockAndCleanFailedParts(@TempDir Path tempDir)
            throws Exception {
        var clientBytes = emptyZipBytes();
        var clientSha1 = sha1Hex(clientBytes);
        var clientDownloadStarted = new CountDownLatch(1);
        var releaseClientDownload = new CountDownLatch(1);

        try (var server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            var baseUrl = "http://127.0.0.1:" + server.getLocalPort();
            var serverThread = Thread.ofVirtual()
                    .start(() -> serveRequests(server, clientBytes, clientDownloadStarted, releaseClientDownload));
            var executor = Executors.newFixedThreadPool(2);
            try {
                var userdevJar = tempDir.resolve("userdev.jar");
                var config = new UserdevConfig(UserdevConfig.SPEC, new UserdevConfig.Minecraft("1.12.2",
                                new UserdevConfig.Download(baseUrl + "/client.jar", clientSha1),
                                new UserdevConfig.Download(baseUrl + "/server.jar", "0".repeat(40))),
                        new UserdevConfig.Loader("0.1.0", "14.23.5.2847", "com.cleanroommc",
                                "com.cleanroommc.HideFromUserdev", "com.cleanroommc.Primer"),
                        new UserdevConfig.Inputs("mcp", "stable", "init", Map.of("accesstransformer", "at:1",
                                        "decompiler", "dec:1", "mergetool", "mt:1")),
                        new UserdevConfig.Layout("binpatches.zip", "client/", "server/", "obf2srg.tsrg", "srg2mcp.tsrg",
                                "mcp2srg.tsrg", "access.txt", "constructors.txt", "exceptions.txt", "methods.csv",
                                "fields.csv", "params.csv", "initial", List.of(), "sas.txt", "patches", "sources"),
                        new UserdevConfig.Runs(new UserdevConfig.Run("Main", "Tweak", List.of()), new UserdevConfig.Run(
                                        "Main", "Tweak", List.of())));
                try (var zip = new ZipOutputStream(Files.newOutputStream(userdevJar))) {
                    zip.putNextEntry(new ZipEntry(UserdevConfig.meta(UserdevConfig.FILE_NAME)));
                    zip.write(IO.GSON.toJson(config).getBytes(StandardCharsets.UTF_8));
                    zip.closeEntry();
                }

                var project = ProjectBuilder.builder().withProjectDir(tempDir.resolve("project").toFile()).build();
                var cacheDir = tempDir.resolve("shared-cache");

                Future<Throwable> first = executor.submit(() -> runTransform(project, userdevJar, cacheDir,
                        tempDir.resolve("out-1")));
                assertThat(clientDownloadStarted.await(5, TimeUnit.SECONDS)).isTrue();
                Future<Throwable> second = executor.submit(() -> runTransform(project, userdevJar, cacheDir,
                        tempDir.resolve("out-2")));
                Thread.sleep(150);
                releaseClientDownload.countDown();

                var firstError = first.get(10, TimeUnit.SECONDS);
                var secondError = second.get(10, TimeUnit.SECONDS);

                // Both must reach the server.jar HTTP 404 rather than failing with OverlappingFileLockException
                assertThat(firstError)
                        .isInstanceOf(UncheckedIOException.class)
                        .hasRootCauseMessage("HTTP 404 downloading " + baseUrl + "/server.jar");
                assertThat(secondError)
                        .isInstanceOf(UncheckedIOException.class)
                        .hasRootCauseMessage("HTTP 404 downloading " + baseUrl + "/server.jar");
                assertThat(IO.sha1Match(cacheDir.resolve("versions/1.12.2/client.jar"), clientSha1)).isTrue();
                assertThat(cacheDir.resolve("versions/1.12.2/server.jar.part")).doesNotExist();
            } finally {
                releaseClientDownload.countDown();
                executor.shutdownNow();
                server.close();
                serverThread.join(2_000);
            }
        }
    }

    private static final class StubPrepareUserdev extends PrepareUserdev {

        private final Parameters parameters;
        private final Provider<FileSystemLocation> input;

        private StubPrepareUserdev(Parameters parameters, Provider<FileSystemLocation> input) {
            this.parameters = parameters;
            this.input = input;
        }

        @Override
        public Parameters getParameters() {
            return this.parameters;
        }

        @Override
        public Provider<FileSystemLocation> getInputArtifact() {
            return this.input;
        }

        @Override
        protected ExecOperations getExecOperations() {
            throw new UnsupportedOperationException();
        }

    }

}
