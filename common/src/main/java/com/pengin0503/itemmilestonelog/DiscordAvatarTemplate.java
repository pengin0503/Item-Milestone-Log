package com.pengin0503.itemmilestonelog;

import java.net.URI;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java rendering and validation for the step 7 PR-6 Discord embed avatar URL template
 * (F-150-107 / N126).
 *
 * <p>Only {@code %uuid%} and {@code %player%} are accepted placeholders; the F7 substitution helper
 * is shared and no second engine is introduced. The rendered URL must be HTTPS and pass the same
 * syntactic host checks as the webhook validator, plus an explicit rejection of loopback,
 * link-local and cloud-metadata addresses. The mod never fetches the avatar: Discord resolves it.
 *
 * <p>Must remain Java 17 compatible and free of Minecraft/NeoForge dependencies.
 */
public final class DiscordAvatarTemplate {
    /** Maximum accepted avatar URL length (UTF-16 code units); longer values fall back. */
    public static final int MAX_URL_CHARS = 2048;

    private static final Pattern PLACEHOLDER = Pattern.compile("%[A-Za-z0-9_]+%");
    private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(?:\\.\\d{1,3}){3}$");

    /** Outcome of rendering one avatar URL template. */
    public enum Status {
        /** No template configured (feature disabled). */
        DISABLED,
        /** Template uses a placeholder other than {@code %uuid%} / {@code %player%}. */
        INVALID_PLACEHOLDER,
        /** Template references {@code %player%} with an unsafe player name. */
        INVALID_PLAYER_NAME,
        /** Rendered value is not an acceptable public HTTPS URL. */
        INVALID_URL,
        /** Rendered value is a usable HTTPS URL. */
        READY
    }

    /** Rendering result; {@code url} is non-null only when {@code status == READY}. */
    public record Result(Status status, String url) {
        public static final Result DISABLED = new Result(Status.DISABLED, null);
        public static final Result INVALID_PLACEHOLDER = new Result(Status.INVALID_PLACEHOLDER, null);
        public static final Result INVALID_PLAYER_NAME = new Result(Status.INVALID_PLAYER_NAME, null);
        public static final Result INVALID_URL = new Result(Status.INVALID_URL, null);

        public static Result ready(String url) {
            return new Result(Status.READY, url);
        }

        public boolean isReady() {
            return status == Status.READY;
        }
    }

    private DiscordAvatarTemplate() {
    }

    /**
     * Renders {@code template} for one player and validates the resulting URL.
     *
     * @param template   configured {@code discordAvatarUrlTemplate} (empty/blank = disabled)
     * @param playerName player name (escaped only in the author name, never in the URL)
     * @param playerUuid player UUID substituted for {@code %uuid%}
     */
    public static Result render(String template, String playerName, UUID playerUuid) {
        if (template == null || template.isBlank()) {
            return Result.DISABLED;
        }
        Matcher matcher = PLACEHOLDER.matcher(template);
        while (matcher.find()) {
            String token = matcher.group();
            if (!MilestoneCommandLogic.PLACEHOLDER_UUID.equals(token)
                    && !MilestoneCommandLogic.PLACEHOLDER_PLAYER.equals(token)) {
                return Result.INVALID_PLACEHOLDER;
            }
        }
        MilestoneCommandLogic.RenderResult rendered = MilestoneCommandLogic.render(
                template, playerName, playerUuid, null, 0, null, false);
        if (rendered.status() == MilestoneCommandLogic.RenderStatus.INVALID_PLAYER_NAME) {
            return Result.INVALID_PLAYER_NAME;
        }
        if (rendered.status() != MilestoneCommandLogic.RenderStatus.READY || rendered.command() == null) {
            return Result.DISABLED;
        }
        String url = rendered.command().trim();
        if (!isValidPublicHttpsUrl(url)) {
            return Result.INVALID_URL;
        }
        return Result.ready(url);
    }

    /**
     * Returns {@code true} when {@code url} is a non-opaque {@code https} URI with a usable host,
     * a valid port range, at most {@link #MAX_URL_CHARS} characters, and no loopback / link-local /
     * metadata address (D-150-278).
     */
    public static boolean isValidPublicHttpsUrl(String url) {
        if (url == null || url.isBlank() || url.length() > MAX_URL_CHARS) {
            return false;
        }
        try {
            URI uri = URI.create(url);
            if (!"https".equalsIgnoreCase(uri.getScheme())
                    || uri.isOpaque()
                    || uri.getHost() == null
                    || uri.getHost().isEmpty()
                    || uri.getPort() > 65535) {
                return false;
            }
            return !isBlockedHost(uri.getHost());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Blocks localhost, loopback, link-local and cloud-metadata hosts without doing DNS lookups. */
    static boolean isBlockedHost(String host) {
        if (host == null) {
            return true;
        }
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.isEmpty()
                || h.equals("localhost")
                || h.endsWith(".localhost")
                || h.equals("metadata")
                || h.equals("metadata.google.internal")) {
            return true;
        }
        if (h.startsWith("[") && h.endsWith("]")) {
            return isBlockedIpv6(h.substring(1, h.length() - 1));
        }
        if (h.indexOf(':') >= 0) {
            return isBlockedIpv6(h);
        }
        if (IPV4.matcher(h).matches()) {
            return isBlockedIpv4(h);
        }
        // Numeric-only hosts are alternate IPv4 spellings (e.g. 2130706433 = 127.0.0.1).
        return h.chars().allMatch(Character::isDigit);
    }

    private static boolean isBlockedIpv4(String host) {
        String[] parts = host.split("\\.");
        if (parts.length != 4) {
            return true;
        }
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            try {
                octets[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                return true;
            }
            if (octets[i] < 0 || octets[i] > 255) {
                return true;
            }
        }
        if (octets[0] == 0 || octets[0] == 127) {
            return true;
        }
        // 169.254.0.0/16 (link-local, includes 169.254.169.254 metadata).
        return octets[0] == 169 && octets[1] == 254;
    }

    private static boolean isBlockedIpv6(String host) {
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.isEmpty() || h.equals("::") || h.equals("::1") || h.equals("0:0:0:0:0:0:0:1")) {
            return true;
        }
        if (h.startsWith("fe8") || h.startsWith("fe9") || h.startsWith("fea") || h.startsWith("feb")) {
            return true;
        }
        int mapped = h.indexOf("::ffff:");
        if (mapped >= 0) {
            String tail = h.substring(mapped + "::ffff:".length());
            if (IPV4.matcher(tail).matches()) {
                return isBlockedIpv4(tail);
            }
        }
        return false;
    }
}
