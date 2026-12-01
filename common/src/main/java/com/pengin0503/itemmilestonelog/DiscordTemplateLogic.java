package com.pengin0503.itemmilestonelog;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Pure-Java rendering for the step 7 PR-6 Discord wording templates (F-150-105).
 *
 * <p>The mod's existing F7 placeholder engine ({@link MilestoneCommandLogic#render}) is reused
 * unchanged: the six F7 placeholders ({@code %player%}, {@code %uuid%}, {@code %item%},
 * {@code %count%}, {@code %playtime%}, {@code %worldfirst%}) keep their names and meaning. The
 * rendered text is then Markdown-escaped, so the required order substitution &rarr; escape &rarr;
 * truncation holds (D-150-275); callers apply the format-specific length cap afterwards.
 *
 * <p>An empty/blank template, or one that fails the shared player-name validation, falls back to
 * the shipped localized wording. The template body is never included in any warning.
 *
 * <p>Must remain Java 17 compatible and free of Minecraft/NeoForge dependencies.
 */
public final class DiscordTemplateLogic {
    /** Substitution outcome for one Discord wording template. */
    public enum Status {
        /** No custom template configured: use the shipped localized wording. */
        DISABLED,
        /** The template is configured but references {@code %player%} with an unsafe name. */
        INVALID_PLAYER_NAME,
        /** The template rendered successfully. */
        READY
    }

    /** Rendering result; {@code text} is Markdown-escaped but not truncated. */
    public record Result(Status status, String text) {
        public static final Result DISABLED = new Result(Status.DISABLED, null);
        public static final Result INVALID_PLAYER_NAME = new Result(Status.INVALID_PLAYER_NAME, null);

        public static Result ready(String text) {
            return new Result(Status.READY, Objects.requireNonNull(text, "text"));
        }

        public boolean isReady() {
            return status == Status.READY;
        }
    }

    private DiscordTemplateLogic() {
    }

    /**
     * Renders one configured Discord wording template with the F7 placeholder table.
     *
     * @param template   configured template (empty/blank = feature disabled)
     * @param playerName player name substituted for {@code %player%}; validated when referenced
     * @param playerUuid player UUID substituted for {@code %uuid%} (may be {@code null})
     * @param itemId     item ID substituted for {@code %item%} (may be {@code null})
     * @param count      stack count substituted for {@code %count%}
     * @param playtime   formatted playtime substituted for {@code %playtime%} (may be {@code null})
     * @param worldFirst value substituted for {@code %worldfirst%}
     * @return the escaped rendered text, or a non-ready fallback result
     */
    public static Result render(
            String template,
            String playerName,
            UUID playerUuid,
            String itemId,
            int count,
            String playtime,
            boolean worldFirst) {
        MilestoneCommandLogic.RenderResult rendered = MilestoneCommandLogic.render(
                template,
                playerName,
                playerUuid,
                itemId,
                count,
                playtime,
                worldFirst);
        if (rendered.status() == MilestoneCommandLogic.RenderStatus.DISABLED) {
            return Result.DISABLED;
        }
        if (rendered.status() == MilestoneCommandLogic.RenderStatus.INVALID_PLAYER_NAME) {
            return Result.INVALID_PLAYER_NAME;
        }
        if (rendered.status() != MilestoneCommandLogic.RenderStatus.READY || rendered.command() == null) {
            return Result.DISABLED;
        }
        return Result.ready(TextEscaping.escapeDiscordMarkdown(rendered.command()));
    }

    /**
     * Returns {@code fallback} when {@code result} is not ready, otherwise the escaped rendered
     * text. This is the single fallback point used by every Discord wording builder.
     */
    public static String orFallback(Result result, String fallback) {
        return result != null && result.isReady() ? result.text() : (fallback != null ? fallback : "");
    }

    /** Immutable placeholder table used by the F-150-105 templates (six F7 names, F7 order). */
    public static Map<String, String> f7Placeholders(
            String playerName,
            UUID playerUuid,
            String itemId,
            int count,
            String playtime,
            boolean worldFirst) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put(MilestoneCommandLogic.PLACEHOLDER_PLAYER, playerName != null ? playerName : "");
        values.put(MilestoneCommandLogic.PLACEHOLDER_UUID, playerUuid != null ? playerUuid.toString() : "");
        values.put(MilestoneCommandLogic.PLACEHOLDER_ITEM, itemId != null ? itemId : "");
        values.put(MilestoneCommandLogic.PLACEHOLDER_COUNT, Integer.toString(count));
        values.put(MilestoneCommandLogic.PLACEHOLDER_PLAYTIME, playtime != null ? playtime : "");
        values.put(MilestoneCommandLogic.PLACEHOLDER_WORLD_FIRST, Boolean.toString(worldFirst));
        return values;
    }
}
