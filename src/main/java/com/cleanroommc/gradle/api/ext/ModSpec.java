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

import com.cleanroommc.gradle.api.source.ScalaVersionValueSource;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import org.gradle.api.Action;
import org.gradle.api.InvalidUserDataException;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;

import java.util.LinkedHashMap;

/**
 * {@code cleanroom.mod { }}, the members of {@code mod.json}. Unset members are left out of the file.
 */
public abstract class ModSpec extends StratumSpec {

    private JsonElement network;
    private Primer primer;

    public abstract Property<String> getUpdates();

    public abstract Property<String> getKind();

    public abstract Property<String> getSide();

    public abstract Property<Boolean> getCheckForTamper();

    public abstract Property<Boolean> getScala();

    public abstract Property<String> getScalaVersion();

    public abstract ListProperty<String> getMixins();

    public abstract ListProperty<String> getAccessTransformers();

    public abstract ListProperty<String> getInstance();

    /**
     * One level for both sides: {@code required}, {@code recommended} or {@code optional}.
     *
     * @param both the level on the client and on the server
     */
    public void setNetwork(String both) {
        this.network = new JsonPrimitive(both);
    }

    public void network(Action<? super Network> action) {
        var sides = getObjects().newInstance(Network.class);
        action.execute(sides);
        var members = new LinkedHashMap<String, Provider<String>>();
        members.put("client", sides.getClient());
        members.put("server", sides.getServer());
        this.network = object(members);
    }

    public void primer(Action<? super Primer> action) {
        if (this.primer == null) {
            this.primer = getObjects().newInstance(Primer.class);
        }
        action.execute(this.primer);
    }

    @Override
    protected JsonElement member(String key) {
        return switch (key) {
            case "requires" -> requires(super.member(key));
            case "updates" -> string(getUpdates());
            case "kind" -> string(getKind());
            case "side" -> string(getSide());
            case "network" -> this.network;
            case "checkForTamper" ->
                    getCheckForTamper().isPresent() ? new JsonPrimitive(getCheckForTamper().get()) : null;
            case "mixins" -> strings(getMixins());
            case "accessTransformers" -> strings(getAccessTransformers());
            case "primer" -> this.primer == null ? null : this.primer.toJson();
            case "instance" -> strings(getInstance());
            default -> super.member(key);
        };
    }

    private JsonElement requires(JsonElement declared) {
        if (!getScala().getOrElse(false)) {
            return declared;
        }
        var requires = declared == null ? new JsonObject() : declared.getAsJsonObject();
        if (!requires.has(ScalaVersionValueSource.SCALA_PROVIDER)) {
            var version = getScalaVersion().getOrNull();
            if (version == null) {
                throw new InvalidUserDataException("scala = true requires a Cleanroom version that ships the Scala "
                                + "provider.");
            }
            requires.addProperty(ScalaVersionValueSource.SCALA_PROVIDER, "[" + version + ",)");
        }
        return requires;
    }

    public abstract static class Network {

        public abstract Property<String> getClient();

        public abstract Property<String> getServer();

    }

    public abstract static class Primer {

        private static void add(JsonObject json, String key, JsonElement value) {
            if (value != null) {
                json.add(key, value);
            }
        }

        public abstract Property<String> getStage();

        public abstract ListProperty<String> getBefore();

        public abstract ListProperty<String> getAfter();

        public abstract Coremods getCoremods();

        public void coremods(Action<? super Coremods> action) {
            action.execute(getCoremods());
        }

        JsonElement toJson() {
            var json = new JsonObject();
            var stage = string(getStage());
            if (stage != null) {
                json.add("stage", stage);
            }
            add(json, "before", strings(getBefore()));
            add(json, "after", strings(getAfter()));
            var coremods = new JsonObject();
            add(coremods, "before", strings(getCoremods().getBefore()));
            add(coremods, "after", strings(getCoremods().getAfter()));
            add(json, "coremods", coremods.isEmpty() ? null : coremods);
            return json;
        }

    }

    /**
     * The Forge coremods a legacy-stage primer runs next to.
     */
    public abstract static class Coremods {

        public abstract ListProperty<String> getBefore();

        public abstract ListProperty<String> getAfter();

    }

}
