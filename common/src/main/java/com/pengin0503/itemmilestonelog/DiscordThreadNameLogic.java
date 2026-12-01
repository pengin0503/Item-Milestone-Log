package com.pengin0503.itemmilestonelog;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java rendering for the step 7 PR-6 Discord forum {@code thread_name} template
 * (F-150-108 / N123).
 *
 * <p>The template accepts only {@code %player%}, {@code %item%}, {@code %count%} and
 * {@code %preset%} (D-150-279) and runs through the shared F7 substitution engine with player-name
 * validation. The rendered value is Markdown-escaped and then truncated to Discord's 100-character
 * thread-name limit; {@code thread_name} is a top-level payload sibling of {@code embeds} and is
 * never added to a digest.
 *
 * <p>Must remain Java 17 compatible and free of Minecraft/NeoForge dependencies.
 */
public final class DiscordThreadNameLogic {
    /** Discord forum thread-name limit in UTF-16 code units. */
    public static final int MAX_THREAD_NAME_CHARS = 100;

    private static final Pattern PLACEHOLDER = Pattern.compile("%[A-Za-z0-9_]+%");

    /** Outcome of rendering one thread-name template. */
    public enum Status {
        /** No template configured: no {@code thread_name} field is sent. */
        DISABLED,
        /** Template uses a placeholder outside the four supported names. */
        INVALID_PLACEHOLDER,
        /** Template references {@code %player%} with an unsafe player name. */
        INVALID_PLAYER_NAME,
        /** Template rendered successfully. */
        READY
    }

    /**
     * Rendering result.
     *
     * @param status    outcome
     * @param name      escaped, truncated thread name when ready, else {@code null}
     * @param truncated whether the 100-character cap shortened the escaped name
     */
    public record Result(Status status, String name, boolean truncated) {
        public static final Result DISABLED = new Result(Status.DISABLED, null, false);
        public static final Result INVALID_PLACEHOLDER = new Result(Status.INVALID_PLACEHOLDER, null, false);
        public static final Result INVALID_PLAYER_NAME = new Result(Status.INVALID_PLAYER_NAME, null, false);

        public static Result ready(String name, boolean truncated) {
            return new Result(Status.READY, Objects.requireNonNull(name, "name"), truncated);
        }

        public boolean isReady() {
            return status == Status.READY;
        }
    }

    private DiscordThreadNameLogic() {
    }

    /**
     * Renders {@code template} for one post.
     *
     * @param template   configured {@code discordThreadNameTemplate} (empty/blank = disabled)
     * @param playerName player name substituted for {@code %player%}
     * @param itemId     item / preset label substituted for {@code %item%}
     * @param count      stack count substituted for {@code %count%}
     * @param presetId   preset ID substituted for {@code %preset%}
     */
    public static Result render(
            String template, String playerName, String itemId, int count, String presetId) {
        if (template == null || template.isBlank()) {
            return Result.DISABLED;
        }
        Matcher matcher = PLACEHOLDER.matcher(template);
        while (matcher.find()) {
            String token = matcher.group();
            if (!MilestoneCommandLogic.PLACEHOLDER_PLAYER.equals(token)
                    && !MilestoneCommandLogic.PLACEHOLDER_ITEM.equals(token)
                    && !MilestoneCommandLogic.PLACEHOLDER_COUNT.equals(token)
                    && !MilestoneCommandLogic.PLACEHOLDER_PRESET.equals(token)) {
                return Result.INVALID_PLACEHOLDER;
            }
        }
        Map<String, String> values = new LinkedHashMap<>();
        values.put(MilestoneCommandLogic.PLACEHOLDER_PLAYER, playerName != null ? playerName : "");
        values.put(MilestoneCommandLogic.PLACEHOLDER_ITEM, itemId != null ? itemId : "");
        values.put(MilestoneCommandLogic.PLACEHOLDER_COUNT, Integer.toString(count));
        values.put(MilestoneCommandLogic.PLACEHOLDER_PRESET, presetId != null ? presetId : "");
        MilestoneCommandLogic.RenderResult rendered =
                MilestoneCommandLogic.renderWithPlaceholders(template, playerName, values);
        if (rendered.status() == MilestoneCommandLogic.RenderStatus.INVALID_PLAYER_NAME) {
            return Result.INVALID_PLAYER_NAME;
        }
        if (rendered.status() != MilestoneCommandLogic.RenderStatus.READY || rendered.command() == null) {
            return Result.DISABLED;
        }
        String escaped = TextEscaping.escapeDiscordMarkdown(rendered.command());
        boolean truncated = escaped.length() > MAX_THREAD_NAME_CHARS;
        return Result.ready(TextEscaping.truncateUtf16(escaped, MAX_THREAD_NAME_CHARS), truncated);
    }
}
