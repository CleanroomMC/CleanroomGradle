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

import com.cleanroommc.gradle.api.deobf.AccessTransformHandler;
import com.cleanroommc.gradle.api.deobf.DeobfAttributes;
import com.cleanroommc.gradle.api.deobf.DeobfHandler;
import com.cleanroommc.gradle.api.ext.JijExtension;
import com.cleanroommc.gradle.api.util.CleanroomProblems;
import com.cleanroommc.gradle.api.util.Configurations;
import com.cleanroommc.gradle.api.util.IO;
import com.cleanroommc.gradle.api.util.ModJar;
import com.cleanroommc.gradle.api.util.dist.ResolvedLibraries;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.gradle.api.GradleException;
import org.gradle.api.InvalidUserDataException;
import org.gradle.api.NamedDomainObjectProvider;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.ExternalModuleDependency;
import org.gradle.api.artifacts.FileCollectionDependency;
import org.gradle.api.artifacts.ModuleDependency;
import org.gradle.api.artifacts.VersionConstraint;
import org.gradle.api.artifacts.component.ComponentIdentifier;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.component.ModuleComponentSelector;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.artifacts.result.ResolvedArtifactResult;
import org.gradle.api.artifacts.result.ResolvedComponentResult;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;
import org.gradle.api.attributes.Attribute;
import org.gradle.api.attributes.AttributeContainer;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.RegularFile;
import org.gradle.api.logging.Logging;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.problems.ProblemId;
import org.gradle.api.problems.Problems;
import org.gradle.api.provider.Provider;
import org.gradle.api.publish.PublishingExtension;
import org.gradle.api.publish.maven.MavenPublication;
import org.gradle.api.services.BuildService;
import org.gradle.api.services.BuildServiceParameters;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.SourceSet;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import net.minecraftforge.srgutils.IMappingFile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.attribute.FileTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;
import javax.inject.Inject;

/**
 * Nests the libraries declared on {@code jij}, with their runtime graph, into {@code reobfJar} output for Bedrock.
 * <p>
 * Each jar is stored byte-identical at {@code META-INF/jij/<group>/<name>-<version>[-<classifier>].jar}, or at
 * {@code META-INF/jij/<mod id>-<version>.jar} for a Cleanroom library without coordinates. A {@code .meta} manifest
 * beside it holds {@code Maven-Artifact}, {@code Version-Range}, {@code Required-By} and {@code SHA-256}.
 * <p>
 * Only libraries nest. Mods, Forge mods, coremods, tweakers and libraries Cleanroom ships fail the build when
 * declared and are skipped when reached transitively. Runs hand the same jars to Bedrock through
 * {@value #DEV_LIST_PROPERTY}, as nested sources of the mod.
 */
public final class JarInJar {

    public static final String CONFIGURATION = "jij";
    public static final String CLASSPATH_CONFIGURATION = "jijClasspath";
    public static final String DEV_LIST_PROPERTY = "cleanroom.bedrock.jij";
    public static final String DEOBF_NESTED_SUFFIX = ".jij";

    public static final String ROOT = "META-INF/jij/";
    public static final String METADATA = ".meta";
    static final String MAVEN_ARTIFACT = "Maven-Artifact";
    static final String VERSION_RANGE = "Version-Range";
    static final String REQUIRED_BY = "Required-By";
    static final String SHA_256 = "SHA-256";
    public static final long CONSTANT_TIME = new GregorianCalendar(1980, Calendar.FEBRUARY, 1, 0, 0,
            0).getTimeInMillis();

