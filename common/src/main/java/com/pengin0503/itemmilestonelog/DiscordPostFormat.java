package com.pengin0503.itemmilestonelog;

/**
 * Immutable set of the step 7 PR-6 Discord presentation options that a payload builder may apply
 * (F-150-105 / F-150-106 / F-150-107 / F-150-108).
 *
 * <p>The record carries configuration values only; it never performs I/O and never reads global
 * state itself. {@link #DEFAULT} is the shipped behaviour: empty templates, the shipped embed
 * field order, and no avatar. Passing {@link #DEFAULT} must produce the byte-identical payload
 * that the mod shipped before PR-6.
 *
 * <p>Must remain Java 17 compatible and free of Minecraft/NeoForge dependencies.
 */
public record DiscordPostFormat(
        String messageTemplate,
        String embedDescriptionTemplate,
        String embedFieldOrder,
        String avatarUrlTemplate,
        String threadNameTemplate,
        boolean avatarAllowed) {

    /** Shipped behaviour: every template empty, default field order, no avatar. */
    public static final DiscordPostFormat DEFAULT = new DiscordPostFormat(
            "", "", DiscordDigestLogic.DEFAULT_EMBED_FIELD_ORDER, "", "", false);

    public DiscordPostFormat {
        messageTemplate = messageTemplate != null ? messageTemplate : "";
        embedDescriptionTemplate = embedDescriptionTemplate != null ? embedDescriptionTemplate : "";
        embedFieldOrder = embedFieldOrder != null ? embedFieldOrder : "";
        avatarUrlTemplate = avatarUrlTemplate != null ? avatarUrlTemplate : "";
        threadNameTemplate = threadNameTemplate != null ? threadNameTemplate : "";
    }

    public boolean hasMessageTemplate() {
        return !messageTemplate.isBlank();
    }

    public boolean hasEmbedDescriptionTemplate() {
        return !embedDescriptionTemplate.isBlank();
    }

    public boolean hasAvatarTemplate() {
        return avatarAllowed && !avatarUrlTemplate.isBlank();
    }

    public boolean hasThreadNameTemplate() {
        return !threadNameTemplate.isBlank();
    }

    /** Returns a copy with the per-player avatar permission applied (privacy gate). */
    public DiscordPostFormat withAvatarAllowed(boolean allowed) {
        return new DiscordPostFormat(
                messageTemplate, embedDescriptionTemplate, embedFieldOrder,
                avatarUrlTemplate, threadNameTemplate, allowed);
    }

    /** Configured field order, normalized to a valid permutation (never blank). */
    public String normalizedEmbedFieldOrder() {
        return DiscordDigestLogic.normalizeEmbedFieldOrder(embedFieldOrder);
    }
}
