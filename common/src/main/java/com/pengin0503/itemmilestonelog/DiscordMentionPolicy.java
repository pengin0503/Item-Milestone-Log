package com.pengin0503.itemmilestonelog;

import java.util.List;

/**
 * F-150-102 (N33): pure policy for the Discord {@code discordMentionMode} operational knob.
 *
 * <p>The shipped payload always used {@code allowed_mentions.parse = []}. This policy only
 * decides which of the three explicit modes is active; {@code "none"} must keep the original
 * empty array byte-for-byte. Mentions are an explicit operator decision, so the policy is
 * evaluated only after the existing privacy opt-out gate has allowed the post.
 *
 * <p>Must remain Java 17 compatible and free of Minecraft/NeoForge dependencies.
 */
public final class DiscordMentionPolicy {
    /** Default mode: the shipped {@code allowed_mentions.parse = []} behaviour. */
    public static final String NONE = "none";
    /** Allow only an explicit {@code @here} mention present in the post. */
    public static final String HERE = "here";
    /** Allow only an explicit {@code @everyone} mention present in the post. */
    public static final String EVERYONE = "everyone";

    private DiscordMentionPolicy() {
    }

    /** Returns {@code true} for the three supported config values only. */
    public static boolean isValidMode(String mode) {
        return NONE.equals(mode) || HERE.equals(mode) || EVERYONE.equals(mode);
    }

    /** Maps an unset or invalid value to {@link #NONE}; keeps the config parser lenient. */
    public static String normalizeMode(String mode) {
        return isValidMode(mode) ? mode : NONE;
    }

    /**
     * Returns the {@code allowed_mentions.parse} tokens for {@code mode}: an empty list for
     * {@link #NONE} (the shipped payload), or exactly one token for {@link #HERE} /
     * {@link #EVERYONE}.
     */
    public static List<String> allowedMentionParse(String mode) {
        return switch (normalizeMode(mode)) {
            case HERE -> List.of(HERE);
            case EVERYONE -> List.of(EVERYONE);
            default -> List.of();
        };
    }

    /**
     * Applies the privacy gate ordering: when the existing opt-out/scope gate did not allow the
     * post, no mention mode is effective even if the operator configured one.
     */
    public static String effectiveMode(String configuredMode, boolean postAllowed) {
        return postAllowed ? normalizeMode(configuredMode) : NONE;
    }
}
