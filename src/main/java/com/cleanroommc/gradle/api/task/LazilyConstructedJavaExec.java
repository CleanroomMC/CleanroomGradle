/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.task;

import kotlin.jvm.functions.Function0;

import org.gradle.api.file.FileSystemLocation;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.TaskAction;
import org.gradle.process.JavaExecSpec;
import org.gradle.work.DisableCachingByDefault;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@DisableCachingByDefault(because = "Executes an external JVM process")
public abstract class LazilyConstructedJavaExec extends JavaExec {

    private static Object wrap(Object object) {
        if (object instanceof Provider<?>
                || object instanceof Callable<?>
                || object instanceof Supplier<?>
                || object instanceof Function0<?>) {
            return new LazyString(object);
        }
        return object;
    }

    private static List<Object> wrapAll(Iterable<?> values) {
        var wrapped = new ArrayList<Object>();
        for (var value : values) {
            wrapped.add(wrap(value));
        }
        return wrapped;
    }

    private static Map<String, Object> wrapValues(Map<String, ?> values) {
        var wrapped = new LinkedHashMap<String, Object>(values.size());
        values.forEach((key, value) -> wrapped.put(key, wrap(value)));
        return wrapped;
    }

    private static Object unravel(Object object) {
        return switch (object) {
            case Provider<?> provider -> unravel(provider.get());
            case Callable<?> callable -> {
                try {
                    yield unravel(callable.call());
                } catch (Exception e) {
                    throw new RuntimeException("Encountered exception while unravelling object", e);
                }
            }
            case Supplier<?> supplier -> unravel(supplier.get());
            case Function0<?> function -> unravel(function.invoke());
            default -> object;
        };
    }

    private static String resolveString(Object object) {
        return switch (unravel(object)) {
            case File file -> {
                file.getParentFile().mkdirs();
                yield file.getAbsolutePath();
            }
            case Path path -> {
                try {
                    Files.createDirectories(path.toAbsolutePath().getParent());
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                yield path.toAbsolutePath().toString();
            }
            case FileSystemLocation location -> {
                location.getAsFile().getParentFile().mkdirs();
                yield location.getAsFile().getAbsolutePath();
            }
            case Collection<?> collection ->
                    collection.stream().map(Object::toString).collect(Collectors.joining(", "));
            case Object value -> value.toString();
        };
    }

    @Internal
    public abstract RegularFileProperty getLogFile();

    @Override
    @TaskAction
    public void exec() {
        getWorkingDir().mkdirs();
        if (getLogFile().isPresent()) {
            try {
                var logFile = getLogFile().get().getAsFile().toPath();
                Files.createDirectories(logFile.toAbsolutePath().getParent());
                setStandardOutput(Files.newOutputStream(logFile));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        beforeExec();
        super.exec();
        afterExec();
    }

    @Override
    public void setAllJvmArgs(Iterable<?> arguments) {
        super.setAllJvmArgs(wrapAll(arguments));
    }

    @Override
    public void setJvmArgs(Iterable<?> arguments) {
        super.setJvmArgs(wrapAll(arguments));
    }

    @Override
    public JavaExec jvmArgs(Iterable<?> arguments) {
        return super.jvmArgs(wrapAll(arguments));
    }

    @Override
    public JavaExec jvmArgs(Object... arguments) {
        return jvmArgs(List.of(arguments));
    }

    @Override
    public JavaExec setArgs(Iterable<?> applicationArgs) {
        return super.setArgs(wrapAll(applicationArgs));
    }

    @Override
    public JavaExecSpec args(Iterable<?> args) {
        return super.args(wrapAll(args));
    }

    @Override
    public JavaExec args(Object... args) {
        return (JavaExec) args(List.of(args));
    }

    @Override
    public void setEnvironment(Map<String, ?> environmentVariables) {
        super.setEnvironment(wrapValues(environmentVariables));
    }

    @Override
    public JavaExec environment(String name, Object value) {
        return super.environment(name, wrap(value));
    }

    @Override
    public JavaExec environment(Map<String, ?> environmentVariables) {
        return super.environment(wrapValues(environmentVariables));
    }

    @Override
    public void setSystemProperties(Map<String, ?> properties) {
        super.setSystemProperties(wrapValues(properties));
    }

    @Override
    public JavaExec systemProperties(Map<String, ?> properties) {
        return super.systemProperties(wrapValues(properties));
    }

    @Override
    public JavaExec systemProperty(String name, Object value) {
        return super.systemProperty(name, wrap(value));
    }

    protected void beforeExec() { }

    protected void afterExec() { }

    private record LazyString(Object delegate) {

        @Override
        public String toString() {
            return resolveString(this.delegate);
        }

    }

}
