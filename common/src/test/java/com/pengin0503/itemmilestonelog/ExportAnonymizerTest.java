package com.pengin0503.itemmilestonelog;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** F-150-92 / D-150-249: one deterministic SHA-256-based identity transformation. */
class ExportAnonymizerTest {
    private static final UUID ALICE = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID BOB = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @Test
    void sameUuidAlwaysYieldsTheSameHash() {
        String first = ExportOptions.anonymizedUuid(ALICE);
        assertEquals(first, ExportOptions.anonymizedUuid(ALICE));
        assertEquals(first, ExportOptions.anonymizedUuid(UUID.fromString(ALICE.toString())));
        assertNotEquals(first, ExportOptions.anonymizedUuid(BOB));
        assertFalse(first.contains(ALICE.toString()));
        assertEquals(first.length(), 36, "hash is rendered in canonical UUID form");
    }

    @Test
    void saltIsAFixedConstantAcrossWorlds() {
        assertEquals("itemmilestonelog-export-anonymization-v1", ExportOptions.ANONYMIZATION_SALT);
        String hash = ExportOptions.anonymizedUuid(ALICE);
        String expectedDigest = hash; // recomputed independently below to pin the digest derivation
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((ExportOptions.ANONYMIZATION_SALT + ":" + ALICE)
                            .getBytes(StandardCharsets.UTF_8));
            expectedDigest = UUID.nameUUIDFromBytes(digest).toString();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        assertEquals(expectedDigest, hash);
    }

    @Test
    void namesAndFileNamesNeverLeakTheRealIdentity() {
        assertEquals("anonymous", ExportOptions.anonymizedName());
        assertEquals(ExportOptions.anonymizedUuid(ALICE), ExportOptions.anonymizedFileBase(ALICE));
        assertFalse(ExportOptions.anonymizedFileBase(ALICE).contains("Alice"));
        assertFalse(ExportOptions.anonymizedFileBase(ALICE).contains(ALICE.toString()));
        assertTrue(ExportOptions.anonymizedFileBase(ALICE).endsWith(ExportOptions.anonymizedUuid(ALICE)));
    }
}
