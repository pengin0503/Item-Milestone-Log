package com.pengin0503.itemmilestonelog.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Loader-neutral replacement for NeoForge's {@code ModConfigSpec}, used by the Fabric build.
 *
 * <p>The public shape deliberately mirrors the small part of the NeoForge API this mod used
 * ({@code Builder}, {@code ConfigValue}, {@code IntValue}, {@code BooleanValue}, {@code get()},
 * {@code getDefault()}) so every call site in {@code Config.java} and the rest of the tree keeps
 * working unchanged. The storage backend is a JSON object in the Fabric config directory, with
 * exactly the same key names and defaults as the NeoForge config.
 *
 * <p>Before {@link #load(Path)} the spec is "not loaded" and every {@code get()} throws
 * {@link IllegalStateException}; the config accessors in {@code Config} rely on that to return
 * shipped defaults during plain unit tests.
 */
public final class ConfigSpec {
    private static final Logger LOGGER = LoggerFactory.getLogger("itemmilestonelog/config");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final List<ConfigValue<?>> values = new ArrayList<>();
    private volatile Path file;
    private volatile boolean loaded;

    ConfigSpec() {
    }

    /** Builder that collects the definitions, mirroring {@code ModConfigSpec.Builder}. */
    public static final class Builder {
        private final ConfigSpec spec = new ConfigSpec();

        /** Comments are documentation only in the JSON backend; kept for source parity. */
        public Builder comment(String... lines) {
            return this;
        }

        public ConfigValue<String> define(String name, String defaultValue) {
            return spec.add(new ConfigValue<>(name, defaultValue, null));
        }

        public ConfigValue<String> define(String name, String defaultValue, Predicate<Object> validator) {
            return spec.add(new ConfigValue<>(name, defaultValue, validator));
        }

        public BooleanValue define(String name, boolean defaultValue) {
            return spec.add(new BooleanValue(name, defaultValue));
        }

        public IntValue defineInRange(String name, int defaultValue, int min, int max) {
            return spec.add(new IntValue(name, defaultValue, min, max));
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        public <T> ConfigValue<List<? extends T>> defineListAllowEmpty(
                String name, List<? extends T> defaultValue, Supplier<?> newElement,
                Predicate<Object> validator) {
            return (ConfigValue) spec.add(new ConfigValue<>(name, List.copyOf(defaultValue), validator, true));
        }

        public ConfigSpec build() {
            return spec;
        }
    }

    private <T extends ConfigValue<?>> T add(T value) {
        values.add(value);
        return value;
    }

    /**
     * NeoForge-shaped view of the definitions ({@code SPEC.getValues().valueMap()}), kept so the
     * existing configuration-lang registry test can enumerate every config key unchanged.
     */
    public Values getValues() {
        return new Values();
    }

    /** Definition view returned by {@link #getValues()}. */
    public final class Values {
        /** Every defined key mapped to its shipped default, in declaration order. */
        public Map<String, Object> valueMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            for (ConfigValue<?> value : values) {
                map.put(value.name, value.getDefault());
            }
            return map;
        }
    }

    /** True once {@link #load(Path)} has read a file (or created one from the defaults). */
    public boolean isLoaded() {
        return loaded;
    }

    /**
     * Reads {@code path} and applies every defined key. Missing keys keep their default and are
     * written back, so the first run generates a complete file. Invalid values fall back to the
     * default (and are logged) instead of failing the server start.
     */
    public synchronized void load(Path path) {
        this.file = path;
        JsonObject root = new JsonObject();
        if (Files.isRegularFile(path)) {
            try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                JsonElement parsed = JsonParser.parseReader(reader);
                if (parsed.isJsonObject()) {
                    root = parsed.getAsJsonObject();
                }
            } catch (IOException | RuntimeException e) {
                LOGGER.warn("[ItemMilestoneLog] Could not read config {}; using defaults: {}",
                        path, e.getMessage());
            }
        }
        for (ConfigValue<?> value : values) {
            value.apply(root.get(value.name));
        }
        loaded = true;
        save();
    }

    /** Writes the current values back to the file, creating parent directories as needed. */
    public synchronized void save() {
        Path target = file;
        if (target == null || !loaded) {
            return;
        }
        JsonObject root = new JsonObject();
        for (ConfigValue<?> value : values) {
            root.add(value.name, value.toJson());
        }
        try {
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (Writer writer = Files.newBufferedWriter(target, StandardCharsets.UTF_8)) {
                GSON.toJson(root, writer);
            }
        } catch (IOException e) {
            LOGGER.warn("[ItemMilestoneLog] Could not write config {}: {}", target, e.getMessage());
        }
    }

    /** Base value: holds the default, the current value and an optional element validator. */
    public static class ConfigValue<T> {
        private final String name;
        private final T defaultValue;
        private final Predicate<Object> validator;
        private final boolean listValue;
        // null means "not loaded yet"; get() throws IllegalStateException then.
        private volatile T value;

        ConfigValue(String name, T defaultValue, Predicate<Object> validator) {
            this(name, defaultValue, validator, false);
        }

        ConfigValue(String name, T defaultValue, Predicate<Object> validator, boolean listValue) {
            this.name = name;
            this.defaultValue = defaultValue;
            this.validator = validator;
            this.listValue = listValue;
        }

        public String getName() {
            return name;
        }

        @SuppressWarnings("unchecked")
        public T get() {
            T current = value;
            if (current == null) {
                throw new IllegalStateException("Config value '" + name + "' is not loaded yet");
            }
            return current;
        }

        public T getDefault() {
            return defaultValue;
        }

        public void set(T newValue) {
            this.value = validate(newValue);
        }

        @SuppressWarnings("unchecked")
        private T validate(Object raw) {
            if (raw == null) {
                return defaultValue;
            }
            if (validator == null) {
                return (T) raw;
            }
            if (listValue && raw instanceof List<?> list) {
                List<Object> kept = new ArrayList<>();
                for (Object element : list) {
                    if (validator.test(element)) {
                        kept.add(element);
                    }
                }
                return (T) Collections.unmodifiableList(kept);
            }
            if (validator.test(raw)) {
                return (T) raw;
            }
            LOGGER.warn("[ItemMilestoneLog] Invalid value for config key '{}'; using default", name);
            return defaultValue;
        }

        @SuppressWarnings("unchecked")
        void apply(JsonElement element) {
            if (element == null || element.isJsonNull()) {
                value = defaultValue;
                return;
            }
            try {
                Object parsed;
                if (listValue) {
                    if (!element.isJsonArray()) {
                        value = defaultValue;
                        return;
                    }
                    JsonArray array = element.getAsJsonArray();
                    List<Object> list = new ArrayList<>(array.size());
                    for (JsonElement entry : array) {
                        list.add(jsonToElement(entry));
                    }
                    parsed = list;
                } else if (defaultValue instanceof String) {
                    parsed = element.getAsString();
                } else if (defaultValue instanceof Boolean) {
                    parsed = element.getAsBoolean();
                } else if (defaultValue instanceof Integer) {
                    parsed = element.getAsInt();
                } else if (defaultValue instanceof Long) {
                    parsed = element.getAsLong();
                } else if (defaultValue instanceof Double) {
                    parsed = element.getAsDouble();
                } else {
                    parsed = GSON.fromJson(element, defaultValue.getClass());
                }
                value = validate(parsed);
            } catch (RuntimeException e) {
                LOGGER.warn("[ItemMilestoneLog] Could not parse config key '{}'; using default", name);
                value = defaultValue;
            }
        }

        JsonElement toJson() {
            T current = value != null ? value : defaultValue;
            if (listValue && current instanceof List<?> list) {
                JsonArray array = new JsonArray();
                for (Object element : list) {
                    array.add(GSON.toJsonTree(element));
                }
                return array;
            }
            return GSON.toJsonTree(current);
        }

        private static Object jsonToElement(JsonElement element) {
            if (element.isJsonPrimitive()) {
                var primitive = element.getAsJsonPrimitive();
                if (primitive.isNumber()) {
                    return primitive.getAsInt();
                }
                if (primitive.isBoolean()) {
                    return primitive.getAsBoolean();
                }
                return primitive.getAsString();
            }
            return element.toString();
        }
    }

    /** Integer value with an inclusive range; out-of-range values are clamped to the range. */
    public static final class IntValue extends ConfigValue<Integer> {
        private final int min;
        private final int max;

        IntValue(String name, int defaultValue, int min, int max) {
            super(name, defaultValue, null);
            this.min = min;
            this.max = max;
        }

        @Override
        void apply(JsonElement element) {
            super.apply(element);
            int current = super.get();
            int clamped = Math.max(min, Math.min(max, current));
            if (clamped != current) {
                LOGGER.warn("[ItemMilestoneLog] Config key '{}' is out of range {}..{}; clamped to {}",
                        getName(), min, max, clamped);
            }
            set(clamped);
        }
    }

    /** Boolean value; kept as a named type so the Config fields match the NeoForge source. */
    public static final class BooleanValue extends ConfigValue<Boolean> {
        BooleanValue(String name, boolean defaultValue) {
            super(name, defaultValue, null);
        }
    }
}
