package com.pengin0503.itemmilestonelog;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pure-Java tests for the F-150-107 (N126) Discord avatar URL template. */
class DiscordAvatarTemplateTest {
    private static final UUID ALICE_UUID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @Test
    void blankTemplateDisablesTheFeature() {
        DiscordAvatarTemplate.Result result = DiscordAvatarTemplate.render("  ", "Alice", ALICE_UUID);
        assertEquals(DiscordAvatarTemplate.Status.DISABLED, result.status());
        assertNull(result.url());
    }

    @Test
    void onlyPlayerAndUuidPlaceholdersAreAccepted() {
        DiscordAvatarTemplate.Result ok = DiscordAvatarTemplate.render(
                "https://cdn.example.com/avatar/%uuid%/%player%.png", "Alice_1", ALICE_UUID);
        assertTrue(ok.isReady());
        assertEquals("https://cdn.example.com/avatar/" + ALICE_UUID + "/Alice_1.png", ok.url());

        for (String unsupported : new String[] {"%item%", "%count%", "%playtime%", "%worldfirst%", "%preset%"}) {
            DiscordAvatarTemplate.Result result = DiscordAvatarTemplate.render(
                    "https://cdn.example.com/avatar/" + unsupported + ".png", "Alice", ALICE_UUID);
            assertEquals(DiscordAvatarTemplate.Status.INVALID_PLACEHOLDER, result.status(), unsupported);
        }
    }

    @Test
    void unsafePlayerNameIsRejectedBeforeUrlValidation() {
        DiscordAvatarTemplate.Result result = DiscordAvatarTemplate.render(
                "https://cdn.example.com/avatar/%player%.png", "bad name!", ALICE_UUID);
        assertEquals(DiscordAvatarTemplate.Status.INVALID_PLAYER_NAME, result.status());
    }

    @Test
    void httpsAndPublicHostAreRequired() {
        assertTrue(DiscordAvatarTemplate.isValidPublicHttpsUrl("https://cdn.example.com/avatar/Steve.png"));
        assertFalse(DiscordAvatarTemplate.isValidPublicHttpsUrl("http://cdn.example.com/avatar/Steve.png"));
        assertFalse(DiscordAvatarTemplate.isValidPublicHttpsUrl("https://"));
        assertFalse(DiscordAvatarTemplate.isValidPublicHttpsUrl("https://bad_host/avatar.png"));
        assertFalse(DiscordAvatarTemplate.isValidPublicHttpsUrl(null));
    }

    @Test
    void loopbackLinkLocalAndMetadataAddressesAreRejected() {
        for (String blocked : new String[] {
                "https://localhost/avatar.png",
                "https://foo.localhost/avatar.png",
                "https://127.0.0.1/avatar.png",
                "https://127.1.2.3/avatar.png",
                "https://169.254.169.254/latest/meta-data/",
                "https://[::1]/avatar.png",
                "https://[fe80::1]/avatar.png",
                "https://2130706433/avatar.png",
                "https://metadata.google.internal/avatar.png"}) {
            assertFalse(DiscordAvatarTemplate.isValidPublicHttpsUrl(blocked), blocked);
        }
        assertTrue(DiscordAvatarTemplate.isBlockedHost("LOCALHOST"));
        assertFalse(DiscordAvatarTemplate.isBlockedHost("cdn.example.com"));
    }

    @Test
    void renderedUrlIsEscapedNowhereSoTheUuidAndNameStayIntact() {
        DiscordAvatarTemplate.Result result = DiscordAvatarTemplate.render(
                "https://cdn.example.com/%uuid%/%player%/face.png", "A_B", ALICE_UUID);
        assertTrue(result.isReady());
        assertEquals("https://cdn.example.com/" + ALICE_UUID + "/A_B/face.png", result.url());
        assertFalse(result.url().contains("\\"));
    }

    @Test
    void overlongRenderedUrlIsRejected() {
        String huge = "https://cdn.example.com/" + "a".repeat(DiscordAvatarTemplate.MAX_URL_CHARS);
        assertEquals(DiscordAvatarTemplate.Status.INVALID_URL,
                DiscordAvatarTemplate.render(huge, "Alice", ALICE_UUID).status());
    }
}
