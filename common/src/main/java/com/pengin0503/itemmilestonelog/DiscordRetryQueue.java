package com.pengin0503.itemmilestonelog;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.annotation.Nullable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * step 7 PR-8 (F-150-111 / N130): persisted retry queue for failed Discord webhook sends.
 *
 * <p>The queue lives in {@code <world>/itemmilestonelog/discord-retry.json} (UTF-8,
 * {@code {"format":1,"entries":[...]}}, at most {@value #MAX_ENTRIES} entries). Each entry keeps
 * the logical destination name only ({@code MAIN} / {@code WORLD_FIRST}); a resolved webhook URL
 * or a raw {@code env:} value is never stored (D-150-276). The payload is the already-built
 * Discord JSON body, so the resend path never rebuilds or rewrites a notification.
 *
 * <p>This class is pure Java (no Minecraft/NeoForge imports) and must stay Java 17 compatible.
 * File writes are performed by the caller on the {@code itemmilestonelog-io} thread; the class
 * itself only provides the serialisation and the bounded state machine.
 */
public final class DiscordRetryQueue {
    /** Current on-disk format version. */
    public static final int FORMAT_VERSION = 1;
    /** Hard cap on persisted entries; the oldest entry is discarded once the cap is exceeded. */
    public static final int MAX_ENTRIES = 200;
    /** Number of attempts after which an entry is discarded. */
    public static final int MAX_ATTEMPTS = 5;
    /** {@code 30s, 2m, 10m, 1h}: the four backoff steps from D-150-281. */
    public static final long[] BACKOFF_MILLIS = {30_000L, 120_000L, 600_000L, 3_600_000L};
    /** File name inside the mod's world data directory. */
    public static final String FILE_NAME = "discord-retry.json";
    /** Directory name inside the world root. */
    public static final String DIRECTORY_NAME = "itemmilestonelog";

    /** One persisted failed send. The metadata fields are internal resend gates, not payload data. */
    public record Entry(
            String destinationKey,
            String payload,
            int attempts,
            long nextAttemptEpochMillis,
            long createdEpochMillis,
            @Nullable String playerUuid,
            boolean worldFirst) {

        public Entry {
            if (!isKnownDestinationKey(destinationKey)) {
                throw new IllegalArgumentException("unknown destination key: " + destinationKey);
            }
            payload = payload != null ? payload : "";
            attempts = Math.max(0, Math.min(MAX_ATTEMPTS, attempts));
            nextAttemptEpochMillis = Math.max(0L, nextAttemptEpochMillis);
            createdEpochMillis = Math.max(0L, createdEpochMillis);
            playerUuid = blankToNull(playerUuid);
        }

        /** Remaining resend attempts (never negative). */
        public int remainingAttempts() {
            return Math.max(0, MAX_ATTEMPTS - attempts);
        }

        Entry withAttempts(int newAttempts) {
            return new Entry(destinationKey, payload, newAttempts, nextAttemptEpochMillis,
                    createdEpochMillis, playerUuid, worldFirst);
        }

        Entry withNextAttempt(long next) {
            return new Entry(destinationKey, payload, attempts, next,
                    createdEpochMillis, playerUuid, worldFirst);
        }
    }

    private final Path file;
    private final List<Entry> entries = new ArrayList<>();
    private final Set<Entry> inFlight = Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean loaded;

    public DiscordRetryQueue(Path file) {
        this.file = Objects.requireNonNull(file, "file");
    }

    /** Returns the target file (diagnostics/tests). */
    public Path file() {
        return file;
    }

    /** Returns whether the initial lenient load has completed. */
    public synchronized boolean isLoaded() {
        return loaded;
    }

    /** Marks the queue ready even when the initial load could not be scheduled. */
    public synchronized void markLoaded() {
        loaded = true;
    }

    /** Returns an immutable snapshot of the queued entries, oldest first. */
    public synchronized List<Entry> entries() {
        return List.copyOf(entries);
    }

    public synchronized int size() {
        return entries.size();
    }

    /**
     * Reads the file leniently: a missing, unreadable or malformed document is treated as empty,
     * exactly like the existing {@code SyncExtraPayload} lenient policy. Valid entries already in
     * memory (a failure recorded before the load finished) are kept after the loaded ones.
     */
    public synchronized int load() {
        if (loaded) {
            return entries.size();
        }
        List<Entry> loadedEntries = List.of();
        try {
            if (Files.isRegularFile(file)) {
                loadedEntries = parse(Files.readString(file, StandardCharsets.UTF_8));
            }
        } catch (IOException | RuntimeException ignored) {
            // Lenient by design: an unreadable queue must never prevent the server from starting.
            loadedEntries = List.of();
        }
        List<Entry> merged = new ArrayList<>(loadedEntries.size() + entries.size());
        merged.addAll(loadedEntries);
        merged.addAll(entries);
        entries.clear();
        entries.addAll(merged);
        trimToLimit();
        loaded = true;
        return entries.size();
    }

    /**
     * Adds a failed send as attempt 1 with the first 30 s backoff. Returns the stored entry, or
     * {@code null} when {@code destinationKey} is not one of the logical destinations.
     */
    @Nullable
    public synchronized Entry enqueue(
            String destinationKey,
            String payload,
            @Nullable String playerUuid,
            boolean worldFirst,
            long nowMillis) {
        if (!isKnownDestinationKey(destinationKey) || payload == null || payload.isEmpty()) {
            return null;
        }
        long created = Math.max(0L, nowMillis);
        Entry entry = new Entry(destinationKey, payload, 1,
                saturatingAdd(created, backoffMillis(1)), created, playerUuid, worldFirst);
        entries.add(entry);
        trimToLimit();
        return entry;
    }

    /** Returns the due entries and marks them in flight so a second tick cannot duplicate them. */
    public synchronized List<Entry> takeDue(long nowMillis) {
        List<Entry> due = new ArrayList<>();
        for (Entry entry : entries) {
            if (!inFlight.contains(entry) && entry.nextAttemptEpochMillis() <= nowMillis) {
                inFlight.add(entry);
                due.add(entry);
            }
        }
        return due;
    }

    /**
     * Finishes one in-flight resend. Success removes the entry; failure advances the attempt,
     * reschedules with the next backoff step, or discards the entry on the fifth failure.
     */
    public synchronized void complete(Entry entry, boolean success, long nowMillis) {
        inFlight.remove(entry);
        int index = indexOfIdentity(entry);
        if (index < 0) {
            return;
        }
        if (success) {
            entries.remove(index);
            return;
        }
        int nextAttempts = entry.attempts() + 1;
        if (isDiscarded(nextAttempts)) {
            entries.remove(index);
            return;
        }
        entries.set(index, entry.withAttempts(nextAttempts)
                .withNextAttempt(saturatingAdd(Math.max(0L, nowMillis), backoffMillis(nextAttempts))));
    }

    /**
     * Pushes an in-flight entry forward without counting a resend attempt. Used while the
     * destination's dead-webhook state has not cleared.
     */
    public synchronized void postpone(Entry entry, long nextAttemptEpochMillis) {
        inFlight.remove(entry);
        int index = indexOfIdentity(entry);
        if (index >= 0) {
            entries.set(index, entry.withNextAttempt(Math.max(0L, nextAttemptEpochMillis)));
        }
    }

    /** Releases an in-flight entry after the executor rejected the resend (attempt not counted). */
    public synchronized void release(Entry entry) {
        inFlight.remove(entry);
    }

    /** Drops an in-flight entry without counting another attempt (opt-out/scope/config now OFF). */
    public synchronized void discard(Entry entry) {
        inFlight.remove(entry);
        int index = indexOfIdentity(entry);
        if (index >= 0) {
            entries.remove(index);
        }
    }

    /** Marks every entry due immediately; returns the number of entries affected. */
    public synchronized int forceAllDue(long nowMillis) {
        long now = Math.max(0L, nowMillis);
        int changed = 0;
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            if (inFlight.contains(entry)) {
                continue;
            }
            if (entry.nextAttemptEpochMillis() != now) {
                entries.set(i, entry.withNextAttempt(now));
            }
            changed++;
        }
        return changed;
    }

    /** Removes every entry and returns how many were discarded. */
    public synchronized int purge() {
        int removed = entries.size();
        entries.clear();
        inFlight.clear();
        return removed;
    }

    /** Serialises the queue as {@code {"format":1,"entries":[...]}}. Never contains a URL. */
    public synchronized String serialize() {
        JsonObject root = new JsonObject();
        root.addProperty("format", FORMAT_VERSION);
        JsonArray array = new JsonArray();
        for (Entry entry : entries) {
            array.add(toJson(entry));
        }
        root.add("entries", array);
        return root.toString();
    }

    /**
     * Writes the current snapshot. Callers must invoke this only from the
     * {@code itemmilestonelog-io} thread (or from a unit test); the Discord send thread never
     * touches the file system.
     */
    public void writeNow() throws IOException {
        String json;
        synchronized (this) {
            json = serialize();
        }
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temp, json, StandardCharsets.UTF_8);
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Returns the backoff step for a failure count (attempts 1..4); the cap is one hour. */
    public static long backoffMillis(int attempts) {
        int index = Math.max(1, Math.min(BACKOFF_MILLIS.length, attempts)) - 1;
        return BACKOFF_MILLIS[index];
    }

    /** Returns whether a failure with {@code attempts} failures must discard the entry. */
    public static boolean isDiscarded(int attempts) {
        return attempts >= MAX_ATTEMPTS;
    }

    /** Returns whether {@code key} is one of the logical destination names. */
    public static boolean isKnownDestinationKey(@Nullable String key) {
        return DiscordRouting.Destination.MAIN.name().equals(key)
                || DiscordRouting.Destination.WORLD_FIRST.name().equals(key);
    }

    /** Returns the stable logical name for a destination. */
    public static String destinationKey(DiscordRouting.Destination destination) {
        return destination == DiscordRouting.Destination.WORLD_FIRST
                ? DiscordRouting.Destination.WORLD_FIRST.name()
                : DiscordRouting.Destination.MAIN.name();
    }

    /** Parses a queue document leniently; malformed entries are skipped, never thrown. */
    public static List<Entry> parse(@Nullable String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        final JsonElement parsed;
        try {
            parsed = JsonParser.parseString(json);
        } catch (RuntimeException e) {
            return List.of();
        }
        if (!parsed.isJsonObject()) {
            return List.of();
        }
        JsonObject root = parsed.getAsJsonObject();
        JsonElement format = root.get("format");
        if (format == null || !format.isJsonPrimitive()) {
            return List.of();
        }
        final int formatVersion;
        try {
            formatVersion = format.getAsInt();
        } catch (RuntimeException e) {
            return List.of();
        }
        if (formatVersion != FORMAT_VERSION) {
            return List.of();
        }
        JsonElement entriesElement = root.get("entries");
        if (entriesElement == null || !entriesElement.isJsonArray()) {
            return List.of();
        }
        List<Entry> result = new ArrayList<>();
        for (JsonElement element : entriesElement.getAsJsonArray()) {
            Entry entry = parseEntry(element);
            if (entry != null) {
                result.add(entry);
            }
            if (result.size() >= MAX_ENTRIES) {
                break;
            }
        }
        return List.copyOf(result);
    }

    @Nullable
    private static Entry parseEntry(JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            return null;
        }
        JsonObject object = element.getAsJsonObject();
        try {
            String key = string(object, "destinationKey");
            String payload = string(object, "payload");
            if (!isKnownDestinationKey(key) || payload == null || payload.isEmpty()) {
                return null;
            }
            int attempts = integer(object, "attempts");
            if (attempts < 1 || attempts > MAX_ATTEMPTS) {
                return null;
            }
            long next = longValue(object, "nextAttemptEpochMillis");
            long created = longValue(object, "createdEpochMillis");
            String playerUuid = string(object, "playerUuid");
            if (playerUuid != null && !isUuid(playerUuid)) {
                playerUuid = null;
            }
            boolean worldFirst = object.has("worldFirst")
                    && object.get("worldFirst").isJsonPrimitive()
                    && object.get("worldFirst").getAsBoolean();
            return new Entry(key, payload, attempts, next, created, playerUuid, worldFirst);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static JsonObject toJson(Entry entry) {
        JsonObject object = new JsonObject();
        object.addProperty("destinationKey", entry.destinationKey());
        object.addProperty("payload", entry.payload());
        object.addProperty("attempts", entry.attempts());
        object.addProperty("nextAttemptEpochMillis", entry.nextAttemptEpochMillis());
        object.addProperty("createdEpochMillis", entry.createdEpochMillis());
        // Optional resend-gate metadata only. Neither field is a webhook URL or an env: value.
        if (entry.playerUuid() != null) {
            object.addProperty("playerUuid", entry.playerUuid());
        }
        if (entry.worldFirst()) {
            object.addProperty("worldFirst", true);
        }
        return object;
    }

    private void trimToLimit() {
        while (entries.size() > MAX_ENTRIES) {
            entries.remove(0);
        }
    }

    private int indexOfIdentity(Entry entry) {
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i) == entry) {
                return i;
            }
        }
        return -1;
    }

    private static String string(JsonObject object, String key) {
        JsonElement element = object.get(key);
        return element != null && element.isJsonPrimitive() ? element.getAsString() : null;
    }

    private static int integer(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonPrimitive()) {
            throw new IllegalArgumentException(key);
        }
        return element.getAsInt();
    }

    private static long longValue(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonPrimitive()) {
            throw new IllegalArgumentException(key);
        }
        return element.getAsLong();
    }

    private static boolean isUuid(String value) {
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isBlank(@Nullable String value) {
        return value == null || value.isBlank();
    }

    @Nullable
    private static String blankToNull(@Nullable String value) {
        return isBlank(value) ? null : value;
    }

    private static long saturatingAdd(long left, long right) {
        long result = left + right;
        return result < 0L ? Long.MAX_VALUE : result;
    }
}
