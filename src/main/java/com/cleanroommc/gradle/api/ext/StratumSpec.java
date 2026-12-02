/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 *
 * This file is licensed under the CleanroomMC License Version 1.0.
 * See the applicable LICENSE file in this directory or a parent directory
 * for the full licence terms.
 *
 * This is visible-source software and is not open-source software.
 */

package com.cleanroommc.gradle.api.ext;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import org.gradle.api.Action;
import org.gradle.api.InvalidUserDataException;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.inject.Inject;

/**
 * {@code cleanroom.stratum { }}, the members of {@code stratum.json}. Unset members are left out of the file.
 */
public abstract class StratumSpec {

    /**
     * The order members are written in.
     */
    private static final List<String> ORDER = List.of("schema", "id", "version", "name", "summary", "description",
            "license", "credits", "updates", "authors", "contributors", "links", "art", "kind", "side", "requires",
            "optional", "conflicts", "before", "after", "provides", "network", "compatibleSince", "checkForTamper",
            "mixins", "accessTransformers", "primer", "instance", "priority", "custom");

    private final List<Person> authors = new ArrayList<>();
    private final List<Person> contributors = new ArrayList<>();
    private final Map<String, Map<String, Dependency>> relations = new LinkedHashMap<>();

    private Art art;
    private CompatibleSince compatibleSince;

    static JsonElement string(Provider<String> value) {
        return value.isPresent() ? new JsonPrimitive(value.get()) : null;
    }

    static JsonElement strings(Provider<List<String>> value) {
        var list = value.getOrElse(List.of());
        return list.isEmpty() ? null : toJson(list);
    }

    static JsonObject object(Map<String, Provider<String>> members) {
        var json = new JsonObject();
        members.forEach((key, value) -> {
            if (value.isPresent()) {
                json.addProperty(key, value.get());
            }
        });
        return json.isEmpty() ? null : json;
    }

    private static JsonElement toJson(Object value) {
        return switch (value) {
            case null -> JsonNull.INSTANCE;
            case Map<?, ?> map -> {
                var json = new JsonObject();
                map.forEach((key, member) -> json.add(String.valueOf(key), toJson(member)));
                yield json;
            }
            case Iterable<?> iterable -> {
                var json = new JsonArray();
                iterable.forEach(element -> json.add(toJson(element)));
                yield json;
            }
            case Boolean bool -> new JsonPrimitive(bool);
            case Number number -> new JsonPrimitive(number);
            case CharSequence text -> new JsonPrimitive(text.toString());
            default ->
                    throw new InvalidUserDataException("custom holds a " + value.getClass().getName()
                                    + ". Use maps, lists, strings, numbers and booleans.");
        };
    }

    private static JsonElement people(List<Person> people) {
        if (people.isEmpty()) {
            return null;
        }
        var json = new JsonArray();
        for (var person : people) {
            if (person.getRole().isPresent() || person.getLink().isPresent()) {
                var members = new LinkedHashMap<String, Provider<String>>();
                members.put("name", person.getName());
                members.put("role", person.getRole());
                members.put("link", person.getLink());
                json.add(object(members));
            } else {
                json.add(person.getName().get());
            }
        }
        return json;
    }

    public abstract Property<String> getId();

    public abstract Property<String> getVersion();

    public abstract Property<String> getName();

    public abstract Property<String> getSummary();

    public abstract Property<String> getDescription();

    public abstract Property<String> getLicense();

    public abstract Property<String> getCredits();

    public abstract MapProperty<String, String> getLinks();

    public abstract ListProperty<String> getBefore();

    public abstract ListProperty<String> getAfter();

    public abstract ListProperty<String> getProvides();

    public abstract Property<Integer> getPriority();

    /**
     * Other mods' data, under namespaced keys. Values are maps, lists, strings, numbers and booleans.
     */
    public abstract MapProperty<String, Object> getCustom();

    public void author(String name) {
        author(name, _ -> { });
    }

    public void author(String name, Action<? super Person> action) {
        this.authors.add(person(name, action));
    }

    public void contributor(String name) {
        contributor(name, _ -> { });
    }

    public void contributor(String name, Action<? super Person> action) {
        this.contributors.add(person(name, action));
    }

    public void art(Action<? super Art> action) {
        if (this.art == null) {
            this.art = getObjects().newInstance(Art.class);
        }
        action.execute(this.art);
    }

    public void compatibleSince(Action<? super CompatibleSince> action) {
        if (this.compatibleSince == null) {
            this.compatibleSince = getObjects().newInstance(CompatibleSince.class);
        }
        action.execute(this.compatibleSince);
    }

