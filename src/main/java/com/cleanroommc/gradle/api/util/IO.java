/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.util;

import com.cleanroommc.launcherutils.LauncherGson;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public final class IO {

    public static final Gson GSON = LauncherGson
            .register(new GsonBuilder().disableHtmlEscaping().setPrettyPrinting())
            .create();
    private static final Object HTTP_CLIENT_LOCK = new Object();
    private static final int ZIP_BUFFER = 1 << 16;

    private static HttpClient httpClient;

    private IO() { }

    public static <T> T readJson(InputStream stream, Class<T> type) {
        try (var reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            return GSON.fromJson(reader, type);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static <T> T readJson(File jsonPath, Class<T> type) {
        try (var reader = Files.newBufferedReader(jsonPath.toPath())) {
            return GSON.fromJson(reader, type);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static <T> T readJson(String jsonString, Class<T> type) {
        try (var reader = new StringReader(jsonString)) {
            return GSON.fromJson(reader, type);
        }
    }

    public static <T> T readJson(File jsonPath, Type type) {
        try (var reader = Files.newBufferedReader(jsonPath.toPath())) {
            return GSON.fromJson(reader, type);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static String sha1(Path path) {
        return HexFormat.of().formatHex(digest("SHA-1", path));
    }

    public static String sha1(File path) {
        return sha1(path.toPath());
    }

    public static String sha1(byte[] data) {
        return HexFormat.of().formatHex(digest("SHA-1", data));
    }

    public static String sha1(String value) {
        return sha1(value.getBytes(StandardCharsets.UTF_8));
    }

    public static boolean sha1Match(Path path, String expectedHash) {
        return Files.exists(path) && sha1(path).equalsIgnoreCase(expectedHash);
    }

    public static boolean sha1Match(File path, String expectedHash) {
        return sha1Match(path.toPath(), expectedHash);
    }

    public static byte[] sha256(byte[] data) {
        return digest("SHA-256", data);
    }

    public static String sha256Hex(byte[] data) {
        return HexFormat.of().formatHex(sha256(data));
    }

    public static String sha256Hex(Path path) {
        return HexFormat.of().formatHex(digest("SHA-256", path));
    }

    public static ZipOutputStream zipOut(File file) throws IOException {
        return zipOut(file.toPath(), ZIP_BUFFER);
    }

    public static ZipOutputStream zipOut(Path path, int bufferSize) throws IOException {
        var parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        return new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(path), bufferSize));
    }

    public static ZipInputStream zipIn(File file) throws IOException {
        return zipIn(file.toPath(), ZIP_BUFFER);
    }

    public static ZipInputStream zipIn(Path path, int bufferSize) throws IOException {
        return new ZipInputStream(new BufferedInputStream(Files.newInputStream(path), bufferSize));
    }

    public static byte[] readEntry(ZipFile zip, ZipEntry entry) throws IOException {
        try (var input = zip.getInputStream(entry)) {
            return input.readAllBytes();
        }
    }

    /**
     * Reads the file entry {@code name}, or returns {@code null} if the archive has no such file.
     *
     * @param archive the archive to read from
     * @param name the entry's path inside the archive
     */
    public static byte[] readEntry(File archive, String name) throws IOException {
        try (var zip = new ZipFile(archive)) {
            var entry = zip.getEntry(name);
            return entry == null || entry.isDirectory() ? null : readEntry(zip, entry);
        }
    }

    public static void writeEntry(ZipOutputStream output, String name, byte[] data) throws IOException {
        var entry = new ZipEntry(name);
        entry.setTime(0L);
        output.putNextEntry(entry);
        output.write(data);
        output.closeEntry();
    }

    public static void writeString(Path path, String content) throws IOException {
        var parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }

    public static void writeLines(Path path, List<String> lines) throws IOException {
        writeString(path, lines.isEmpty() ? "" : String.join("\n", lines) + "\n");
    }

    public static void deleteDirectory(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (var entries = Files.walk(directory)) {
            for (var entry : entries.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(entry);
            }
        }
    }

    public static void move(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Rewrites a ZIP with stable entry order and timestamps.
     *
     * @param path the archive to rewrite in place
     */
    public static void normalizeZip(Path path) {
        try {
            writeZip(path, output -> {
                try (var input = new ZipFile(path.toFile())) {
                    for (var entry : sortedEntries(input).entrySet()) {
                        writeEntry(output, entry.getKey(), readEntry(input, entry.getValue()));
                    }
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to normalize ZIP " + path, e);
        }
    }

    /**
     * Writes a ZIP to a temporary sibling and moves it over {@code target} once {@code writer} finishes,
     * so a failed write never leaves a truncated archive behind.
     *
     * @param target the archive to create or replace
     * @param writer writes the entries
     */
    public static void writeZip(Path target, ZipWriter writer) throws IOException {
        var absolute = target.toAbsolutePath();
        Files.createDirectories(absolute.getParent());
        var temporary = Files.createTempFile(absolute.getParent(), absolute.getFileName().toString(), ".tmp");
        try {
            try (var output = zipOut(temporary, ZIP_BUFFER)) {
                writer.write(output);
            }
            move(temporary, absolute);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * The file entries of an archive, sorted by name.
     *
     * @param zip the archive to index
     * @throws IOException if two entries share a name
     */
    public static TreeMap<String, ZipEntry> sortedEntries(ZipFile zip) throws IOException {
        var entries = new TreeMap<String, ZipEntry>();
        var enumeration = zip.entries();
        while (enumeration.hasMoreElements()) {
            var entry = enumeration.nextElement();
            if (!entry.isDirectory() && entries.put(entry.getName(), entry) != null) {
                throw new IOException("Duplicate entry " + entry.getName() + " in " + zip.getName());
            }
        }
        return entries;
    }

    /**
     * Copies the file entry {@code name} to {@code output}.
     * Returns {@code false} if the archive has no such file.
     *
     * @param archive the archive to read from
     * @param name the entry's path inside the archive
     * @param output where the entry is copied to
     */
    public static boolean extractEntry(File archive, String name, Path output) throws IOException {
        try (var zip = new ZipFile(archive)) {
            var entry = zip.getEntry(name);
            if (entry == null || entry.isDirectory()) {
                return false;
            }
            Files.createDirectories(output.toAbsolutePath().getParent());
            try (var input = zip.getInputStream(entry)) {
                Files.copy(input, output, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        }
    }

    public static void downloadWithETag(String url, File dest) {
        try {
            var target = dest.toPath().toAbsolutePath();
            var parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            var etagPath = target.resolveSibling(target.getFileName() + ".etag");
            var builder = HttpRequest.newBuilder(URI.create(url));
            if (Files.isRegularFile(target) && Files.isRegularFile(etagPath)) {
                builder.header("If-None-Match", Files.readString(etagPath, StandardCharsets.UTF_8).strip());
            }
            var response = httpClient().send(builder.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() == 200) {
                writeAtomically(target, response.body());
                var etag = response.headers().firstValue("ETag");
                if (etag.isPresent()) {
                    writeAtomically(etagPath, etag.get().getBytes(StandardCharsets.UTF_8));
                }
            } else if (response.statusCode() != 304) {
                throw new RuntimeException("HTTP " + response.statusCode() + " downloading " + url + " to " + dest
                                + ". Check the URL, proxy, and repository availability.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while downloading " + url + " to " + dest
                            + ". Rerun the task to retry.",
                    e);
        } catch (IOException e) {
            throw new RuntimeException("Failed to download " + url + " to " + dest
                            + ". Check network access and filesystem permissions, then rerun the task.",
                    e);
        }
    }

    public static HttpClient httpClient() {
        synchronized (HTTP_CLIENT_LOCK) {
            if (httpClient == null) {
                httpClient = HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .connectTimeout(Duration.ofSeconds(30))
                        .build();
            }
            return httpClient;
        }
    }

    static void closeHttpClient() {
        final HttpClient client;
        synchronized (HTTP_CLIENT_LOCK) {
            client = httpClient;
            httpClient = null;
        }
        if (client != null) {
            client.close();
        }
    }

    private static void writeAtomically(Path target, byte[] bytes) throws IOException {
        var directory = target.toAbsolutePath().getParent();
        var temp = Files.createTempFile(directory, target.getFileName() + ".", ".tmp");
        try {
            Files.write(temp, bytes);
            move(temp, target);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static byte[] digest(String algorithm, byte[] data) {
        return messageDigest(algorithm).digest(data);
    }

    private static byte[] digest(String algorithm, Path path) {
        var md = messageDigest(algorithm);
        try (var in = new DigestInputStream(Files.newInputStream(path), md)) {
            in.transferTo(OutputStream.nullOutputStream());
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to hash " + path, e);
        }
        return md.digest();
    }

    private static MessageDigest messageDigest(String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(algorithm + " is unavailable", e);
        }
    }

    @FunctionalInterface
    public interface ZipWriter {

        void write(ZipOutputStream output) throws IOException;

    }

}
