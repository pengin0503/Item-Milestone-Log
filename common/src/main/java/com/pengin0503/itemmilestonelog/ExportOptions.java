package com.pengin0503.itemmilestonelog;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.UUID;

/**
 * Shared server-side export options (step 7 PR-1, F-150-88 / D-150-245).
 *
 * <p>Exactly one options record exists for every export writer: JSON, HTML, CSV, Markdown and
 * matrix all read the same four fields in the same order. New fields are appended here only, never
 * as writer-specific arguments. Kept Minecraft-free and Java 17 compatible so all five trees read
 * the same class.
 *
 * @param sinceDays     number of days to look back; {@code 0} means no cut-off (the existing
 *                      export shape). Brigadier bounds the CLI value to 1..365.
 * @param anonymized    whether identities are replaced (plumbing in PR-1; applied in PR-2).
 * @param snapshot      whether a dated snapshot name with generation rotation is used.
 * @param formatVariant output variant; {@code pretty} is the unchanged existing byte shape.
 */
public record ExportOptions(int sinceDays, boolean anonymized, boolean snapshot, String formatVariant) {
    /** Maximum value of the {@code since <days>} child literal (F-150-88, D-150-291). */
    public static final int MAX_SINCE_DAYS = 365;
    /** The options used by every pre-existing export command invocation. */
    public static final ExportOptions DEFAULT = new ExportOptions(0, false, false, "pretty");
    /** Options for a dated snapshot with no other changes. */
    public static final ExportOptions SNAPSHOT = new ExportOptions(0, false, true, "pretty");

    public ExportOptions {
        sinceDays = Math.max(0, Math.min(MAX_SINCE_DAYS, sinceDays));
        if (formatVariant == null || formatVariant.isBlank()) {
            formatVariant = "pretty";
        }
    }

    public ExportOptions withSinceDays(int days) {
        return new ExportOptions(days, anonymized, snapshot, formatVariant);
    }

    public ExportOptions withAnonymized(boolean value) {
        return new ExportOptions(sinceDays, value, snapshot, formatVariant);
    }

    public ExportOptions withSnapshot(boolean value) {
        return new ExportOptions(sinceDays, anonymized, value, formatVariant);
    }

    /** PR-4 (F-150-100/101): selects the JSON/CSV variant without adding a fifth field. */
    public ExportOptions withFormatVariant(String value) {
        return new ExportOptions(sinceDays, anonymized, snapshot, value);
    }

    // -------------------------------------------------- step 7 PR-2: shared data effects

    /** Days are fixed-length UTC days; no Config key is introduced (F-150-91, D-150-291). */
    public static final long DAY_MILLIS = 86_400_000L;
    /** Sentinel meaning "no cut-off": every record, including legacy unknown-epoch ones, is kept. */
    public static final long NO_CUTOFF = Long.MIN_VALUE;
    /** Fixed, world-independent salt; never read from or written to SavedData (F-150-92, D-150-249). */
    public static final String ANONYMIZATION_SALT = "itemmilestonelog-export-anonymization-v1";
    /** Placeholder for every player name in an anonymized export. */
    public static final String ANONYMOUS_NAME = "anonymous";
    /** Marker written at the JSON root so import can reject anonymized files (F-150-92, D-150-292). */
    public static final String ANONYMIZED_MARKER = "anonymized";

    /**
     * Single cut-off calculation for every writer: one {@code now}, one fixed-length day window.
     * Unknown epochs are only excluded when {@code --since} was given (D-150-248).
     */
    public static long cutoffMillis(ExportOptions options, Instant now) {
        if (options == null || options.sinceDays() <= 0 || now == null) {
            return NO_CUTOFF;
        }
        return now.toEpochMilli() - (long) options.sinceDays() * DAY_MILLIS;
    }

    /** True when a record belongs in the shared export window. */
    public static boolean inWindow(long epochMillis, long day, long cutoffMillis) {
        if (cutoffMillis == NO_CUTOFF) {
            return true;
        }
        return epochMillis > 0L && day >= 0L && epochMillis >= cutoffMillis;
    }

    /**
     * One identity transformation for JSON, HTML, CSV, Markdown, matrix and file names: a
     * deterministic UUID string derived from SHA-256(salt + real UUID). No real name or UUID
     * survives, and the same UUID always maps to the same value on every world.
     */
    public static String anonymizedUuid(UUID uuid) {
        if (uuid == null) {
            return "00000000-0000-0000-0000-000000000000";
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((ANONYMIZATION_SALT + ":" + uuid).getBytes(StandardCharsets.UTF_8));
            return UUID.nameUUIDFromBytes(digest).toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required for anonymized exports", e);
        }
    }

    /** Stable, world-independent player name placeholder. */
    public static String anonymizedName() {
        return ANONYMOUS_NAME;
    }

    /** Anonymized player file base: the hash only, with no real name or real UUID. */
    public static String anonymizedFileBase(UUID uuid) {
        return anonymizedUuid(uuid);
    }

    /** Generated-at text shared with the HTML renderer (same zone and format in every format). */
    public static String generatedAt(Instant now, ZoneId zone) {
        return HtmlExportRenderer.formatGeneratedAt(now, zone);
    }

    /** Zone id shared by CSV and JSON; empty or null becomes the UTC default. */
    public static String timeZoneId(ZoneId zone) {
        return zone == null || zone.getId() == null || zone.getId().isBlank() ? "UTC" : zone.getId();
    }
}
