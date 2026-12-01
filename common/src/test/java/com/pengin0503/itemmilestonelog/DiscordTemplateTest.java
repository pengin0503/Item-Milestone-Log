package com.pengin0503.itemmilestonelog;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pure-Java tests for the F-150-105 (N75) Discord wording templates. */
class DiscordTemplateTest {
    private static final UUID ALICE_UUID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @Test
    void allSixF7PlaceholdersAreReplacedWithF7NamesAndOrder() {
        DiscordTemplateLogic.Result result = DiscordTemplateLogic.render(
                "%player%|%uuid%|%item%|%count%|%playtime%|%worldfirst%",
                "Alice",
                ALICE_UUID,
                "minecraft:diamond",
                5,
                "1h 00m 00s",
                true);
        assertTrue(result.isReady());
        assertEquals(
                TextEscaping.escapeDiscordMarkdown("Alice|" + ALICE_UUID
                        + "|minecraft:diamond|5|1h 00m 00s|true"),
                result.text());
    }

    @Test
    void blankTemplateIsDisabledAndFallsBackToShippedWording() {
        DiscordTemplateLogic.Result result = DiscordTemplateLogic.render(
                "   ", "Alice", ALICE_UUID, "minecraft:diamond", 1, "0h 00m 00s", false);
        assertEquals(DiscordTemplateLogic.Status.DISABLED, result.status());
        assertFalse(result.isReady());
        assertEquals("shipped wording", DiscordTemplateLogic.orFallback(result, "shipped wording"));
    }

    @Test
    void unsafePlayerNameFallsBackBeforeSubstitution() {
        DiscordTemplateLogic.Result result = DiscordTemplateLogic.render(
                "%player% obtained %item%", "bad name!", ALICE_UUID, "minecraft:diamond", 1, null, false);
        assertEquals(DiscordTemplateLogic.Status.INVALID_PLAYER_NAME, result.status());
        assertNull(result.text());
        assertEquals("shipped wording", DiscordTemplateLogic.orFallback(result, "shipped wording"));
    }

    @Test
    void substitutionHappensBeforeMarkdownEscape() {
        DiscordTemplateLogic.Result result = DiscordTemplateLogic.render(
                "**%player%** \\ %item%", "A_B", ALICE_UUID, "mod:item-name", 1, null, false);
        assertTrue(result.isReady());
        // D-150-275: the whole rendered text is escaped once, so user Markdown cannot survive.
        assertEquals(TextEscaping.escapeDiscordMarkdown("**A_B** \\ mod:item-name"), result.text());
        assertFalse(result.text().contains("**A_B**"));
    }

    @Test
    void nullTemplateIsDisabledAndNullFallbackBecomesEmpty() {
        assertEquals(DiscordTemplateLogic.Status.DISABLED,
                DiscordTemplateLogic.render(null, "Alice", null, null, 0, null, false).status());
        assertEquals("", DiscordTemplateLogic.orFallback(null, null));
    }
}
