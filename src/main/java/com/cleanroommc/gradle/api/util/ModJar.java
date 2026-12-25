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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import org.gradle.api.problems.ProblemId;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/**
 * One read of a built jar, judged the way Cleanroom's Bedrock judges it at launch.
 */
public final class ModJar {

    public static final String MOD_FILE = "mod.json";
    public static final String STRATUM_FILE = "stratum.json";
    public static final String DIGEST_FILE = "META-INF/cleanroom.digest";
    public static final Pattern ID = Pattern.compile("[a-z][a-z0-9_]{1,63}");

    private static final List<String> MOD_ENTRYPOINTS = List.of("com/cleanroommc/cleanroom/mod/Mod",
            "com/cleanroommc/cleanroom/mod/ClientMod", "com/cleanroommc/cleanroom/mod/ServerMod");
    private static final String[] LABELS = { "Mod", "ClientMod", "ServerMod", "Primer" };
    private static final Set<String> MOD_ONLY = Set.of("kind", "side", "network", "checkForTamper", "updates", "mixins",
            "accessTransformers", "primer", "instance");

    private final String name;
    private final Attributes manifest;
    private final byte[] mod;
    private final byte[] stratum;
    private final Map<String, Header> classes;

    private ModJar(String name, Attributes manifest, byte[] mod, byte[] stratum, Map<String, Header> classes) {
        this.name = name;
        this.manifest = manifest;
        this.mod = mod;
        this.stratum = stratum;
        this.classes = classes;
    }

    public static ModJar read(Path jar) throws IOException {
        try (var zip = new ZipFile(jar.toFile())) {
            var manifest = new Attributes();
            var classes = new HashMap<String, Header>();
            byte[] mod = null;
            byte[] stratum = null;
            for (var entries = zip.entries(); entries.hasMoreElements();) {
                var entry = entries.nextElement();
                var entryName = entry.getName();
                if (entryName.equals(JarFile.MANIFEST_NAME)) {
                    try (var stream = zip.getInputStream(entry)) {
                        manifest = new Manifest(stream).getMainAttributes();
                    }
                } else if (entryName.equals(MOD_FILE)) {
                    mod = IO.readEntry(zip, entry);
                } else if (entryName.equals(STRATUM_FILE)) {
                    stratum = IO.readEntry(zip, entry);
                } else if (entryName.endsWith(".class")) {
                    var reader = new ClassReader(IO.readEntry(zip, entry));
                    classes.put(reader.getClassName(), new Header(reader.getAccess(), reader.getSuperName(),
                                    reader.getInterfaces()));
                }
            }
            return new ModJar(jar.getFileName().toString(), manifest, mod, stratum, classes);
        }
    }

