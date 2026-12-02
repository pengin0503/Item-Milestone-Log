package com.pengin0503.itemmilestonelog;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * step 7 PR-8 (F-150-111): pure-Java contract of the persisted Discord retry queue.
 *
 * <p>Pins the four-step backoff, the 200-entry cap, the fifth-attempt discard, the
 * no-URL-in-JSON rule and the lenient load behaviour. No Minecraft classes are used.
 */
class DiscordRetryQueueTest {
    private static final String PAYLOAD = "{\"content\":\"Alice obtained minecraft:diamond\"}";

    @Test
    void backoffIsTheFourSpecifiedStepsCappedAtOneHour() {
        assertEquals(30_000L, DiscordRetryQueue.backoffMillis(1));
        assertEquals(120_000L, DiscordRetryQueue.backoffMillis(2));
        assertEquals(600_000L, DiscordRetryQueue.backoffMillis(3));
        assertEquals(3_600_000L, DiscordRetryQueue.backoffMillis(4));
        assertEquals(3_600_000L, DiscordRetryQueue.backoffMillis(5), "the cap is one hour");
        assertEquals(30_000L, DiscordRetryQueue.backoffMillis(0), "attempts below one clamp to 30 s");
        assertEquals(4, DiscordRetryQueue.BACKOFF_MILLIS.length);
    }

    @Test
    void initialFailureIsAttemptOneWithThirtySecondBackoff(@TempDir Path dir) {
        DiscordRetryQueue queue = new DiscordRetryQueue(dir.resolve(DiscordRetryQueue.FILE_NAME));
        DiscordRetryQueue.Entry entry = queue.enqueue("MAIN", PAYLOAD,
                "77777777-7777-7777-7777-777777777777", false, 1_000L);
        assertNotNull(entry);
        assertEquals("MAIN", entry.destinationKey());
        assertEquals(PAYLOAD, entry.payload());
        assertEquals(1, entry.attempts());
        assertEquals(31_000L, entry.nextAttemptEpochMillis());
        assertEquals(1_000L, entry.createdEpochMillis());
        assertEquals(4, entry.remainingAttempts());
        assertEquals(1, queue.size());
        assertNull(queue.enqueue("GENERIC", PAYLOAD, null, false, 1_000L),
                "only the logical MAIN / WORLD_FIRST names are accepted");
    }

    @Test
    void failuresAdvanceThroughTheFourStepsAndDiscardOnTheFifth(@TempDir Path dir) {
        DiscordRetryQueue queue = new DiscordRetryQueue(dir.resolve(DiscordRetryQueue.FILE_NAME));
        DiscordRetryQueue.Entry entry = queue.enqueue("MAIN", PAYLOAD, null, false, 0L);
        assertNotNull(entry);

        List<DiscordRetryQueue.Entry> due = queue.takeDue(Long.MAX_VALUE);
        assertEquals(List.of(entry), due);
        queue.complete(entry, false, 0L);
        DiscordRetryQueue.Entry current = queue.entries().get(0);
        assertEquals(2, current.attempts());
        assertEquals(120_000L, current.nextAttemptEpochMillis());

        due = queue.takeDue(Long.MAX_VALUE);
        queue.complete(due.get(0), false, 0L);
        current = queue.entries().get(0);
        assertEquals(3, current.attempts());
        assertEquals(600_000L, current.nextAttemptEpochMillis());

        due = queue.takeDue(Long.MAX_VALUE);
        queue.complete(due.get(0), false, 0L);
        current = queue.entries().get(0);
        assertEquals(4, current.attempts());
        assertEquals(3_600_000L, current.nextAttemptEpochMillis());

        due = queue.takeDue(Long.MAX_VALUE);
        queue.complete(due.get(0), false, 0L);
        assertTrue(queue.entries().isEmpty(), "the fifth failed attempt discards the entry");
        assertEquals(0, queue.size());
    }

    @Test
    void successAndPostponeDoNotIncrementAttempts(@TempDir Path dir) {
        DiscordRetryQueue queue = new DiscordRetryQueue(dir.resolve(DiscordRetryQueue.FILE_NAME));
        DiscordRetryQueue.Entry postponed = queue.enqueue("MAIN", PAYLOAD, null, false, 0L);
        queue.takeDue(Long.MAX_VALUE);
        queue.postpone(postponed, 9_000L);
        assertEquals(1, queue.entries().get(0).attempts(), "dead-webhook postponement is not an attempt");
        assertEquals(9_000L, queue.entries().get(0).nextAttemptEpochMillis());

        DiscordRetryQueue.Entry succeeded = queue.entries().get(0);
        queue.takeDue(Long.MAX_VALUE);
        queue.complete(succeeded, true, 9_000L);
        assertTrue(queue.entries().isEmpty());
    }