    public void requires(String id, String range) {
        requires(id, dependency -> dependency.getVersion().set(range));
    }

    public void requires(String id, Action<? super Dependency> action) {
        relation("requires", id, action);
    }

    public void optional(String id, String range) {
        optional(id, dependency -> dependency.getVersion().set(range));
    }

    public void optional(String id, Action<? super Dependency> action) {
        relation("optional", id, action);
    }

    public void conflicts(String id, String range) {
        conflicts(id, dependency -> dependency.getVersion().set(range));
    }

    public void conflicts(String id, Action<? super Dependency> action) {
        relation("conflicts", id, action);
    }

    /**
     * The descriptor, in member order.
     */
    public JsonObject toJson() {
        var json = new JsonObject();
        for (var key : ORDER) {
            var value = member(key);
            if (value != null) {
                json.add(key, value);
            }
        }
        return json;
    }

    @Inject
    protected abstract ObjectFactory getObjects();

    /**
     * The value written for {@code key}, or null to leave it out.
     */
    protected JsonElement member(String key) {
        return switch (key) {
            case "schema" -> new JsonPrimitive(1);
            case "id" -> string(getId());
            case "version" -> string(getVersion());
            case "name" -> string(getName());
            case "summary" -> string(getSummary());
            case "description" -> string(getDescription());
            case "license" -> string(getLicense());
            case "credits" -> string(getCredits());
            case "authors" -> people(this.authors);
            case "contributors" -> people(this.contributors);
            case "links" -> getLinks().get().isEmpty() ? null : toJson(getLinks().get());
            case "art" -> this.art == null ? null : this.art.toJson();
            case "requires", "optional", "conflicts" -> {
                var rules = this.relations.get(key);
                if (rules == null) {
                    yield null;
                }
                var json = new JsonObject();
                rules.forEach((id, rule) -> json.add(id, rule.toJson()));
                yield json;
            }
            case "before" -> strings(getBefore());
            case "after" -> strings(getAfter());
            case "provides" -> strings(getProvides());
            case "compatibleSince" -> this.compatibleSince == null ? null : this.compatibleSince.toJson();
            case "priority" -> getPriority().isPresent() ? new JsonPrimitive(getPriority().get()) : null;
            case "custom" -> getCustom().get().isEmpty() ? null : toJson(getCustom().get());
            default -> null;
        };
    }

    private Person person(String name, Action<? super Person> action) {
        var person = getObjects().newInstance(Person.class);
        person.getName().set(name);
        action.execute(person);
        return person;
    }

    private void relation(String relation, String id, Action<? super Dependency> action) {
        var dependency = getObjects().newInstance(Dependency.class);
        action.execute(dependency);
        this.relations.computeIfAbsent(relation, _ -> new LinkedHashMap<>()).put(id, dependency);
    }

    public abstract static class Person {

        public abstract Property<String> getName();

        public abstract Property<String> getRole();

        public abstract Property<String> getLink();

    }

    public abstract static class Art {

        public abstract Property<String> getIcon();

        public abstract Property<String> getItem();

        public abstract Property<String> getBanner();

        public abstract Property<String> getBackground();

        public abstract ListProperty<String> getScreenshots();

        JsonElement toJson() {
            var members = new LinkedHashMap<String, Provider<String>>();
            members.put("icon", getIcon());
            members.put("item", getItem());
            members.put("banner", getBanner());
            members.put("background", getBackground());
            var json = object(members);
            var screenshots = strings(getScreenshots());
            if (screenshots != null) {
                json = json == null ? new JsonObject() : json;
                json.add("screenshots", screenshots);
            }
            return json;
        }

    }

    public abstract static class Dependency {

        public abstract Property<String> getVersion();

        public abstract Property<String> getReason();

        public abstract Property<String> getLink();

        public abstract Property<String> getSide();

        public abstract Property<String> getOrder();

        JsonElement toJson() {
            if (!getReason().isPresent()
                    && !getLink().isPresent()
                    && !getSide().isPresent()
                    && !getOrder().isPresent()) {
                return new JsonPrimitive(getVersion().getOrElse("*"));
            }
            var members = new LinkedHashMap<String, Provider<String>>();
            members.put("version", getVersion());
            members.put("reason", getReason());
            members.put("link", getLink());
            members.put("side", getSide());
            members.put("order", getOrder());
            return object(members);
        }

    }

    public abstract static class CompatibleSince {

        public abstract Property<String> getSaves();

        public abstract Property<String> getNetwork();

        JsonElement toJson() {
            var members = new LinkedHashMap<String, Provider<String>>();
            members.put("network", getNetwork());
            members.put("saves", getSaves());
            return object(members);
        }

    }

}
