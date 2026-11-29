package com.pengin0503.itemmilestonelog;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** F-150-91 / D-150-248: the single day window used by every export writer. */
class ExportWindowTest {
    private static final Instant NOW = Instant.parse("2026-11-24T12:00:00Z");

    @Test
    void restrictRecordsOnlyWhenSinceIsGiven() {
        long cutoff = ExportOptions.cutoffMillis(ExportOptions.DEFAULT.withSinceDays(7), NOW);
        assertEquals(NOW.toEpochMilli() - 7L * ExportOptions.DAY_MILLIS, cutoff);
        long old = cutoff - 1L;
        long edge = cutoff;
        assertFalse(ExportOptions.inWindow(old, 3L, cutoff));
        assertTrue(ExportOptions.inWindow(edge, 3L, cutoff));
        assertTrue(ExportOptions.inWindow(NOW.toEpochMilli(), 3L, cutoff));

        // Bare export keeps every record, including legacy unknown-epoch ones.
        long noCutoff = ExportOptions.cutoffMillis(ExportOptions.DEFAULT, NOW);
        assertEquals(ExportOptions.NO_CUTOFF, noCutoff);
        assertTrue(ExportOptions.inWindow(0L, -1L, noCutoff));
    }

    @Test
    void unknownEpochAndDayAreExcludedOnlyBySince() {
        long cutoff = ExportOptions.cutoffMillis(ExportOptions.DEFAULT.withSinceDays(30), NOW);
        assertFalse(ExportOptions.inWindow(0L, -1L, cutoff));
        assertFalse(ExportOptions.inWindow(1L, -1L, cutoff));
        assertFalse(ExportOptions.inWindow(0L, 4L, cutoff));
        assertFalse(ExportOptions.inWindow(NOW.toEpochMilli(), -1L, cutoff));
    }

    @Test
    void sinceDaysIsClampedBeforeTheCutOff() {
        long max = ExportOptions.cutoffMillis(new ExportOptions(9999, false, false, "pretty"), NOW);
        assertEquals(NOW.toEpochMilli() - 365L * ExportOptions.DAY_MILLIS, max);
    }
}