    @Test
    void capKeepsAtMostTwoHundredEntriesAndDropsTheOldest(@TempDir Path dir) {
        DiscordRetryQueue queue = new DiscordRetryQueue(dir.resolve(DiscordRetryQueue.FILE_NAME));
        for (int i = 0; i < DiscordRetryQueue.MAX_ENTRIES + 5; i++) {
            assertNotNull(queue.enqueue("MAIN", "{\"content\":\"entry-" + i + "\"}", null, false, i));
        }
        assertEquals(DiscordRetryQueue.MAX_ENTRIES, queue.size());
        List<DiscordRetryQueue.Entry> parsed = DiscordRetryQueue.parse(queue.serialize());
        assertEquals(200, parsed.size());
        assertTrue(parsed.get(0).payload().contains("\"entry-5\""),
                "the five oldest entries were dropped");
        assertFalse(parsed.get(0).payload().contains("\"entry-4\""));
        assertTrue(parsed.get(parsed.size() - 1).payload().contains("\"entry-204\""));
    }

    @Test
    void serialisedQueueNeverContainsAWebhookUrlEnvValueOrResolvedDestination(@TempDir Path dir) {
        DiscordRetryQueue queue = new DiscordRetryQueue(dir.resolve(DiscordRetryQueue.FILE_NAME));
        String payload = "{\"content\":\"Alice obtained minecraft:diamond\"}";
        queue.enqueue("MAIN", payload, UUID.randomUUID().toString(), false, 0L);
        queue.enqueue("WORLD_FIRST", payload, null, true, 0L);

        String json = queue.serialize();
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        assertEquals(1, root.get("format").getAsInt());
        assertEquals(2, root.getAsJsonArray("entries").size());

        assertFalse(json.contains("https://"), "a resolved webhook URL must never be persisted");
        assertFalse(json.contains("discord.com/api/webhooks"), "a Discord endpoint must never be persisted");
        assertFalse(json.contains("env:"), "an env: reference/value must never be persisted");
        assertTrue(json.contains("\"destinationKey\":\"MAIN\""));
        assertTrue(json.contains("\"destinationKey\":\"WORLD_FIRST\""));
    }

    @Test
    void missingAndBrokenJsonLoadAsEmpty(@TempDir Path dir) throws Exception {
        Path file = dir.resolve(DiscordRetryQueue.FILE_NAME);
        DiscordRetryQueue missing = new DiscordRetryQueue(file);
        assertEquals(0, missing.load());
        assertTrue(missing.isLoaded());

        Files.writeString(file, "not json at all", StandardCharsets.UTF_8);
        DiscordRetryQueue broken = new DiscordRetryQueue(file);
        assertEquals(0, broken.load());

        Files.writeString(file, "{\"format\":2,\"entries\":[{\"destinationKey\":\"MAIN\"}]}",
                StandardCharsets.UTF_8);
        DiscordRetryQueue wrongFormat = new DiscordRetryQueue(file);
        assertEquals(0, wrongFormat.load(), "only format 1 is accepted");

        Files.writeString(file, "{\"format\":1,\"entries\":[{\"destinationKey\":\"BOGUS\"}]}",
                StandardCharsets.UTF_8);
        DiscordRetryQueue badEntry = new DiscordRetryQueue(file);
        assertEquals(0, badEntry.load(), "unknown logical destination names are skipped");
    }

    @Test
    void validEntriesSurviveAWriteLoadRoundTrip(@TempDir Path dir) throws Exception {
        Path file = dir.resolve(DiscordRetryQueue.FILE_NAME);
        DiscordRetryQueue queue = new DiscordRetryQueue(file);
        queue.load();
        DiscordRetryQueue.Entry first = queue.enqueue("MAIN", PAYLOAD,
                "77777777-7777-7777-7777-777777777777", false, 1_000L);
        queue.enqueue("WORLD_FIRST", "{\"content\":\"world first\"}", null, true, 2_000L);
        queue.writeNow();
        assertTrue(Files.isRegularFile(file));

        DiscordRetryQueue loaded = new DiscordRetryQueue(file);
        assertEquals(2, loaded.load());
        DiscordRetryQueue.Entry roundTripped = loaded.entries().get(0);
        assertEquals(first.destinationKey(), roundTripped.destinationKey());
        assertEquals(first.payload(), roundTripped.payload());
        assertEquals(first.attempts(), roundTripped.attempts());
        assertEquals(first.nextAttemptEpochMillis(), roundTripped.nextAttemptEpochMillis());
        assertEquals(first.createdEpochMillis(), roundTripped.createdEpochMillis());
        assertEquals(first.playerUuid(), roundTripped.playerUuid());
        assertEquals(first.worldFirst(), roundTripped.worldFirst());
        assertTrue(loaded.entries().get(1).worldFirst());
    }

    @Test
    void forceAllDueAndPurgeAreBoundedOperations(@TempDir Path dir) {
        DiscordRetryQueue queue = new DiscordRetryQueue(dir.resolve(DiscordRetryQueue.FILE_NAME));
        queue.enqueue("MAIN", "{\"content\":\"one\"}", null, false, 0L);
        queue.enqueue("MAIN", "{\"content\":\"two\"}", null, false, 0L);
        assertEquals(2, queue.forceAllDue(5_000L));
        assertEquals(2, queue.takeDue(5_000L).size());
        assertEquals(2, queue.purge());
        assertEquals(0, queue.size());
        assertEquals(List.of(), queue.takeDue(Long.MAX_VALUE));
    }
}
