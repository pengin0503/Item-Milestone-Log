package com.pengin0503.itemmilestonelog;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** F-150-110 (N74): pure generic-webhook payload schemas and secret hygiene. */
class GenericWebhookPayloadTest {
    private static final String DISCORD_JSON =
            "{\"content\":\"★ Milestone recorded: Alice obtained minecraft:diamond at 1h 00m 00s\"}";

    @Test
    void discordSchemaReusesTheExactDiscordPayload() {
        assertEquals(DISCORD_JSON, GenericWebhookPayload.buildPayload(
                GenericWebhookPayload.SCHEMA_DISCORD, DISCORD_JSON, "ignored", record()));
        // Blank/unknown schemas fall back to the shipped Discord payload.
        assertEquals(DISCORD_JSON, GenericWebhookPayload.buildPayload(
                "bogus", DISCORD_JSON, "ignored", record()));
        assertEquals(GenericWebhookPayload.SCHEMA_DISCORD,
                GenericWebhookPayload.normalizeSchema("  DISCORD "));
    }

    @Test
    void slackSchemaIsTextOnlyAndNeverEmbeds() {
        JsonObject body = JsonParser.parseString(GenericWebhookPayload.buildPayload(
                GenericWebhookPayload.SCHEMA_SLACK, DISCORD_JSON, "Alice obtained Diamond", record()))
                .getAsJsonObject();
        assertEquals("Alice obtained Diamond", body.get("text").getAsString());
        assertFalse(body.has("embeds"));
        assertFalse(body.has("content"));
    }

    @Test
    void minimalSchemaIsTheFixedSingleRecordObject() {
        JsonObject body = JsonParser.parseString(GenericWebhookPayload.buildPayload(
                GenericWebhookPayload.SCHEMA_MINIMAL, DISCORD_JSON, "ignored", record()))
                .getAsJsonObject();
        assertEquals("milestone", body.get("event").getAsString());
        assertEquals("Alice", body.get("player").getAsString());
        assertEquals("minecraft:diamond", body.get("item").getAsString());
        assertEquals(64, body.get("count").getAsInt());
        assertTrue(body.get("world_first").getAsBoolean());
        assertEquals(1_700_000_000_000L, body.get("epoch").getAsLong());
        assertFalse(body.has("embeds"));
        assertFalse(body.has("content"));
        assertFalse(body.has("text"));
    }

    @Test
    void minimalSchemaFallsBackToSlackTextWhenThereIsNoSingleRecord() {
        JsonObject body = JsonParser.parseString(GenericWebhookPayload.buildPayload(
                GenericWebhookPayload.SCHEMA_MINIMAL, DISCORD_JSON, "digest text", null))
                .getAsJsonObject();
        assertEquals("digest text", body.get("text").getAsString());
        assertFalse(body.has("event"));
    }

    @Test
    void payloadsNeverContainTheWebhookUrlOrASignatureHeader() {
        String secret = "https://hooks.example.com/services/secret-token";
        for (String schema : GenericWebhookPayload.SCHEMAS) {
            String json = GenericWebhookPayload.buildPayload(schema, DISCORD_JSON, "text", record());
            assertFalse(json.contains(secret), schema);
            assertFalse(json.contains("hooks.example.com"), schema);
            // Signature support is delegated to N208/step 8; nothing here emits a signature.
            assertFalse(json.toLowerCase().contains("signature"), schema);
            assertFalse(json.toLowerCase().contains("authorization"), schema);
        }
    }

    @Test
    void schemaValidationAndNormalizationAreStable() {
        for (String schema : GenericWebhookPayload.SCHEMAS) {
            assertTrue(GenericWebhookPayload.isValidSchema(schema));
            assertTrue(GenericWebhookPayload.isValidSchema(schema.toUpperCase(java.util.Locale.ROOT)));
        }
        assertFalse(GenericWebhookPayload.isValidSchema(null));
        assertFalse(GenericWebhookPayload.isValidSchema(""));
        assertFalse(GenericWebhookPayload.isValidSchema("slackk"));
        assertEquals(GenericWebhookPayload.SCHEMA_DISCORD,
                GenericWebhookPayload.normalizeSchema("slackk"));
    }

    private static GenericWebhookPayload.Record record() {
        return new GenericWebhookPayload.Record(
                "Alice", "minecraft:diamond", 64, true, 1_700_000_000_000L);
    }
}
