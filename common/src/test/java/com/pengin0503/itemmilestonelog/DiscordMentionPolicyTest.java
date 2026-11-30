package com.pengin0503.itemmilestonelog;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pure-Java tests for the F-150-102 (N33) Discord mention-mode policy. */
class DiscordMentionPolicyTest {
    @Test
    void noneIsTheDefaultAndKeepsTheShippedEmptyParseArray() {
        assertEquals("none", DiscordMentionPolicy.NONE);
        assertTrue(DiscordMentionPolicy.isValidMode("none"));
        assertEquals("none", DiscordMentionPolicy.normalizeMode(null));
        assertEquals("none", DiscordMentionPolicy.normalizeMode(""));
        assertEquals("none", DiscordMentionPolicy.normalizeMode("bogus"));
        assertEquals(List.of(), DiscordMentionPolicy.allowedMentionParse("none"));
    }

    @Test
    void hereAndEveryoneAreTheOnlyModesThatChangeAllowedMentions() {
        assertTrue(DiscordMentionPolicy.isValidMode("here"));
        assertTrue(DiscordMentionPolicy.isValidMode("everyone"));
        assertEquals(List.of("here"), DiscordMentionPolicy.allowedMentionParse("here"));
        assertEquals(List.of("everyone"), DiscordMentionPolicy.allowedMentionParse("everyone"));
        assertEquals(List.of(), DiscordMentionPolicy.allowedMentionParse("HERE"));
    }

    @Test
    void optOutGateRunsFirstAndDisablesMentions() {
        assertEquals("everyone", DiscordMentionPolicy.effectiveMode("everyone", true));
        assertEquals("none", DiscordMentionPolicy.effectiveMode("everyone", false));
        assertEquals("none", DiscordMentionPolicy.effectiveMode("here", false));
    }
}
