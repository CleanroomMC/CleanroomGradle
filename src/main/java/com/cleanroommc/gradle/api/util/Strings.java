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

public final class Strings {

    private Strings() { }

    public static String capitalize(String value) {
        return value == null || value.isEmpty() ? value : Character.toUpperCase(value.charAt(0)) + value.substring(1);
    }

    public static String uncapitalize(String value) {
        return value == null || value.isEmpty() ? value : Character.toLowerCase(value.charAt(0)) + value.substring(1);
    }

    public static String camelCase(String hyphenated) {
        var result = new StringBuilder(hyphenated.length());
        for (var part : hyphenated.split("-")) {
            result.append(capitalize(part));
        }
        return result.toString();
    }

    public static String trailingSlash(String value) {
        return value.endsWith("/") ? value : value + "/";
    }

}