    private static final Pattern KEY_PART = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.+-]*");
    private static final List<String> GAME_PACKAGES = List.of("net/minecraft/", "net/minecraftforge/",
            "com/cleanroommc/");
    private static final String FORGE_MOD = "Lnet/minecraftforge/fml/common/Mod;";
    private static final String SHADOW_FIX = "Shade it with Shadow and relocate its packages if the mod needs a "
            + "version Cleanroom does not ship.";

    private static final List<String> QUALIFIERS = List.of("alpha", "beta", "milestone", "rc", "snapshot", "", "sp");
    private static final Pattern VERSION_TOKEN = Pattern.compile("\\d+|[A-Za-z]+");

    public final NamedDomainObjectProvider<Configuration> classpath;
    private final Planner planner;
    private final Provider<Reports> reports;
    private final NamedDomainObjectProvider<Configuration> runtime;
    private final Provider<Boolean> enabled;

    public JarInJar(Project project, JijExtension extension, Provider<ResolvedComponentResult> userdevGraph) {
        this(project, extension, userdevGraph, project.provider(() -> true));
    }

    public JarInJar(Project project, JijExtension extension, Provider<ResolvedComponentResult> userdevGraph,
            Provider<Boolean> enabled) {
        this.enabled = enabled;
        var configurations = project.getConfigurations();
        var jij = configurations.named(CONFIGURATION);
        var runtime = configurations.named(JavaPlugin.RUNTIME_CLASSPATH_CONFIGURATION_NAME);
        var handler = project.getDependencies().getExtensions().getByType(DeobfHandler.class);
        var accessTransform = project.getDependencies().getExtensions().getByType(AccessTransformHandler.class);
        this.reports = project.getGradle().getSharedServices().registerIfAbsent("cleanroomJarInJar", Reports.class);
        var problems = this.reports;
        this.runtime = runtime;

        // Declarable as well as resolvable, since jij's dependencies are copied in
        this.classpath = Configurations.resolvable(project, CLASSPATH_CONFIGURATION,
                "The jij libraries and their runtime graph, as nested into reobfJar output.");
        this.classpath.configure(configuration -> {
            configuration.shouldResolveConsistentlyWith(runtime.get());
            var source = runtime.get().getAttributes();
            for (var key : source.keySet()) {
                copyAttribute(project, source, configuration.getAttributes(), key);
            }
            configuration.getAttributes().attribute(UserdevAttributes.MAPPINGS, UserdevAttributes.SRG);
            // Inherited dependencies cannot be rewritten, so jij's are copied with deobf(...) and accessTransform(...)
            // undone
            configuration.withDependencies(dependencies -> {
                for (var dependency : jij.get().getAllDependencies()) {
                    if (dependency instanceof FileCollectionDependency && handler.isDeobfuscated(dependency)) {
                        var message = "jij deobf(files(...)) cannot be nested, because the SRG-named files are "
                                + "replaced by their renamed copies before Jar-in-Jar sees them.";
                        throw CleanroomProblems.throwing(problems.get().getProblems(),
                                new InvalidUserDataException(message), CleanroomProblems.JIJ_DEOBF_FILES, message,
                                "Declare the SRG-named file as jij files(...), and add implementation "
                                        + "deobf(files(...)) " + "for compilation.");
                    }
                    if (dependency instanceof FileCollectionDependency
                            && accessTransform.isAccessTransformed(dependency)) {
                        var message = "jij accessTransform(files(...)) cannot be nested, because the files are "
                                + "replaced by their access transformed copies before Jar-in-Jar sees them.";
                        throw CleanroomProblems.throwing(problems.get().getProblems(),
                                new InvalidUserDataException(message), CleanroomProblems.JIJ_ACCESS_TRANSFORMED_FILES,
                                message,
                                "Declare the file as jij files(...), and add implementation "
                                        + "accessTransform(files(...)) for compilation.");
                    }
                    if (dependency instanceof ExternalModuleDependency module) {
                        var copy = module.copy();
                        if (handler.isDeobfuscated(module)) {
                            copy.attributes(attributes -> attributes.attribute(DeobfAttributes.DEOBFUSCATED,
                                    DeobfAttributes.NONE));
                        }
                        if (accessTransform.isAccessTransformed(module)) {
                            copy.attributes(attributes -> attributes.attribute(DeobfAttributes.ACCESS_TRANSFORMED,
                                    false));
                        }
                        dependencies.add(copy);
                    } else if (dependency instanceof ModuleDependency module) {
                        dependencies.add(module.copy());
                    } else {
                        dependencies.add(dependency);
                    }
                }
            });
        });

        var resolved = this.classpath.flatMap(value -> value.getIncoming().getArtifacts().getResolvedArtifacts());
        var root = this.classpath.flatMap(value -> value.getIncoming().getResolutionResult().getRootComponent());
        var gameModules = ResolvedLibraries.modules(userdevGraph);
        var name = project.getName();
        var requester = project.provider(() -> String.valueOf(project.getGroup()))
                .map(group -> group.isBlank() ? name : group + ":" + name);
        this.planner = new Planner(resolved, root, gameModules, extension.getFileIdentities(),
                extension.getAcknowledgedAgents(), extension.getAcknowledgedSystemLoaders(), requester, project.files(),
                this.reports);

        publishOptional(project, jij);
    }

    /**
     * Registers the declaration-only {@code jij} configuration, which {@code implementation} extends.
     *
     * @param project a project with the {@code java} plugin
     */
    public static void register(Project project) {
        var jij = project.getConfigurations()
                .dependencyScope(CONFIGURATION,
                        configuration -> configuration.setDescription("Libraries nested into reobfJar output, along "
                                        + "with their runtime dependencies."));
        project.getConfigurations()
                .named(JavaPlugin.IMPLEMENTATION_CONFIGURATION_NAME)
                .configure(implementation -> implementation.extendsFrom(jij.get()));
    }

    public static void rejectOutsideUserdev(Project project, Problems problems) {
        var jij = project.getConfigurations().findByName(CONFIGURATION);
        if (jij == null || jij.getDependencies().isEmpty()) {
            return;
        }
        var message = "jij dependencies are only nested in userdev mode. Loader mode ships libraries through the "
                + "version JSON.";
        throw CleanroomProblems.throwing(problems, new InvalidUserDataException(message),
                CleanroomProblems.JIJ_OUTSIDE_USERDEV, message,
                "Declare a Cleanroom userdev dependency, or move the jij dependencies to implementation.");
    }

    /**
     * Pins every module of the userdev graph to the version Cleanroom ships, so dev never runs a library version
     * production does not have.
     *
     * @param project       the project that owns {@code configuration}
     * @param configuration a classpath to pin
     * @param graph         the userdev module's resolved graph
     */
    public static void pin(Project project, Configuration configuration, Provider<ResolvedComponentResult> graph) {
        var constraints = project.getDependencies().getConstraints();
        configuration.getDependencyConstraints().addAllLater(ResolvedLibraries.modules(graph)
                        .map(modules -> modules.stream().map(module -> {
                            var parts = module.split(":");
                            return constraints.create(parts[0] + ":" + parts[1],
                                    constraint -> constraint.version(version -> version.strictly(parts[2])));
                        }).toList()));
    }

    public static boolean referencesGame(File jar) {
        return scan(jar, null).gameDependent();
    }

    static String describe(ResolvedComponentResult root) {
        var text = new StringBuilder();
        var queue = new ArrayDeque<ResolvedComponentResult>(List.of(root));
        var seen = new HashSet<ComponentIdentifier>();
        while (!queue.isEmpty()) {
            var component = queue.poll();
            if (!seen.add(component.getId())) {
                continue;
            }
            text.append(component.getId().getDisplayName()).append('\n');
            for (var dependency : component.getDependencies()) {
                text.append('\t')
                        .append(dependency.isConstraint() ? "constraint " : "")
                        .append(dependency.getRequested().getDisplayName());
                if (dependency instanceof ResolvedDependencyResult resolved) {
                    text.append(" -> ").append(resolved.getSelected().getId().getDisplayName());
                    queue.add(resolved.getSelected());
                }
                text.append('\n');
            }
        }
        return text.toString();
    }

    static Plan plan(ResolvedComponentResult root, Collection<ResolvedArtifactResult> artifacts, Settings settings,
            Reporter reporter) {
        var byComponent = new LinkedHashMap<ComponentIdentifier, List<ResolvedArtifactResult>>();
        for (var artifact : artifacts) {
            byComponent.computeIfAbsent(artifact.getId().getComponentIdentifier(), _ -> new ArrayList<>())
                    .add(artifact);
        }
        var warnings = new ArrayList<Warning>();
        var candidates = new ArrayList<Candidate>();
        var nested = new HashSet<ComponentIdentifier>();
        var leaves = new LinkedHashMap<ResolvedComponentResult, Scan>();
        var direct = new HashSet<ComponentIdentifier>();
        var queue = new ArrayDeque<ResolvedComponentResult>();
        for (var dependency : root.getDependencies()) {
            if (dependency instanceof ResolvedDependencyResult resolved && !resolved.isConstraint()) {
                direct.add(resolved.getSelected().getId());
                queue.add(resolved.getSelected());
            }
        }
        var seen = new HashSet<ComponentIdentifier>();
        while (!queue.isEmpty()) {
            var component = queue.poll();
            if (!seen.add(component.getId())) {
                continue;
            }
            var isDirect = direct.contains(component.getId());
            var version = component.getModuleVersion();
            if (component.getId() instanceof ModuleComponentIdentifier module) {
                var shipped = settings.gameModules().get(module.getModuleIdentifier().toString());
                if (shipped != null) {
                    gameLibrary(component, shipped, isDirect, root, nested, reporter, warnings);
                    continue;
                }
            }
            var descend = true;
            for (var artifact : byComponent.getOrDefault(component.getId(), List.of())) {
                var file = artifact.getFile();
                var name = component.getId().getDisplayName();
                notJar(file, name, reporter);
                var scan = scan(file, settings.mcpToSrg());
                if (!admitKind(scan, name, isDirect, reporter, warnings)) {
                    descend = false;
                    continue;
                }
                Identity identity;
                if (component.getId() instanceof ModuleComponentIdentifier module) {
                    var coordinate = ResolvedLibraries.coordinate(module, file);
                    identity = new Identity(module.getGroup(), module.getModule(), coordinate.classifier(),
                            module.getVersion(), null);
                } else {
                    if (version == null || "unspecified".equals(version.getVersion())) {
                        throw reporter.fail(CleanroomProblems.JIJ_IDENTITY,
                                name + " has version 'unspecified', so it cannot be "
                                        + "told apart from another version of itself at runtime.",
                                "Set version in that project's buildscript or gradle.properties.");
                    }
                    identity = new Identity(version.getGroup(), version.getName(), null, version.getVersion(), null);
                }
                validate(identity, name, reporter);
                admitContents(scan, identity, name, settings, reporter, warnings);
                candidates.add(new Candidate(component, artifact, scan, identity, isDirect));
                nested.add(component.getId());
                if (scan.leaf()) {
                    descend = false;
                    leaves.put(component, scan);
                }
            }
            if (descend) {
                for (var dependency : component.getDependencies()) {
                    if (dependency instanceof ResolvedDependencyResult resolved && !resolved.isConstraint()) {
                        queue.add(resolved.getSelected());
                    }
                }
            }
        }
        leaves.forEach((leaf, scan) -> unnested(leaf, scan, seen, settings, warnings));
        // Files carry no component of the graph, and are always declared directly
        for (var entry : byComponent.entrySet()) {
            if (entry.getKey() instanceof ModuleComponentIdentifier
                    || entry.getKey() instanceof ProjectComponentIdentifier) {
                continue;
            }
            for (var artifact : entry.getValue()) {
                var file = artifact.getFile();
                var name = file.getName();
                notJar(file, name, reporter);
                var scan = scan(file, settings.mcpToSrg());
                admitKind(scan, name, true, reporter, warnings);
                var identity = fileIdentity(file, scan, settings, reporter);
                validate(identity, name, reporter);
                admitContents(scan, identity, name, settings, reporter, warnings);
                candidates.add(new Candidate(null, artifact, scan, identity, true));
            }
        }

        var byPath = new TreeMap<String, Entry>();
        var byKey = new HashMap<String, String>();
        for (var candidate : candidates) {
            var identity = candidate.identity();
            var path = identity.path();
            var previous = byKey.put(identity.key(), candidate.artifact().getFile().getName());
            if (previous != null || byPath.containsKey(path)) {
                throw reporter.fail(CleanroomProblems.JIJ_CLASH,
                        candidate.artifact().getFile().getName() + " and "
                                + (previous != null ? previous : byPath.get(path).file().getName()) + " both nest as "
                                + identity.key() + " at " + path + ".",
                        "Exclude one of them from jij, or give the file its own coordinates through "
                                + "cleanroom.jij.file.");
            }
            var metadata = metadata(identity.maven() ? identity.artifact() : null, range(candidate, identity, root,
                            nested, reporter),
                    requesters(candidate, root, nested, settings.requester()),
                    IO.sha256Hex(candidate.artifact().getFile().toPath()));
            byPath.put(path, new Entry(path, candidate.artifact().getFile(),
                            candidate.component() == null ? null : candidate.component().getId(), candidate.scan(),
                            metadata));
        }
        var entries = List.copyOf(byPath.values());
        overlaps(entries, warnings);
        return new Plan(entries, warnings);
    }

    static String range(VersionConstraint constraint) {
        var strict = constraint.getStrictVersion();
        if (!strict.isEmpty()) {
            return isRange(strict) ? normalize(strict) : single(strict, true);
        }
        var required = constraint.getRequiredVersion();
        if (!required.isEmpty()) {
            return isRange(required) ? normalize(required) : single(required, false);
        }
        var preferred = constraint.getPreferredVersion();
        return preferred.isEmpty() ? null : "[" + preferred + ",)";
    }

    static String intersect(List<String> ranges) {
        List<Bound> current = null;
        for (var range : ranges) {
            var next = parseIntervals(range);
            if (next == null) {
                return range;
            }
            if (current == null) {
                current = next;
                continue;
            }
            var merged = new ArrayList<Bound>();
            for (var left : current) {
                for (var right : next) {
                    var overlap = left.intersect(right);
                    if (overlap != null) {
                        merged.add(overlap);
                    }
                }
            }
            if (merged.isEmpty()) {
                return null;
            }
            current = merged;
        }
        if (current == null) {
            return null;
        }
        return current.stream().map(Bound::toString).collect(Collectors.joining(","));
    }

    private static List<Bound> parseIntervals(String range) {
        if (range == null || range.isEmpty()) {
            return null;
        }
        var single = Bound.parse(range);
        if (single != null) {
            return List.of(single);
        }
        var intervals = new ArrayList<Bound>();
        int start = 0;
        while (start < range.length()) {
            int close = -1;
            for (int i = start + 1; i < range.length(); i++) {
                char c = range.charAt(i);
                if (c == ']' || c == ')') {
                    close = i;
                    break;
                }
            }
            if (close < 0) {
                return null;
            }
            var bound = Bound.parse(range.substring(start, close + 1));
            if (bound == null) {
                return null;
            }
            intervals.add(bound);
            start = close + 1;
            if (start < range.length()) {
                if (range.charAt(start) != ',') {
                    return null;
                }
                start++;
            }
        }
        return intervals.isEmpty() ? null : intervals;
    }

    private static boolean containsVersion(String range, String version) {
        var intervals = parseIntervals(range);
        return intervals == null || intervals.stream().anyMatch(bound -> bound.contains(version));
    }

    static int compareVersions(String a, String b) {
        var left = tokens(a);
        var right = tokens(b);
        for (var i = 0; i < Math.max(left.size(), right.size()); i++) {
            var x = i < left.size() ? left.get(i) : "";
            var y = i < right.size() ? right.get(i) : "";
            var leftNumber = !x.isEmpty() && Character.isDigit(x.charAt(0));
            var rightNumber = !y.isEmpty() && Character.isDigit(y.charAt(0));
            int order;
            if (leftNumber && rightNumber) {
                order = new BigInteger(x).compareTo(new BigInteger(y));
            } else if (leftNumber) {
                // A number outranks any qualifier, and a missing part counts as zero
                order = y.isEmpty() ? new BigInteger(x).signum() : 1;
            } else if (rightNumber) {
                order = x.isEmpty() ? -new BigInteger(y).signum() : -1;
            } else {
                order = Integer.compare(qualifierRank(x), qualifierRank(y));
                if (order == 0) {
                    order = x.compareToIgnoreCase(y);
                }
            }
            if (order != 0) {
                return order;
            }
        }
        return 0;
    }

    static Manifest metadata(String mavenArtifact, String range, Collection<String> requiredBy, String sha256) {
        var manifest = new Manifest();
        var attributes = manifest.getMainAttributes();
        attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        if (mavenArtifact != null) {
            attributes.putValue(MAVEN_ARTIFACT, mavenArtifact);
        }
        attributes.putValue(VERSION_RANGE, range);
        attributes.putValue(REQUIRED_BY, String.join(" ", requiredBy));
        attributes.putValue(SHA_256, sha256);
        return manifest;
    }

    static String manifestText(Manifest manifest) {
        var buffer = new ByteArrayOutputStream();
        try {
            manifest.write(buffer);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }

    static Scan scan(File file, IMappingFile mcpToSrg) {
        JsonObject modJson = null;
        var mcmodInfo = false;
        var nestsJars = false;
        var nestedKeys = new TreeSet<String>();
        var manifest = new Manifest();
        var classes = new TreeSet<String>();
        var facts = new ClassFacts(mcpToSrg);
        try (var zip = new ZipFile(file)) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                var name = entry.getName();
                if (name.equals("mod.json")) {
                    try (var reader = new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8)) {
                        modJson = JsonParser.parseReader(reader).getAsJsonObject();
                    }
                } else if (name.equals("mcmod.info")) {
                    mcmodInfo = true;
                } else if (name.equals("META-INF/MANIFEST.MF")) {
                    try (var input = zip.getInputStream(entry)) {
                        manifest = new Manifest(input);
                    }
                } else if (name.startsWith(ROOT) && name.endsWith(".jar")) {
                    nestsJars = true;
                } else if (name.startsWith(ROOT) && name.endsWith(".jar" + METADATA)) {
                    try (var input = zip.getInputStream(entry)) {
                        var artifact = new Manifest(input).getMainAttributes().getValue(MAVEN_ARTIFACT);
                        var parts = artifact == null ? new String[0] : artifact.split(":");
                        if (parts.length >= 2) {
                            nestedKeys.add(parts[0] + ":" + parts[1]);
                        }
                    }
                } else if (name.endsWith(".class")
                        && !name.startsWith("META-INF/")
                        && !name.endsWith("module-info.class")) {
                    classes.add(name);
                    try (var input = zip.getInputStream(entry)) {
                        facts.read(input.readAllBytes());
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            throw new GradleException("Failed to read " + file + " for Jar-in-Jar", e);
        }
        var main = manifest.getMainAttributes();
        if (main.getValue("ContainedDeps") != null) {
            nestsJars = true;
        }
        Kind kind;
        if (main.getValue("FMLCorePlugin") != null || main.getValue("TweakClass") != null) {
            kind = Kind.COREMOD;
        } else if (mcmodInfo || facts.forgeMod) {
            kind = Kind.FORGE_MOD;
        } else if (modJson != null) {
            var declared = string(modJson, "kind");
            kind = "library".equals(declared) || "api".equals(declared) ? Kind.CLEANROOM_LIBRARY : Kind.CLEANROOM_MOD;
        } else {
            kind = Kind.LIBRARY;
        }
        var side = modJson == null ? null : string(modJson, "side");
        if (side == null) {
            side = main.getValue("ModSide");
        }
        var agent = main.getValue("Premain-Class") != null
                || main.getValue("Agent-Class") != null
                || main.getValue("Launcher-Agent-Class") != null;
        return new Scan(kind, modJson == null ? null : string(modJson, "id"), modJson == null
                        ? null
                        : string(modJson, "version"),
                main.getValue(MAVEN_ARTIFACT), side, agent, facts.systemLoader, facts.gameDependent, nestsJars,
                nestedKeys, facts.mcpNamed, classes);
    }

    static void nest(File outer, Plan plan, Problems problems) {
        report(plan.warnings(), problems);
        if (plan.entries().isEmpty()) {
            return;
        }
        var reporter = reporter(problems);
        var own = scan(outer, null);
        for (var entry : plan.entries()) {
            var shaded = entry.scan().classes().stream().filter(own.classes()::contains).findFirst();
            if (shaded.isPresent()) {
                throw reporter.fail(CleanroomProblems.JIJ_SHADED,
                        outer.getName() + " already holds " + shaded.get() + " from " + entry.file().getName()
                                + ", which is also nested at " + entry.path() + ".",
                        "Either nest it or shade it. Relocate the shaded copy with Shadow, or remove it from jij.");
            }
            var side = entry.scan().side();
            if (side != null && own.side() != null && opposite(side, own.side())) {
                report(List.of(new Warning(CleanroomProblems.JIJ_SIDE,
                                entry.path() + " is for the " + side.toLowerCase(Locale.ROOT) + " side, but "
                                        + outer.getName() + " is for the " + own.side().toLowerCase(Locale.ROOT)
                                        + " side.",
                                "Remove it from jij, or check the side its mod.json or ModSide declares.")),
                        problems);
            }
        }
        var time = FileTime.fromMillis(CONSTANT_TIME);
        var names = new TreeMap<String, byte[]>();
        try {
            for (var entry : plan.entries()) {
                names.put(entry.path(), Files.readAllBytes(entry.file().toPath()));
                names.put(entry.path() + METADATA, manifestText(entry.metadata()).getBytes(StandardCharsets.UTF_8));
                for (var slash = entry.path().indexOf('/', ROOT.length() - 1);
                        slash > 0;
                        slash = entry.path().indexOf('/', slash + 1)) {
                    names.putIfAbsent(entry.path().substring(0, slash + 1), null);
                }
            }
            try (var archive = FileSystems.newFileSystem(outer.toPath(), Map.of("compressionMethod", "STORED"))) {
                for (var named : names.entrySet()) {
                    var path = archive.getPath(named.getKey());
                    if (named.getValue() == null) {
                        Files.createDirectories(path);
                    } else {
                        Files.write(path, named.getValue());
                    }
                    Files.setLastModifiedTime(path, time);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to nest jars into " + outer, e);
        }
    }

    static void writeDevList(File list, Plan plan, Set<ResolvedArtifactResult> runtime, File parent,
            FileCollection runClasspath) {
        var runtimeFiles = runtime.stream().collect(Collectors.groupingBy(artifact -> artifact.getId()
                        .getComponentIdentifier(),
                Collectors.filtering(
                        // DeobfuscateJar's extracted nested jars, which the second loop lists under their mod
                        artifact -> !artifact.getFile().getPath().contains(DEOBF_NESTED_SUFFIX + File.separator),
                        Collectors.mapping(ResolvedArtifactResult::getFile, Collectors.toList()))));
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        for (var entry : plan.entries()) {
            var dev = entry.file();
            var candidates = entry.component() == null ? null : runtimeFiles.get(entry.component());
            if (candidates != null && !candidates.contains(dev) && candidates.size() == 1) {
                dev = candidates.getFirst();
            }
            manifest.getEntries().put(dev.getAbsolutePath(), section(parent, entry.metadata()));
        }
        for (var file : runClasspath) {
            var path = file.getAbsolutePath();
            var marker = path.indexOf(DEOBF_NESTED_SUFFIX + File.separator);
            var metadata = new File(path + METADATA);
            if (marker < 0 || !metadata.isFile()) {
                continue;
            }
            try (var input = Files.newInputStream(metadata.toPath())) {
                manifest.getEntries()
                        .put(path, section(new File(path.substring(0, marker) + ".jar"), new Manifest(input)));
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to read " + metadata, e);
            }
        }
        try {
            Files.createDirectories(list.toPath().getParent());
            Files.writeString(list.toPath(), manifestText(manifest));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write " + list, e);
        }
    }

    private static void gameLibrary(ResolvedComponentResult component, String shipped, boolean direct,
            ResolvedComponentResult root, Set<ComponentIdentifier> nested, Reporter reporter, List<Warning> warnings) {
        var module = component.getModuleVersion();
        var name = module.getGroup() + ":" + module.getName();
        if (direct) {
            throw reporter.fail(CleanroomProblems.JIJ_GAME_LIBRARY,
                    name + " ships with Cleanroom at " + shipped + ", and the game copy always wins over a nested one.",
                    "Remove it from jij. " + SHADOW_FIX);
        }
        for (var dependent : component.getDependents()) {
            if (dependent.isConstraint()
                    || !requests(dependent, root, nested)
                    || !(dependent.getRequested() instanceof ModuleComponentSelector selector)) {
                continue;
            }
            var bound = Bound.parse(range(selector.getVersionConstraint()));
            if (bound != null && bound.lower() != null && compareVersions(bound.lower(), shipped) > 0) {
                warnings.add(new Warning(CleanroomProblems.JIJ_GAME_LIBRARY,
                        dependent.getFrom().getId().getDisplayName() + " wants " + name + " "
                                + selector.getVersionConstraint().getDisplayName() + ", but Cleanroom ships " + shipped
                                + " and it runs against that.",
                        SHADOW_FIX));
            }
        }
    }

    private static void unnested(ResolvedComponentResult leaf, Scan scan, Set<ComponentIdentifier> seen,
            Settings settings, List<Warning> warnings) {
        for (var dependency : leaf.getDependencies()) {
            if (!(dependency instanceof ResolvedDependencyResult resolved) || resolved.isConstraint()) {
                continue;
            }
            var selected = resolved.getSelected();
            var module = selected.getModuleVersion();
            var key = module == null ? null : module.getGroup() + ":" + module.getName();
            if (seen.contains(selected.getId())
                    || key != null && (settings.gameModules().containsKey(key) || scan.nestedKeys().contains(key))) {
                continue;
            }
            var name = leaf.getId().getDisplayName();
            warnings.add(new Warning(CleanroomProblems.JIJ_UNNESTED,
                    name + " depends on " + selected.getId().getDisplayName()
                            + ", which is not nested. Jar-in-Jar does " + "not follow the dependencies of " + name
                            + ", because it "
                            + (scan.nestsJars()
                                    ? "nests jars of its own."
                                    : "references Minecraft, Forge or Cleanroom."),
                    "Add it to jij if " + name + " needs it at runtime, or exclude it from that dependency."));
        }
    }

    private static boolean requests(ResolvedDependencyResult dependent, ResolvedComponentResult root,
            Set<ComponentIdentifier> nested) {
        var from = dependent.getFrom().getId();
        return from.equals(root.getId()) || nested.contains(from);
    }

    private static void notJar(File file, String name, Reporter reporter) {
        if (!file.getName().endsWith(".jar")) {
            throw reporter.fail(CleanroomProblems.JIJ_NOT_JAR,
                    name + " resolved to " + file.getName() + ", which is not a jar.",
                    "Only jars can be nested. Remove it from jij, or exclude it from the dependency that brings it.");
        }
    }

    private static boolean admitKind(Scan scan, String name, boolean direct, Reporter reporter,
            List<Warning> warnings) {
        if (scan.kind() == Kind.LIBRARY || scan.kind() == Kind.CLEANROOM_LIBRARY) {
            return true;
        }
        if (direct) {
            throw reporter.fail(CleanroomProblems.JIJ_NOT_LIBRARY,
                    name + " is " + scan.kind().description + ", and Jar-in-Jar only carries libraries.",
                    "Declare it on compileOnly or runtimeOnly instead, and add a requires relation for it in mod.json "
                            + "so the player installs it on their own.");
        }
        warnings.add(new Warning(CleanroomProblems.JIJ_NOT_LIBRARY,
                name + " is " + scan.kind().description + ", so it and its dependencies are not nested.",
                "Add a requires relation for it in mod.json so the player installs it on their own."));
        return false;
    }

    private static void admitContents(Scan scan, Identity identity, String name, Settings settings, Reporter reporter,
            List<Warning> warnings) {
        if (scan.agent() && !settings.agents().contains(identity.module())) {
            throw reporter.fail(CleanroomProblems.JIJ_AGENT,
                    name + " is a Java agent. Nested jars load in the game class loader and are never attached.",
                    "Add cleanroom.jij { acknowledgeAgent '" + identity.module() + "' } if it works without being "
                            + "attached, or remove it from jij.");
        }
        if (scan.systemLoader() && !settings.systemLoaders().contains(identity.module())) {
            warnings.add(new Warning(CleanroomProblems.JIJ_SYSTEM_LOADER,
                    name + " calls ClassLoader.getSystemClassLoader, which cannot see nested jars or the game.",
                    "Check it falls back to another loader, then add cleanroom.jij { acknowledgeSystemLoader '"
                            + identity.module() + "' }."));
        }
        if (scan.mcpNamed()) {
            throw reporter.fail(CleanroomProblems.JIJ_MCP_NAMED,
                    name + " references Minecraft by MCP names, which do not exist at runtime.",
                    "Nest its SRG-named jar. Use jij deobf(...) for a module published SRG-named, or apply "
                            + "CleanroomGradle in userdev mode to the project that builds it.");
        }
    }

    private static Identity fileIdentity(File file, Scan scan, Settings settings, Reporter reporter) {
        var declared = settings.fileIdentities().get(file.getAbsolutePath());
        var coordinates = declared != null ? declared : scan.mavenArtifact();
        if (coordinates != null) {
            var parts = coordinates.trim().split(":", -1);
            if (parts.length == 3 || parts.length == 4) {
                return new Identity(parts[0], parts[1], parts.length == 4 ? parts[3] : null, parts[2], null);
            }
            throw reporter.fail(CleanroomProblems.JIJ_IDENTITY,
                    file.getName() + " names itself '" + coordinates
                            + "', which is not group:name:version[:classifier].",
                    "Give it coordinates through cleanroom.jij.file('" + file.getName() + "', 'group:name:version').");
        }
        if (scan.kind() == Kind.CLEANROOM_LIBRARY && scan.modId() != null && present(scan.modVersion())) {
            return new Identity(null, null, null, scan.modVersion(), scan.modId());
        }
        throw reporter.fail(CleanroomProblems.JIJ_IDENTITY,
                file.getName() + " has no identity. It has no Maven-Artifact in its manifest, and no mod.json id.",
                "Declare it as jij cleanroom.jij.file('" + file.getName() + "', 'group:name:version').");
    }

    private static void validate(Identity identity, String name, Reporter reporter) {
        var valid = present(identity.version())
                && KEY_PART.matcher(identity.version()).matches()
                && (identity.maven()
                        ? identity.group() != null
                                && KEY_PART.matcher(identity.group()).matches()
                                && KEY_PART.matcher(identity.name()).matches()
                                && (identity.classifier() == null || KEY_PART.matcher(identity.classifier()).matches())
                        : ModJar.ID.matcher(identity.modId()).matches());
        if (!valid) {
            throw reporter.fail(CleanroomProblems.JIJ_IDENTITY,
                    name + " nests as '"
                            + (identity.maven() ? identity.artifact() : identity.modId() + " " + identity.version())
                            + "', which is not a valid identity.",
                    "Group, name, version and classifier may only hold letters, digits, '_', '.', '+' and '-'. "
                            + "A mod id matches [a-z][a-z0-9_]{1,63}.");
        }
    }

    private static boolean present(String version) {
        return version != null && !version.isBlank() && !version.contains("${");
    }

    private static List<String> requesters(Candidate candidate, ResolvedComponentResult root,
            Set<ComponentIdentifier> nested, String outer) {
        if (candidate.component() == null) {
            return List.of(outer);
        }
        var names = new TreeSet<String>();
        for (var dependent : candidate.component().getDependents()) {
            if (dependent.isConstraint() || !requests(dependent, root, nested)) {
                continue;
            }
            var from = dependent.getFrom();
            names.add(from.getId().equals(root.getId())
                            ? outer
                            : from.getModuleVersion().getGroup() + ":" + from.getModuleVersion().getName());
        }
        return List.copyOf(names);
    }

    private static String range(Candidate candidate, Identity identity, ResolvedComponentResult root,
            Set<ComponentIdentifier> nested, Reporter reporter) {
        var floor = "[" + identity.version() + ",)";
        if (candidate.component() == null) {
            return floor;
        }
        var ranges = new ArrayList<String>();
        var asked = new TreeSet<String>();
        for (var dependent : candidate.component().getDependents()) {
            if (!dependent.isConstraint()
                    && requests(dependent, root, nested)
                    && dependent.getRequested() instanceof ModuleComponentSelector selector) {
                var range = range(selector.getVersionConstraint());
                if (range != null) {
                    ranges.add(range);
                    asked.add(dependent.getFrom().getId().getDisplayName() + " asks for " + range);
                }
            }
        }
        if (ranges.isEmpty()) {
            return floor;
        }
        var intersected = intersect(ranges);
        if (intersected == null || !containsVersion(intersected, identity.version())) {
            throw reporter.fail(CleanroomProblems.JIJ_RANGE,
                    identity.key() + " resolved to " + identity.version() + ", which not every requester accepts, so "
                            + "Bedrock would refuse it at launch. " + String.join(", ", asked) + ".",
                    "Align the versions its requesters ask for, or remove the constraint, platform or forced version "
                            + "that moved it.");
        }
        return intersected;
    }

    private static void overlaps(List<Entry> entries, List<Warning> warnings) {
        var owners = new HashMap<String, Entry>();
        var shared = new LinkedHashMap<String, String>();
        for (var entry : entries) {
            for (var name : entry.scan().classes()) {
                var owner = owners.putIfAbsent(name, entry);
                if (owner != null) {
                    shared.putIfAbsent(owner.path() + " and " + entry.path(), name);
                }
            }
        }
        shared.forEach((pair, example) -> warnings.add(new Warning(CleanroomProblems.JIJ_OVERLAP,
                pair + " hold the same classes, such as " + example + ".",
                "Exclude one of them from jij. Only one copy of each class loads.")));
    }

    private static boolean isRange(String version) {
        return version.startsWith("[") || version.startsWith("(") || version.startsWith("]");
    }

    // Gradle also accepts ]a,b[ for exclusive bounds
    private static String normalize(String range) {
        var value = range.replace(" ", "");
        if (value.startsWith("]")) {
            value = "(" + value.substring(1);
        }
        if (value.endsWith("[")) {
            value = value.substring(0, value.length() - 1) + ")";
        }
        return value;
    }

    private static String single(String version, boolean strict) {
        if (version.equals("+") || version.startsWith("latest.")) {
            return null;
        }
        if (version.endsWith(".+")) {
            var prefix = version.substring(0, version.length() - 2);
            if (prefix.isEmpty()) {
                return null;
            }
            var dot = prefix.lastIndexOf('.');
            var last = prefix.substring(dot + 1);
            if (last.isEmpty() || !last.chars().allMatch(Character::isDigit)) {
                return "[" + prefix + ",)";
            }
            return "[" + prefix + "," + prefix.substring(0, dot + 1) + (Long.parseLong(last) + 1) + ")";
        }
        return strict ? "[" + version + "]" : "[" + version + ",)";
    }

    private static List<String> tokens(String version) {
        var tokens = new ArrayList<String>();
        var matcher = VERSION_TOKEN.matcher(version);
        while (matcher.find()) {
            tokens.add(matcher.group());
        }
        return tokens;
    }

    private static int qualifierRank(String qualifier) {
        var value = switch (qualifier.toLowerCase(Locale.ROOT)) {
            case "a" -> "alpha";
            case "b" -> "beta";
            case "m" -> "milestone";
            case "cr" -> "rc";
            case "ga", "final", "release" -> "";
            default -> qualifier.toLowerCase(Locale.ROOT);
        };
        var rank = QUALIFIERS.indexOf(value);
        // Unknown qualifiers sort after the known pre-releases and before a release
        return rank < 0 ? QUALIFIERS.indexOf("snapshot") : rank;
    }

    private static String string(JsonObject object, String member) {
        var value = object.get(member);
        return value == null || !value.isJsonPrimitive() ? null : value.getAsString();
    }

    private static boolean opposite(String a, String b) {
        var left = a.toLowerCase(Locale.ROOT);
        var right = b.toLowerCase(Locale.ROOT);
        return left.equals("client") && right.equals("server") || left.equals("server") && right.equals("client");
    }

    /** The metadata without its hash, since dev runs MCP-named or renamed bytes in place of the nested ones. */
    private static Attributes section(File parent, Manifest metadata) {
        var section = new Attributes();
        section.putValue("Parent", parent.getAbsolutePath());
        var hash = new Attributes.Name(SHA_256);
        metadata.getMainAttributes().forEach((key, value) -> {
            if (!Attributes.Name.MANIFEST_VERSION.equals(key) && !hash.equals(key)) {
                section.put(key, value);
            }
        });
        return section;
    }

    private static void report(List<Warning> warnings, Problems problems) {
        var logger = Logging.getLogger(JarInJar.class);
        for (var warning : warnings) {
            CleanroomProblems.warning(problems, warning.id(), warning.details(), warning.solution());
            logger.warn("{} {}", warning.details(), warning.solution());
        }
    }

    private static Reporter reporter(Problems problems) {
        return (id, details, solution) -> CleanroomProblems.throwing(problems,
                new GradleException(details + " " + solution), id, details, solution);
    }

    private static void publishOptional(Project project, NamedDomainObjectProvider<Configuration> jij) {
        // Module metadata keeps them as runtime dependencies, so only the POM marks them
        var direct = project.provider(() -> jij.get()
                .getDependencies()
                .stream()
                .filter(ModuleDependency.class::isInstance)
                .map(dependency -> dependency.getGroup() + ":" + dependency.getName())
                .collect(Collectors.toSet()));
        project.getPluginManager().withPlugin("maven-publish",
                _ -> project.getExtensions()
                        .getByType(PublishingExtension.class)
                        .getPublications()
                        .withType(MavenPublication.class)
                        .configureEach(publication -> publication.getPom().withXml(xml -> {
                            var modules = direct.get();
                            var nodes = xml.asElement().getElementsByTagName("dependency");
                            for (var i = 0; i < nodes.getLength(); i++) {
                                var node = (org.w3c.dom.Element) nodes.item(i);
                                var group = node.getElementsByTagName("groupId").item(0).getTextContent();
                                var artifact = node.getElementsByTagName("artifactId").item(0).getTextContent();
                                if (!modules.contains(group + ":" + artifact)) {
                                    continue;
                                }
                                var optional = node.getElementsByTagName("optional");
                                if (optional.getLength() > 0) {
                                    optional.item(0).setTextContent("true");
                                } else {
                                    var element = node.getOwnerDocument().createElement("optional");
                                    element.setTextContent("true");
                                    node.appendChild(element);
                                }
                            }
                        })));
    }

    private static <T> void copyAttribute(Project project, AttributeContainer from, AttributeContainer to,
            Attribute<T> key) {
        to.attributeProvider(key, project.provider(() -> from.getAttribute(key)));
    }

    /**
     * Nests the planned jars into the task's output after it is renamed.
     *
     * @param task     the {@code reobfJar} task
     * @param output   the jar it writes
     * @param mcpToSrg the mappings it renames with, which find MCP-named nested jars
     */
    public void nestInto(Task task, Provider<RegularFile> output, FileCollection mcpToSrg) {
        var planner = this.planner.withMappings(mcpToSrg);
        var enabled = this.enabled;
        var classpath = this.classpath;
        task.usesService(this.reports);
        // With the jars' contents, these decide each entry's path and metadata, so a cache hit cannot restore a stale jar
        task.getInputs()
                .files((Callable<Object>) () -> enabled.get() ? classpath : List.of())
                .withPropertyName("jijClasspath");
        task.getInputs().property("jijEnabled", enabled);
        task.getInputs().property("jijGraph", enabled.map(active -> active ? describe(planner.root.get()) : ""));
        task.getInputs()
                .property("jijFileIdentities", enabled.map(active -> active ? planner.fileIdentities.get() : Map.of()));
        task.getInputs().property("jijRequester", enabled.map(active -> active ? planner.requester.get() : ""));
        task.getInputs()
                .property("jijGameModules", enabled.map(active -> active ? planner.gameModules.get() : List.of()));
        task.doLast("nestJars", _ -> {
            if (enabled.get()) {
                nest(output.get().getAsFile(), planner.plan(), planner.problems());
            }
        });
    }

    /**
     * Has a run write the jars the nest step would nest to {@code listFile}, and hand that to Bedrock, which then
     * treats them as nested sources of {@code sourceSet}.
     *
     * @param task      the run
     * @param sourceSet the source set of the mod being developed
     * @param listFile  where the list is written
     * @param mcpToSrg  the MCP to SRG mappings, which find MCP-named nested jars
     */
    public void listForRun(JavaExec task, Provider<SourceSet> sourceSet, Provider<RegularFile> listFile,
            FileCollection mcpToSrg) {
        var planner = this.planner.withMappings(mcpToSrg);
        // The collection rather than its resolved provider, so transforms still run when the task does
        var runtime = this.runtime.get().getIncoming().getArtifacts();
        var parentCandidates = sourceSet.map(value -> {
            var dirs = new ArrayList<>(value.getOutput().getClassesDirs().getFiles());
            var resources = value.getOutput().getResourcesDir();
            if (resources != null) {
                dirs.add(resources);
            }
            return List.copyOf(dirs);
        });
        var path = listFile.map(file -> file.getAsFile().getAbsolutePath());
        var enabled = this.enabled;
        var classpath = this.classpath;
        task.usesService(this.reports);
        task.dependsOn((Callable<Object>) () -> enabled.get() ? List.of(classpath, mcpToSrg) : List.of());
        task.getJvmArgumentProviders()
                .add(() -> enabled.get() ? List.of("-D" + DEV_LIST_PROPERTY + "=" + path.get()) : List.of());
        task.doFirst("writeJijList", t -> {
            if (!enabled.get()) {
                return;
            }
            var resolved = planner.plan();
            report(resolved.warnings(), planner.problems());
            var candidates = parentCandidates.get();
            var parent = candidates.stream().filter(File::isDirectory).findFirst().orElseGet(candidates::getFirst);
            writeDevList(listFile.get().getAsFile(), resolved, runtime.getArtifacts(), parent,
                    ((JavaExec) t).getClasspath());
        });
    }

    enum Kind {

        LIBRARY("a library"),
        CLEANROOM_LIBRARY("a Cleanroom library"),
        CLEANROOM_MOD("a Cleanroom mod"),
        FORGE_MOD("a Forge mod"),
        COREMOD("a coremod or tweaker");

        final String description;

        Kind(String description) {
            this.description = description;
        }

    }

    interface Reporter {

        RuntimeException fail(ProblemId id, String details, String solution);

    }

    record Settings(Map<String, String> gameModules,
            Map<String, String> fileIdentities,
            Set<String> agents,
            Set<String> systemLoaders,
            String requester,
            IMappingFile mcpToSrg) { }

    private record Planner(Provider<Set<ResolvedArtifactResult>> artifacts,
            Provider<ResolvedComponentResult> root,
            Provider<List<String>> gameModules,
            Provider<Map<String, String>> fileIdentities,
            Provider<Set<String>> agents,
            Provider<Set<String>> systemLoaders,
            Provider<String> requester,
            FileCollection mcpToSrg,
            Provider<Reports> reports) {

        Planner withMappings(FileCollection mappings) {
            return new Planner(this.artifacts, this.root, this.gameModules, this.fileIdentities, this.agents,
                    this.systemLoaders, this.requester, mappings, this.reports);
        }

        Plan plan() {
            var root = this.root.get();
            var artifacts = this.artifacts.get();
            if (artifacts.isEmpty() && root.getDependencies().isEmpty()) {
                return new Plan(List.of(), List.of());
            }
            var games = new HashMap<String, String>();
            for (var module : this.gameModules.get()) {
                var parts = module.split(":");
                games.put(parts[0] + ":" + parts[1], parts[2]);
            }
            var mappings = this.mcpToSrg.getSingleFile();
            try {
                var settings = new Settings(games, this.fileIdentities.get(), this.agents.get(),
                        this.systemLoaders.get(), this.requester.get(), IMappingFile.load(mappings));
                return JarInJar.plan(root, artifacts, settings, reporter(problems()));
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to read " + mappings, e);
            }
        }

        Problems problems() {
            return this.reports.get().getProblems();
        }

    }

    record Warning(ProblemId id, String details, String solution) { }

    record Entry(String path, File file, ComponentIdentifier component, Scan scan, Manifest metadata) { }

    record Plan(List<Entry> entries, List<Warning> warnings) { }

    private record Identity(String group, String name, String classifier, String version, String modId) {

        boolean maven() {
            return this.modId == null;
        }

        String key() {
            return maven()
                    ? this.group + ":" + this.name + (this.classifier == null ? "" : ":" + this.classifier)
                    : this.modId;
        }

        String module() {
            return maven() ? this.group + ":" + this.name : this.modId;
        }

        String path() {
            return maven()
                    ? ROOT + this.group + "/" + this.name + "-" + this.version
                            + (this.classifier == null ? "" : "-" + this.classifier) + ".jar"
                    : ROOT + this.modId + "-" + this.version + ".jar";
        }

        String artifact() {
            return this.group + ":" + this.name + ":" + this.version
                    + (this.classifier == null ? "" : ":" + this.classifier);
        }

    }

    private record Candidate(ResolvedComponentResult component,
            ResolvedArtifactResult artifact,
            Scan scan,
            Identity identity,
            boolean direct) { }

    record Bound(String lower, boolean lowerInclusive, String upper, boolean upperInclusive) {

        static Bound parse(String range) {
            if (range == null || range.length() < 3) {
                return null;
            }
            var open = range.charAt(0);
            var close = range.charAt(range.length() - 1);
            var body = range.substring(1, range.length() - 1);
            var parts = body.split(",", -1);
            if (parts.length == 1 && open == '[' && close == ']') {
                return new Bound(body, true, body, true);
            }
            if (parts.length != 2 || (open != '[' && open != '(') || (close != ']' && close != ')')) {
                return null;
            }
            return new Bound(parts[0].isEmpty() ? null : parts[0], open == '[', parts[1].isEmpty() ? null : parts[1],
                    close == ']');
        }

        @Override
        public String toString() {
            if (this.lower != null && this.lower.equals(this.upper)) {
                return "[" + this.lower + "]";
            }
            return (this.lowerInclusive && this.lower != null ? "[" : "(") + (this.lower == null ? "" : this.lower)
                    + "," + (this.upper == null ? "" : this.upper)
                    + (this.upperInclusive && this.upper != null ? "]" : ")");
        }

        boolean contains(String version) {
            var lowerOrder = this.lower == null ? 1 : compareVersions(version, this.lower);
            var upperOrder = this.upper == null ? -1 : compareVersions(version, this.upper);
            return (lowerOrder > 0 || lowerOrder == 0 && this.lowerInclusive)
                    && (upperOrder < 0 || upperOrder == 0 && this.upperInclusive);
        }

        Bound intersect(Bound other) {
            // A missing bound is open, so the other side's bound always wins
            var lowerOrder = this.lower == null
                    ? -1
                    : other.lower == null ? 1 : compareVersions(this.lower, other.lower);
            var lower = lowerOrder >= 0 ? this.lower : other.lower;
            var lowerInclusive = lowerOrder > 0
                    ? this.lowerInclusive
                    : lowerOrder < 0 ? other.lowerInclusive : this.lowerInclusive && other.lowerInclusive;
            var upperOrder = this.upper == null
                    ? 1
                    : other.upper == null ? -1 : compareVersions(this.upper, other.upper);
            var upper = upperOrder <= 0 ? this.upper : other.upper;
            var upperInclusive = upperOrder < 0
                    ? this.upperInclusive
                    : upperOrder > 0 ? other.upperInclusive : this.upperInclusive && other.upperInclusive;
            if (lower != null && upper != null) {
                var order = compareVersions(lower, upper);
                if (order > 0 || order == 0 && !(lowerInclusive && upperInclusive)) {
                    return null;
                }
            }
            return new Bound(lower, lowerInclusive, upper, upperInclusive);
        }

    }

    record Scan(Kind kind,
            String modId,
            String modVersion,
            String mavenArtifact,
            String side,
            boolean agent,
            boolean systemLoader,
            boolean gameDependent,
            boolean nestsJars,
            Set<String> nestedKeys,
            boolean mcpNamed,
            Set<String> classes) {

        boolean leaf() {
            return this.gameDependent || this.nestsJars;
        }

    }

    private static final class ClassFacts {

        private final IMappingFile mcpToSrg;

        boolean forgeMod;
        boolean systemLoader;
        boolean gameDependent;
        boolean mcpNamed;

        ClassFacts(IMappingFile mcpToSrg) {
            this.mcpToSrg = mcpToSrg;
        }

        void read(byte[] bytes) {
            var reader = new ClassReader(bytes);
            var buffer = new char[reader.getMaxStringLength()];
            // Member references only live in the constant pool, which ASM's visitor does not expose
            for (var i = 1; i < reader.getItemCount(); i++) {
                var offset = reader.getItem(i);
                if (offset == 0) {
                    continue;
                }
                switch (reader.readByte(offset - 1)) {
                    case 7, 16 -> reference(reader.readUTF8(offset, buffer));
                    case 9, 10, 11 -> {
                        var owner = reader.readClass(offset, buffer);
                        var nameAndType = reader.getItem(reader.readUnsignedShort(offset + 2));
                        member(reader.readByte(offset - 1) == 9, owner, reader.readUTF8(nameAndType, buffer),
                                reader.readUTF8(nameAndType + 2, buffer));
                    }
                    default -> { }
                }
            }
            reader.accept(new ClassVisitor(Opcodes.ASM9) {

                        @Override
                        public void visit(int version, int access, String name, String signature, String superName,
                                String[] interfaces) {
                            reference(superName);
                            reference(signature);
                            if (interfaces != null) {
                                for (var type : interfaces) {
                                    reference(type);
                                }
                            }
                        }

                        @Override
                        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                            if (FORGE_MOD.equals(descriptor)) {
                                forgeMod = true;
                            }
                            return null;
                        }

                        @Override
                        public FieldVisitor visitField(int access, String name, String descriptor, String signature,
                                Object value) {
                            reference(descriptor);
                            reference(signature);
                            return null;
                        }

                        @Override
                        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                String[] exceptions) {
                            reference(descriptor);
                            reference(signature);
                            return null;
                        }

                    },
                    ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }

        private void reference(String text) {
            if (text == null || this.gameDependent) {
                return;
            }
            for (var prefix : GAME_PACKAGES) {
                if (text.startsWith(prefix) || text.contains("L" + prefix)) {
                    this.gameDependent = true;
                    return;
                }
            }
        }

        private void member(boolean field, String owner, String name, String descriptor) {
            reference(owner);
            reference(descriptor);
            if (owner.equals("java/lang/ClassLoader") && name.equals("getSystemClassLoader")) {
                this.systemLoader = true;
            }
            if (this.mcpToSrg == null || this.mcpNamed) {
                return;
            }
            var mapped = this.mcpToSrg.getClass(owner);
            if (mapped == null) {
                return;
            }
            var node = field ? mapped.getField(name) : mapped.getMethod(name, descriptor);
            if (node != null && !node.getMapped().equals(node.getOriginal())) {
                this.mcpNamed = true;
            }
        }

    }

    public abstract static class Reports implements BuildService<BuildServiceParameters.None> {

        @Inject
        protected abstract Problems getProblems();

    }

}
