package com.pengin0503.itemmilestonelog;

import com.google.gson.JsonObject;

import javax.annotation.Nullable;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java payload selection for the optional generic webhook output (F-150-110, N74).
 *
 * <p>The generic webhook reuses the existing Discord transport and delivery state; this class
 * only decides which JSON document to post. Three schemas are supported:
 * <ul>
 *   <li>{@code discord} (default): the exact Discord payload already built for the post.</li>
 *   <li>{@code slack}: {@code {"text": "<existing plain text>"}}, never embeds.</li>
 *   <li>{@code minimal}: the fixed single-record object
 *       {@code {"event":"milestone","player":...,"item":...,"count":...,"world_first":...,"epoch":...}}.
 *       Posts without a single record (grouped batches, preset completions and digests) fall back
 *       to the Slack text schema because the minimal object has no unambiguous record to describe.</li>
 * </ul>
 *
 * <p>No URL, token or signature header is ever added here; the caller treats the resolved URL as
 * a secret (D-150-296). Must remain Java 17 compatible and free of Minecraft/NeoForge dependencies.
 */
public final class GenericWebhookPayload {
    /** Default schema: reuse the exact Discord payload. */
    public static final String SCHEMA_DISCORD = "discord";
    /** Slack-compatible text schema. */
    public static final String SCHEMA_SLACK = "slack";
    /** Minimal single-record schema. */
    public static final String SCHEMA_MINIMAL = "minimal";
    /** Accepted schema names, in display order. */
    public static final List<String> SCHEMAS = List.of(SCHEMA_DISCORD, SCHEMA_SLACK, SCHEMA_MINIMAL);

    private GenericWebhookPayload() {
    }

    /** One single-record context for the minimal schema. */
    public record Record(
            String playerName,
            String itemId,
            int count,
            boolean worldFirst,
            long epochMillis) {
        public Record {
            playerName = playerName != null ? playerName : "";
            itemId = itemId != null ? itemId : "";
        }
    }

    /** Returns {@code true} when {@code raw} is one of {@link #SCHEMAS} (case-insensitive). */
    public static boolean isValidSchema(@Nullable String raw) {
        if (raw == null) {
            return false;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return SCHEMAS.contains(normalized);
    }

    /** Config-value validator adapter for {@code genericWebhookSchema}. */
    public static boolean isValidSchema(Object raw) {
        return raw instanceof String s && isValidSchema(s);
    }

    /** Normalizes a configured schema; blank/unknown values fall back to {@link #SCHEMA_DISCORD}. */
    public static String normalizeSchema(@Nullable String raw) {
        if (raw == null) {
            return SCHEMA_DISCORD;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return SCHEMAS.contains(normalized) ? normalized : SCHEMA_DISCORD;
    }

    /**
     * Builds the document to post to the generic webhook.
     *
     * @param schema         configured schema (normalized through {@link #normalizeSchema})
     * @param discordPayload the exact Discord payload already built for this post; may be blank
     *                       when the post has no Discord JSON
     * @param plainText      the existing plain-text wording for this post
     * @param record         single-record context, or {@code null} for grouped/preset/digest posts
     * @return the JSON document, or an empty string when nothing can be built
     */
    public static String buildPayload(
            @Nullable String schema,
            @Nullable String discordPayload,
            @Nullable String plainText,
            @Nullable Record record) {
        String effective = normalizeSchema(schema);
        if (SCHEMA_DISCORD.equals(effective)) {
            return discordPayload != null ? discordPayload : "";
        }
        if (SCHEMA_MINIMAL.equals(effective) && record != null) {
            JsonObject body = new JsonObject();
            body.addProperty("event", "milestone");
            body.addProperty("player", record.playerName());
            body.addProperty("item", record.itemId());
            body.addProperty("count", record.count());
            body.addProperty("world_first", record.worldFirst());
            body.addProperty("epoch", record.epochMillis());
            return body.toString();
        }
        // Slack schema, and the minimal-schema fallback for posts without one record.
        JsonObject body = new JsonObject();
        body.addProperty("text", plainText != null ? plainText : "");
        return body.toString();
    }
}
