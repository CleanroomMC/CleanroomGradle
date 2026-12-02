/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.names;

import com.cleanroommc.gradle.api.util.IO;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;

/**
 * The SRG -> name lookups from a legacy MCP names zip ({@code fields.csv}, {@code methods.csv}, {@code params.csv}).
 * Columns are {@code searge, name, side, desc}. The {@code desc} of methods/fields becomes the member's javadoc.
 */
public record CsvNames(Map<String, String> fields,
        Map<String, String> methods,
        Map<String, String> params,
        Map<String, String> docs) {

    public static final String FIELDS_FILE = "fields.csv";
    public static final String METHODS_FILE = "methods.csv";
    public static final String PARAMS_FILE = "params.csv";

    /**
     * Reads the three CSVs out of an MCP names zip.
     */
    public static CsvNames fromZip(File zipFile) {
        var fields = new HashMap<String, String>();
        var methods = new HashMap<String, String>();
        var params = new HashMap<String, String>();
        var docs = new HashMap<String, String>();
        try (var zip = IO.zipIn(zipFile)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                var name = entry.getName();
                if (name.endsWith(FIELDS_FILE)) {
                    read(zip, fields, docs);
                } else if (name.endsWith(METHODS_FILE)) {
                    read(zip, methods, docs);
                } else if (name.endsWith(PARAMS_FILE)) {
                    read(zip, params, docs);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read MCP names zip " + zipFile, e);
        }
        return new CsvNames(fields, methods, params, docs);
    }

    public static void read(Path file, Map<String, String> names, Map<String, String> docs) {
        try (var in = Files.newInputStream(file)) {
            read(in, names, docs);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read MCP mapping csv: " + file, e);
        }
    }

    /**
     * Reads {@code searge, name, side, desc} (or {@code param, name, side}) records into {@code names}
     * and optionally {@code docs}.
     */
    public static void read(InputStream in, Map<String, String> names, Map<String, String> docs) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        var line = reader.readLine(); // header
        var hasDesc = docs != null && line != null && line.contains("desc");
        while ((line = reader.readLine()) != null) {
            if (line.isBlank()) {
                continue;
            }
            var parts = line.split(",", 4);
            if (parts.length < 2) {
                continue;
            }
            var searge = parts[0].trim();
            var mapped = parts[1].trim();
            if (searge.isEmpty() || mapped.isEmpty()) {
                continue;
            }
            names.put(searge, mapped);
            if (hasDesc && parts.length >= 4) {
                var desc = unquote(parts[3]);
                if (!desc.isEmpty()) {
                    docs.put(searge, desc);
                }
            }
        }
    }

    /**
     * Strips surrounding quotes and unescapes doubled quotes from a CSV field.
     */
    private static String unquote(String field) {
        var value = field.trim();
        if (value.length() >= 2 && value.charAt(0) == '"' && value.charAt(value.length() - 1) == '"') {
            value = value.substring(1, value.length() - 1).replace("\"\"", "\"");
        }
        return value;
    }

}
