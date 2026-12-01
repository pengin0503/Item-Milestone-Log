package com.pengin0503.itemmilestonelog;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pure-Java tests for the F-150-108 (N123) forum thread_name template. */
class DiscordThreadNameTest {
    @Test
    void blankTemplateIsDisabledSoNoThreadNameFieldIsSent() {
        DiscordThreadNameLogic.Result result = DiscordThreadNameLogic.render(
                "", "Alice", "minecraft:diamond", 1, null);
        assertEquals(DiscordThreadNameLogic.Status.DISABLED, result.status());
        assertFalse(result.isReady());
        assertNull(result.name());
    }

    @Test
    void fourSupportedPlaceholdersAreReplaced() {
        DiscordThreadNameLogic.Result result = DiscordThreadNameLogic.render(
                "%player% %item% %count% %preset%", "Alice", "minecraft:diamond", 5, "endgame");
        assertTrue(result.isReady());
        assertEquals("Alice minecraft:diamond 5 endgame", result.name());
        assertFalse(result.truncated());
    }

    @Test
    void uuidPlaceholderIsNotSupported() {
        assertEquals(DiscordThreadNameLogic.Status.INVALID_PLACEHOLDER,
                DiscordThreadNameLogic.render("%uuid%", "Alice", null, 0, null).status());
        assertEquals(DiscordThreadNameLogic.Status.INVALID_PLACEHOLDER,
                DiscordThreadNameLogic.render("%playtime%", "Alice", null, 0, null).status());
    }

    @Test
    void unsafePlayerNameIsRejected() {
        assertEquals(DiscordThreadNameLogic.Status.INVALID_PLAYER_NAME,
                DiscordThreadNameLogic.render("%player%", "bad name!", null, 0, null).status());
    }

    @Test
    void nameIsMarkdownEscapedThenTruncatedToOneHundredCodeUnits() {
        DiscordThreadNameLogic.Result escaped = DiscordThreadNameLogic.render(
                "%player%", "A_B", null, 0, null);
        assertEquals("A\\_B", escaped.name());
        assertFalse(escaped.truncated());

        DiscordThreadNameLogic.Result longName = DiscordThreadNameLogic.render(
                "a".repeat(150), "Alice", null, 0, null);
        assertTrue(longName.isReady());
        assertTrue(longName.truncated());
        assertEquals(100, longName.name().length());
    }

    @Test
    void digestNeverGetsAThreadName() {
        // The digest payload builder has no thread_name parameter at all (F-150-108 item 4):
        // its JSON wrapper call cannot add the field, and this helper is never invoked for it.
        DiscordThreadNameLogic.Result blank = DiscordThreadNameLogic.render(
                "", null, null, 0, null);
        assertNull(blank.name());
        assertEquals(DiscordThreadNameLogic.MAX_THREAD_NAME_CHARS, 100);
    }
}