    /**
     * A SHA-256 over every file entry but {@link #DIGEST_FILE}, in name order. Each entry adds its name in UTF-8, a zero
     * byte and its bytes. Matches Bedrock's {@code ModDescriptors.digest}.
     *
     * @param jar the finished jar
     */
    public static String digest(Path jar) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (var zip = new ZipFile(jar.toFile())) {
            var entries = zip.stream()
                    .filter(entry -> !entry.isDirectory() && !entry.getName().equals(DIGEST_FILE))
                    .sorted((a, b) -> a.getName().compareTo(b.getName()))
                    .toList();
            for (var entry : entries) {
                digest.update(entry.getName().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(IO.readEntry(zip, entry));
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * The problems Bedrock would find in {@code json}, as {@code file} in {@code where}. The block writers check their own
     * output with this before writing it.
     *
     * @param json  the descriptor
     * @param file  {@link #MOD_FILE} or {@link #STRATUM_FILE}
     * @param where the jar or block holding it, for the labels
     */
    public static List<Finding> validate(JsonObject json, String file, String where) {
        var check = new Check(file.equals(STRATUM_FILE), file + " in " + where + ": ", new ArrayList<>());
        check.descriptor(json);
        return check.findings();
    }

    private static JsonObject parse(byte[] bytes) {
        try {
            var root = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
            return root.isJsonObject() ? root.getAsJsonObject() : null;
        } catch (JsonParseException e) {
            return null;
        }
    }

    public String name() {
        return this.name;
    }

    public boolean isMod() {
        return this.mod != null;
    }

    /**
     * The access transformers Bedrock applies from this jar, named relative to {@code META-INF}. A Cleanroom mod lists
     * them in {@code mod.json}, and any other jar in {@code FMLAT}.
     */
    public List<String> accessTransformers() {
        return accessTransformers(true);
    }

    public List<String> accessTransformers(boolean bedrock) {
        if (!bedrock || this.mod == null) {
            var names = this.manifest.getValue("FMLAT");
            return names == null || names.isBlank() ? List.of() : List.of(names.trim().split("\\s+"));
        }
        var json = parse(this.mod);
        if (json == null || !json.has("accessTransformers") || !json.get("accessTransformers").isJsonArray()) {
            return List.of();
        }
        return json.getAsJsonArray("accessTransformers").asList().stream().map(JsonElement::getAsString).toList();
    }

    public boolean checkForTamper() {
        var json = this.mod == null ? null : parse(this.mod);
        return json != null
                && json.get("checkForTamper") instanceof JsonPrimitive value
                && value.isBoolean()
                && value.getAsBoolean();
    }

    /**
     * Finds what Cleanroom would reject or ignore in this jar when it loads as a mod.
     *
     * @param primerClass the binary name of the interface a primer implements
     */
    public List<Finding> checkMod(String primerClass) {
        var findings = new ArrayList<Finding>();
        var kinds = entrypoints(primerClass.replace('.', '/'), findings);
        if (this.mod == null) {
            if (kinds != 0) {
                findings.add(new Finding(CleanroomProblems.MOD_ENTRYPOINT,
                        this.name + " holds a Mod, ClientMod, ServerMod or Primer and no " + MOD_FILE,
                        "Cleanroom fails the launch, since a mod can't load without " + MOD_FILE
                                + " at the jar's root.",
                        "Add " + MOD_FILE + " to the main resources, or declare the mod with cleanroom.mod { }"));
            }
            return findings;
        }
        if (this.stratum != null) {
            findings.add(new Finding(CleanroomProblems.JAR_CONTENT,
                    this.name + " holds both " + MOD_FILE + " and " + STRATUM_FILE,
                    "Cleanroom fails the launch on a jar holding both. A mod needs only " + MOD_FILE + ".",
                    "Remove " + STRATUM_FILE + ". A mod's data and assets load without it"));
        }
        for (var attribute : List.of("ModType", "FMLAT", "MixinConfigs")) {
            var value = this.manifest.getValue(attribute);
            if (value != null) {
                findings.add(ignored(attribute, value));
            }
        }
        var json = parse(this.mod);
        if (json == null) {
            findings.add(malformed(MOD_FILE));
            return findings;
        }
        findings.addAll(validate(json, MOD_FILE, this.name));
        if (json.has("primer") && (kinds & 8) == 0) {
            findings.add(new Finding(CleanroomProblems.MOD_ENTRYPOINT,
                    MOD_FILE + " in " + this.name + " sets primer, and the jar holds no Primer",
                    "Cleanroom fails the launch, since primer orders a Primer the jar does not have.",
                    "Add a class implementing Primer, or remove primer from " + MOD_FILE));
        }
        return findings;
    }

    public List<Finding> checkStratum() {
        var findings = new ArrayList<Finding>();
        if (this.stratum == null) {
            findings.add(new Finding(CleanroomProblems.JAR_CONTENT, this.name + " holds no " + STRATUM_FILE,
                    "Cleanroom reads the jar as a plain resource pack, so its data never loads.",
                    "Add src/main/resources/" + STRATUM_FILE + ", or set cleanroom.stratum { id = '...' }"));
        }
        if (this.mod != null) {
            findings.add(new Finding(CleanroomProblems.JAR_CONTENT, this.name + " holds " + MOD_FILE,
                    "A stratum holds only data and assets, and Cleanroom fails the launch on a jar holding both files.",
                    "Remove " + MOD_FILE + ". A mod is a userdev project declared with cleanroom.mod { }"));
        }
        if (!this.classes.isEmpty()) {
            findings.add(new Finding(CleanroomProblems.JAR_CONTENT,
                    this.name + " holds " + this.classes.size() + (this.classes.size() == 1 ? " class" : " classes"),
                    "A stratum holds only data and assets, and Cleanroom fails the launch on one holding code.",
                    "Move the code into a mod, or remove the .class files from the stratum's resources"));
        }
        if (this.stratum != null) {
            var json = parse(this.stratum);
            if (json == null) {
                findings.add(malformed(STRATUM_FILE));
            } else {
                findings.addAll(validate(json, STRATUM_FILE, this.name));
            }
        }
        return findings;
    }

    private Finding ignored(String attribute, String value) {
        var names = Arrays.stream(value.trim().split("\\s+")).map(name -> '"' + name + '"').toList();
        var list = String.join(", ", names);
        var label = attribute + " in " + this.name + " is ignored beside " + MOD_FILE;
        return switch (attribute) {
            case "ModType" ->
                    new Finding(CleanroomProblems.IGNORED_MANIFEST_ATTRIBUTE, label,
                            MOD_FILE + " marks the jar as a Cleanroom mod, so Cleanroom ignores ModType.",
                            "Remove ModType from jar.manifest");
            case "FMLAT" ->
                    new Finding(CleanroomProblems.IGNORED_MANIFEST_ATTRIBUTE, label,
                            "Cleanroom reads a Cleanroom mod's access transformers from " + MOD_FILE
                                    + " and ignores FMLAT, so " + value.trim() + " never "
                                    + (names.size() == 1 ? "applies." : "apply."),
                            "Remove FMLAT from jar.manifest and add \"accessTransformers\": [" + list + "] to "
                                    + MOD_FILE + ".");
            default ->
                    new Finding(CleanroomProblems.IGNORED_MANIFEST_ATTRIBUTE, label,
                            "Cleanroom reads a Cleanroom mod's Mixin configs from " + MOD_FILE
                                    + " and ignores MixinConfigs, so " + value.trim() + " never "
                                    + (names.size() == 1 ? "loads." : "load."),
                            "Remove MixinConfigs from jar.manifest and add \"mixins\": [" + list + "] to " + MOD_FILE
                                    + ".");
        };
    }

    private Finding malformed(String file) {
        return new Finding(CleanroomProblems.INVALID_DESCRIPTOR, file + " in " + this.name + " is not a JSON object",
                "Cleanroom fails the launch on a descriptor it can't read.", "Fix the JSON in " + file);
    }

    /**
     * The entrypoint kinds the jar's concrete classes implement, as bits in {@link #LABELS} order.
     */
    private int entrypoints(String primer, List<Finding> findings) {
        var known = new HashMap<String, Integer>();
        for (var bit = 0; bit < MOD_ENTRYPOINTS.size(); bit++) {
            known.put(MOD_ENTRYPOINTS.get(bit), 1 << bit);
        }
        known.put(primer, 8);
        List<List<String>> found = List.of(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        for (var entry : this.classes.entrySet()) {
            if ((entry.getValue().access() & (Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT)) != 0) {
                continue;
            }
            var kind = kinds(entry.getKey(), known);
            var className = entry.getKey().replace('/', '.');
            if (Integer.bitCount(kind) > 1) {
                findings.add(new Finding(CleanroomProblems.MOD_ENTRYPOINT,
                        className + " in " + this.name
                                + " implements more than one of Mod, ClientMod, ServerMod and Primer",
                        "Cleanroom fails the launch. Each needs a class of its own, so a side's code never loads on "
                                + "the " + "other side and game code never loads at boot.",
                        "Split " + className + " into one class per interface"));
            }
            for (var bit = 0; bit < 4; bit++) {
                if ((kind & 1 << bit) != 0) {
                    found.get(bit).add(className);
                }
            }
        }
        var kinds = 0;
        for (var bit = 0; bit < 4; bit++) {
            var names = found.get(bit).stream().sorted().toList();
            if (names.size() > 1) {
                findings.add(new Finding(CleanroomProblems.MOD_ENTRYPOINT,
                        this.name + " holds more than one " + LABELS[bit] + ": " + String.join(", ", names),
                        "Cleanroom fails the launch, since a mod has at most one " + LABELS[bit] + ".",
                        "Keep one concrete " + LABELS[bit] + ", and make the others abstract or remove them"));
            }
            if (!names.isEmpty()) {
                kinds |= 1 << bit;
            }
        }
        return kinds;
    }

    /**
     * Supertypes are followed only through classes the jar holds, as Bedrock follows them.
     */
    private int kinds(String className, Map<String, Integer> known) {
        if (className == null) {
            return 0;
        }
        var cached = known.get(className);
        if (cached != null) {
            return cached;
        }
        known.put(className, 0);
        var header = this.classes.get(className);
        var kind = 0;
        if (header != null) {
            kind = kinds(header.superName(), known);
            for (var implemented : header.interfaces()) {
                kind |= kinds(implemented, known);
            }
        }
        known.put(className, kind);
        return kind;
    }

    /**
     * One problem Cleanroom would have with the jar at launch, worded for the Problems API.
     *
     * @param label    names the jar and the entry or attribute
     * @param details  what Cleanroom does with it at launch
     * @param solution the exact change
     */
    public record Finding(ProblemId id, String label, String details, String solution) {

        static Finding descriptor(String label, String solution) {
            return new Finding(CleanroomProblems.INVALID_DESCRIPTOR, label,
                    "Cleanroom fails the launch on this descriptor.", solution);
        }

    }

    /**
     * Walks a descriptor in the order Bedrock's {@code ModDescriptors.parse} does, with its wording.
     */
    private record Check(boolean stratum, String prefix, List<Finding> findings) {

        private static boolean isValidRange(String spec) {
            if (spec.isEmpty()) {
                return false;
            }
            int i = 0;
            while (i < spec.length()) {
                char open = spec.charAt(i);
                if (open != '[' && open != '(') {
                    return false;
                }
                int closeIndex = -1;
                for (int j = i + 1; j < spec.length(); j++) {
                    char c = spec.charAt(j);
                    if (c == '[' || c == '(') {
                        return false;
                    }
                    if (c == ']' || c == ')') {
                        closeIndex = j;
                        break;
                    }
                }
                if (closeIndex < 0) {
                    return false;
                }
                char close = spec.charAt(closeIndex);
                String body = spec.substring(i + 1, closeIndex);
                if (!isValidRestriction(open == '[', close == ']', body)) {
                    return false;
                }
                i = closeIndex + 1;
                if (i < spec.length()) {
                    if (spec.charAt(i) != ',' || i + 1 == spec.length()) {
                        return false;
                    }
                    i++;
                }
            }
            return true;
        }

        private static boolean isValidRestriction(boolean lowerInclusive, boolean upperInclusive, String body) {
            int comma = body.indexOf(',');
            if (comma < 0) {
                return lowerInclusive && upperInclusive && !body.trim().isEmpty();
            }
            if (body.indexOf(',', comma + 1) >= 0) {
                return false;
            }
            String lower = body.substring(0, comma).trim();
            String upper = body.substring(comma + 1).trim();
            if (!lower.isEmpty() && !upper.isEmpty()) {
                int order = compareVersions(lower, upper);
                if (order > 0 || order == 0 && !(lowerInclusive && upperInclusive)) {
                    return false;
                }
            }
            return true;
        }

        private static int compareVersions(String left, String right) {
            String[] a = left.split("[.-]");
            String[] b = right.split("[.-]");
            int max = Math.max(a.length, b.length);
            for (int i = 0; i < max; i++) {
                String leftPart = i < a.length ? a[i] : "0";
                String rightPart = i < b.length ? b[i] : "0";
                boolean leftNumeric = !leftPart.isEmpty() && leftPart.chars().allMatch(Character::isDigit);
                boolean rightNumeric = !rightPart.isEmpty() && rightPart.chars().allMatch(Character::isDigit);
                int cmp;
                if (leftNumeric && rightNumeric) {
                    String leftNormalized = stripLeadingZeros(leftPart);
                    String rightNormalized = stripLeadingZeros(rightPart);
                    cmp = Integer.compare(leftNormalized.length(), rightNormalized.length());
                    if (cmp == 0) {
                        cmp = leftNormalized.compareTo(rightNormalized);
                    }
                } else if (leftNumeric != rightNumeric) {
                    cmp = leftNumeric ? 1 : -1;
                } else {
                    cmp = leftPart.compareToIgnoreCase(rightPart);
                }
                if (cmp != 0) {
                    return cmp;
                }
            }
            return 0;
        }

        private static String stripLeadingZeros(String digits) {
            int i = 0;
            while (i + 1 < digits.length() && digits.charAt(i) == '0') {
                i++;
            }
            return digits.substring(i);
        }

        void problem(String path, String message, String solution) {
            this.findings.add(Finding.descriptor(this.prefix + path + " " + message, solution));
        }

        void descriptor(JsonObject json) {
            for (var key : json.keySet()) {
                if (this.stratum && MOD_ONLY.contains(key)) {
                    problem("$." + key, "is not allowed in a stratum, which holds no code",
                            "Remove " + key + ". A stratum that needs it is a mod");
                }
            }
            var schema = json.get("schema");
            if (schema != null) {
                if (!(schema instanceof JsonPrimitive number && number.isNumber())) {
                    problem("$.schema", "must be a number", "Set schema to 1, or leave it out");
                } else if (number.getAsInt() != 1) {
                    problem("$.schema", "is " + schema + ", and Cleanroom reads only 1",
                            "Set schema to 1, or leave it out");
                }
            }
            var id = string(json, "$", "id");
            if (id == null) {
                if (!json.has("id")) {
                    problem("$.id", "is required", "Set id");
                }
            } else if (!ID.matcher(id).matches()) {
                problem("$.id", "'" + id + "' must match " + ID.pattern(),
                        "Use 2 to 64 lowercase letters, digits and underscores, starting with a letter");
            }
            version(json);
            string(json, "$", "name");
            if (object(json, "$", "links") instanceof JsonObject links) {
                for (var key : links.keySet()) {
                    string(links, "$.links", key);
                }
            }
            if (object(json, "$", "art") instanceof JsonObject art) {
                for (var key : List.of("icon", "item", "banner", "background")) {
                    string(art, "$.art", key);
                }
                strings(art, "$.art", "screenshots");
            }
            for (var relation : List.of("requires", "optional", "conflicts")) {
                dependencies(json, relation);
            }
            var side = choice(json, "$", "side", "both", "client", "server");
            network(json, side == null ? "both" : side);
            if (object(json, "$", "compatibleSince") instanceof JsonObject since) {
                if (string(since, "$.compatibleSince", "network") != null && this.stratum) {
                    problem("$.compatibleSince.network", "is not allowed in a stratum, whose data the server syncs",
                            "Remove compatibleSince.network");
                }
                string(since, "$.compatibleSince", "saves");
            }
            if (object(json, "$", "custom") instanceof JsonObject custom) {
                for (var key : custom.keySet()) {
                    if (key.indexOf(':') <= 0) {
                        problem("$.custom." + key, "must be namespaced", "Rename it to 'modid:" + key + "'");
                    }
                }
            }
            for (var key : List.of("summary", "description", "license")) {
                string(json, "$", key);
            }
            people(json, "authors");
            people(json, "contributors");
            string(json, "$", "credits");
            choice(json, "$", "kind", "mod", "library", "api");
            ordering(json, "$", "before");
            ordering(json, "$", "after");
            strings(json, "$", "provides");
            var tamper = json.get("checkForTamper");
            if (tamper != null && !(tamper instanceof JsonPrimitive bool && bool.isBoolean())) {
                problem("$.checkForTamper", "must be true or false", "Set checkForTamper to true or false");
            }
            string(json, "$", "updates");
            strings(json, "$", "mixins");
            strings(json, "$", "accessTransformers");
            instance(json);
            primer(json);
            var priority = json.get("priority");
            if (priority != null && !(priority instanceof JsonPrimitive number && number.isNumber())) {
                problem("$.priority", "must be a number", "Write priority as a number");
            }
        }

        private void version(JsonObject json) {
            var version = string(json, "$", "version");
            if (version == null || version.isBlank()) {
                if (version != null || !json.has("version")) {
                    problem("$.version", "is required", "Set version");
                }
            } else if (version.contains("${")) {
                this.findings.add(new Finding(CleanroomProblems.DESCRIPTOR_VERSION,
                        this.prefix + "$.version '" + version
                                + "' still holds a placeholder the build should have expanded",
                        "Cleanroom fails the launch on an unexpanded version.",
                        "Write \"${version}\", which CleanroomGradle replaces with the project version, or expand the "
                                + "placeholder in processResources"));
            } else if (version.equals("unspecified")) {
                this.findings.add(new Finding(CleanroomProblems.DESCRIPTOR_VERSION,
                        this.prefix + "$.version is 'unspecified'",
                        "The project has no version, so every build of the mod reads as the same version.",
                        "Set version in the buildscript"));
            }
        }

        private void dependencies(JsonObject json, String relation) {
            if (!(object(json, "$", relation) instanceof JsonObject rules)) {
                return;
            }
            var at = "$." + relation;
            for (var rule : rules.entrySet()) {
                if (rule.getKey().equals("*")) {
                    problem(at, "can't hold '*', name each mod instead", "Name each mod explicitly");
                }
                if (rule.getValue() instanceof JsonObject object) {
                    var path = at + "." + rule.getKey();
                    range(path + ".version", string(object, path, "version"));
                    string(object, path, "reason");
                    string(object, path, "link");
                    choice(object, path, "side", "both", "client", "server");
                    if (!relation.equals("conflicts")) {
                        choice(object, path, "order", "after", "before", "none");
                    }
                } else {
                    range(at + "." + rule.getKey(), string(rules, at, rule.getKey()));
                }
            }
        }

        private void range(String path, String range) {
            if (range != null && !range.equals("*") && !isValidRange(range)) {
                problem(path, "'" + range + "' must be '*' or a range",
                        "Use '*' or a range such as '[1.2,)' or '[1.0,2.0)'");
            }
        }

        /**
         * A side the member leaves out is never required on a side {@code side} excludes.
         */
        private void network(JsonObject json, String side) {
            var network = json.get("network");
            if (network == null) {
                return;
            }
            String client;
            String server;
            if (network instanceof JsonObject sides) {
                client = choice(sides, "$.network", "client", "required", "recommended", "optional");
                server = choice(sides, "$.network", "server", "required", "recommended", "optional");
            } else {
                client = server = choice(json, "$", "network", "required", "recommended", "optional");
            }
            var other = side.equals("client") ? "server" : "client";
            if (!side.equals("both") && "required".equals(other.equals("client") ? client : server)) {
                problem("$.network", "requires the mod on the " + other + ", where 'side' keeps it from loading",
                        "Leave the " + other + " out of network, or set side to 'both'");
            }
        }

        private void primer(JsonObject json) {
            if (!(object(json, "$", "primer") instanceof JsonObject primer)) {
                return;
            }
            choice(primer, "$.primer", "stage", "early", "late");
            ordering(primer, "$.primer", "before");
            ordering(primer, "$.primer", "after");
            if (object(primer, "$.primer", "coremods") instanceof JsonObject coremods) {
                var named = !ordering(coremods, "$.primer.coremods", "before").isEmpty() | !ordering(coremods,
                                "$.primer.coremods", "after").isEmpty();
                if (named && primer.has("stage")) {
                    problem("$.primer.stage",
                            "can't be set beside 'coremods', which puts the primer in the legacy stage",
                            "Remove primer.stage");
                }
            }
        }

        private List<String> ordering(JsonObject parent, String at, String key) {
            var values = strings(parent, at, key);
            if (values.contains("*")) {
                problem(at + "." + key, "can't hold '*', name each mod instead", "Name each mod explicitly");
            }
            return values;
        }

        private void instance(JsonObject json) {
            for (var path : strings(json, "$", "instance")) {
                if (path.startsWith("/")
                        || path.indexOf('\\') >= 0
                        || path.indexOf(':') >= 0
                        || Arrays.stream(path.split("/"))
                                .anyMatch(part -> part.isEmpty() || part.equals(".") || part.equals(".."))) {
                    problem("$.instance", "'" + path + "' must be a path inside the game directory, written with '/'",
                            "Name a path relative to the game directory, such as 'config/modid'");
                    return;
                }
            }
        }

        private void people(JsonObject json, String key) {
            var value = json.get(key);
            if (value == null) {
                return;
            }
            if (!(value instanceof JsonArray people)) {
                problem("$." + key, "must be a list", "Write " + key + " as a list of names or objects with a name");
                return;
            }
            for (var i = 0; i < people.size(); i++) {
                var path = "$." + key + "[" + i + "]";
                if (people.get(i) instanceof JsonObject person) {
                    if (string(person, path, "name") == null && !person.has("name")) {
                        problem(path + ".name", "is required", "Set name");
                    }
                    string(person, path, "role");
                    string(person, path, "link");
                } else if (!(people.get(i) instanceof JsonPrimitive name && name.isString())) {
                    problem(path, "must be a name or an object with a name",
                            "Write it as a name or an object with a name");
                }
            }
        }

        private String choice(JsonObject json, String path, String key, String... values) {
            var chosen = string(json, path, key);
            if (chosen != null && !List.of(values).contains(chosen)) {
                problem(path + "." + key, "'" + chosen + "' must be one of " + List.of(values),
                        "Use one of " + List.of(values));
                return null;
            }
            return chosen;
        }

        private String string(JsonObject json, String path, String key) {
            var value = json.get(key);
            if (value == null) {
                return null;
            }
            if (value instanceof JsonPrimitive primitive && primitive.isString()) {
                return primitive.getAsString();
            }
            problem(path + "." + key, "must be a string", "Write " + key + " as a string");
            return null;
        }

        private JsonObject object(JsonObject json, String path, String key) {
            var value = json.get(key);
            if (value == null) {
                return null;
            }
            if (value instanceof JsonObject object) {
                return object;
            }
            problem(path + "." + key, "must be an object", "Write " + key + " as an object");
            return null;
        }

        private List<String> strings(JsonObject json, String path, String key) {
            var value = json.get(key);
            if (value == null) {
                return List.of();
            }
            if (value instanceof JsonArray array
                    && array.asList()
                            .stream()
                            .allMatch(element -> element instanceof JsonPrimitive p && p.isString())) {
                return array.asList().stream().map(JsonElement::getAsString).toList();
            }
            problem(path + "." + key, "must be a list of strings", "Write " + key + " as a list of strings");
            return List.of();
        }

    }

    private record Header(int access, String superName, String[] interfaces) { }

}
