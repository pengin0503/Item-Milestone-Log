package com.pengin0503.itemmilestonelog;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.pengin0503.itemmilestonelog.api.MilestoneRecord;
import com.pengin0503.itemmilestonelog.api.TargetKey;
import com.pengin0503.itemmilestonelog.api.WorldFirstRecord;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import javax.annotation.Nullable;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;

/**
 * Asynchronous Discord webhook sender for milestone notifications.
 *
 * <p>Uses a dedicated single-thread executor and {@link HttpClient} so server ticks
 * are never blocked. The configured webhook URL is treated as a secret and is never
 * printed to logs, chat, or exception messages.
 */
public final class DiscordNotifier {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final int QUEUE_CAPACITY = 100;
    /**
     * SF-10: bounded window given to the stop-time flush before {@code shutdownNow}. Keeping this
     * in seconds preserves the order of magnitude of the old 2 s termination wait.
     */
    static final long STOP_DELIVERY_WINDOW_MILLIS = 5_000L;

    /** SF-10: every rejected or discarded post is counted so drops are observable. */
    private static final AtomicLong DROPPED_POSTS = new AtomicLong();

    static final int COLOR_NORMAL = 0x3498DB;
    static final int COLOR_WORLD_FIRST = 0xF1C40F;
    static final int COLOR_PRESET_COMPLETED = 0x2ECC71;
    /** F-150-103 (N34): colour for normal record posts matching an important target. */
    static final int COLOR_HIGHLIGHTED = 0xE67E22;

    /** Discord Execute Webhook message flag: suppress push and desktop notifications (F53). */
    static final int SUPPRESS_NOTIFICATIONS = 1 << 12;

    static final int EMBED_TITLE_MAX_CHARS = 256;
    static final int EMBED_FIELD_NAME_MAX_CHARS = 256;
    static final int EMBED_FIELD_VALUE_MAX_CHARS = 1024;
    static final int EMBED_FOOTER_MAX_CHARS = 2048;
    /** F-150-107 (N126): Discord's embed author-name limit. */
    static final int EMBED_AUTHOR_NAME_MAX_CHARS = 256;
    static final int EMBED_DESCRIPTION_MAX_CHARS = NotificationGrouping.DISCORD_EMBED_DESCRIPTION_MAX_CHARS;
    static final int PLAIN_CONTENT_MAX_CHARS = NotificationGrouping.DISCORD_PLAIN_MAX_CHARS;

    /** Single milestone record entry passed to grouped Discord notifications (F27). */
    public record MilestoneEntry(TargetKey target, MilestoneRecord record, boolean worldFirst) {
    }

    record HttpPostResult(int statusCode, @Nullable String retryAfterHeader) {
    }

    @FunctionalInterface
    interface HttpPostTransport {
        HttpPostResult post(URI uri, String json) throws Exception;
    }

    @FunctionalInterface
    interface RetrySleeper {
        void sleep(long millis) throws InterruptedException;
    }

    @FunctionalInterface
    interface DestinationSender {
        void send(DiscordRouting.Destination destination, URI uri, String json);
    }

    /**
     * step 7 PR-8 (F-150-111): identifies the player/record behind a payload so a resend can
     * re-evaluate opt-out and scope, and carries the persisted entry when the task is itself a
     * resend (so its outcome updates the queue instead of enqueueing a duplicate).
     */
    private record RetryContext(
            @Nullable UUID playerUuid,
            boolean worldFirst,
            @Nullable DiscordRetryQueue.Entry entry) {
    }

    /**
     * Per-destination delivery state (F46): each configured webhook destination keeps its own
     * F35 dead-webhook tracker and F39 env-warning deduplication state while sharing the single
     * sender thread, HTTP client, and payload builders.
     */
    static final class DestinationState {
        final DiscordRouting.Destination destination;
        final DiscordDeliveryPolicy.DeadWebhookTracker deadWebhooks =
                new DiscordDeliveryPolicy.DeadWebhookTracker();
        final DiscordWebhookUrl.EnvWarnTracker envWarnings =
                new DiscordWebhookUrl.EnvWarnTracker();

        DestinationState(DiscordRouting.Destination destination) {
            this.destination = destination;
        }

        void reset() {
            deadWebhooks.reset();
            envWarnings.reset();
        }
    }

    /**
     * Outcome of resolving one webhook destination: {@code resolved} indicates whether the URL
     * resolved to a valid HTTPS URI (used for F46 routing), while {@code deliverableUri} is
     * non-null only when the resolved URL is also not suppressed by F35 dead-webhook state.
     */
    record DestinationResolution(
            DiscordRouting.Destination destination,
            boolean resolved,
            @Nullable URI deliverableUri) {
        static DestinationResolution empty(DiscordRouting.Destination destination) {
            return new DestinationResolution(destination, false, null);
        }
    }

    /** Snapshot of both Discord webhook destinations for flushing a batch of records. */
    record ResolvedDestinations(
            DestinationResolution main,
            DestinationResolution worldFirst) {
        static final ResolvedDestinations NONE = new ResolvedDestinations(
                DestinationResolution.empty(DiscordRouting.Destination.MAIN),
                DestinationResolution.empty(DiscordRouting.Destination.WORLD_FIRST));
    }

    private static final DestinationState MAIN_STATE =
            new DestinationState(DiscordRouting.Destination.MAIN);
    private static final DestinationState WORLD_FIRST_STATE =
            new DestinationState(DiscordRouting.Destination.WORLD_FIRST);
    private static final AtomicBoolean TEST_IN_PROGRESS = new AtomicBoolean(false);
    private static final DiscordDigestLogic.TickThrottler DIGEST_THROTTLER =
            new DiscordDigestLogic.TickThrottler();

    /** Volatile so completion callbacks can check liveness without contending with shutdown(). */
    private static volatile ExecutorService executor;
    private static HttpClient httpClient;
    /** step 7 PR-8 (F-150-111): per-session persisted retry queue; null before server start. */
    @Nullable
    private static volatile DiscordRetryQueue retryQueue;
    private static boolean retryLoadSubmitted;

    private DiscordNotifier() {
    }

    /** SF-10: total posts rejected or discarded since the last test reset. */
    static long droppedPostCount() {
        return DROPPED_POSTS.get();
    }

    /**
     * F-150-53 (N147): read-only snapshot of the private bounded send queue for {@code admin debug}.
     * Reads the existing executor's queue size only; no metric infrastructure, event subscription,
     * enqueue, flush or state change is introduced. Returns 0 before the sender is started.
     */
    static int pendingSendCount() {
        ExecutorService exec = executor;
        return exec instanceof ThreadPoolExecutor pool ? pool.getQueue().size() : 0;
    }

    static void resetDropCountForTest() {
        DROPPED_POSTS.set(0);
    }

    private static void noteDropped(String reason, int count) {
        if (count <= 0) {
            return;
        }
        long total = DROPPED_POSTS.addAndGet(count);
        ItemMilestoneLog.LOGGER.warn("[ItemMilestoneLog] Discord dropped {} post(s) ({}; total dropped: {})",
                count, reason, total);
    }

    /** MN-3: false once the sender has been shut down (or was never started). */
    static boolean isExecutorAlive() {
        ExecutorService exec = executor;
        return exec != null && !exec.isShutdown() && !exec.isTerminated();
    }

    static DestinationState stateFor(DiscordRouting.Destination destination) {
        return destination == DiscordRouting.Destination.WORLD_FIRST ? WORLD_FIRST_STATE : MAIN_STATE;
    }

    /**
     * Shared decision function for per-player Discord opt-out (F45).
     *
     * <p>Combines {@link Config#ALLOW_DISCORD_OPT_OUT} with the player's
     * {@link MilestoneData.PlayerData#excludeFromDiscord} preference. Every Discord send site
     * for player records (single posts, F27 grouped queueing/flushing, and F19 preset
     * completion posts) must gate on this function.
     */
    public static boolean shouldPostToDiscord(@Nullable MilestoneData.PlayerData playerData) {
        return shouldPostToDiscord(Config.ALLOW_DISCORD_OPT_OUT.get(), playerData);
    }

    /**
     * Shared decision function for per-player Discord opt-out (F45) by player UUID.
     * Does not create {@link MilestoneData.PlayerData} if absent.
     */
    public static boolean shouldPostToDiscord(@Nullable MilestoneData data, @Nullable UUID playerId) {
        return shouldPostToDiscord(Config.ALLOW_DISCORD_OPT_OUT.get(), data, playerId);
    }

    static boolean shouldPostToDiscord(boolean allowDiscordOptOut, @Nullable MilestoneData.PlayerData playerData) {
        return DiscordDeliveryPolicy.shouldPostToDiscord(
                allowDiscordOptOut,
                playerData != null && playerData.excludeFromDiscord);
    }

    static boolean shouldPostToDiscord(
            boolean allowDiscordOptOut,
            @Nullable MilestoneData data,
            @Nullable UUID playerId) {
        MilestoneData.PlayerData pd = (data != null && playerId != null) ? data.playerOrNull(playerId) : null;
        return shouldPostToDiscord(allowDiscordOptOut, pd);
    }

    /**
     * F53: returns {@code true} iff a single milestone record post should emit
     * {@code "flags": SUPPRESS_NOTIFICATIONS} (normal records only; never world firsts).
     */
    static boolean shouldSuppressRecordNotifications(boolean silentRecords, boolean worldFirst) {
        return silentRecords && !worldFirst;
    }

    /**
     * F53: returns {@code true} iff a grouped milestone batch (F27) contains no world first and
     * should emit {@code "flags": SUPPRESS_NOTIFICATIONS}.
     */
    static boolean shouldSuppressGroupedNotifications(
            boolean silentRecords,
            @Nullable List<MilestoneEntry> entries) {
        if (!silentRecords || entries == null || entries.isEmpty()) {
            return false;
        }
        for (MilestoneEntry entry : entries) {
            if (entry != null && entry.worldFirst()) {
                return false;
            }
        }
        return true;
    }

    public static void notifyMilestone(
            @Nullable MilestoneData.PlayerData playerData,
            String playerName,
            TargetKey target,
            MilestoneRecord record,
            boolean worldFirst) {
        notifyMilestone(playerData, playerName, target, record, worldFirst, null);
    }

    /**
     * step 7 PR-6 (F-150-107): same as above but carries the player UUID so an enabled
     * {@code discordAvatarUrlTemplate} can render the embed author (D-150-297).
     */
    public static void notifyMilestone(
            @Nullable MilestoneData.PlayerData playerData,
            String playerName,
            TargetKey target,
            MilestoneRecord record,
            boolean worldFirst,
            @Nullable UUID playerUuid) {
        notifyMilestone(playerData, playerName, target, record, worldFirst, playerUuid, 0L);
    }

    /**
     * F-150-109 (N124): same as above but carries the matching world-first record's epoch so the
     * normal post can append one time-delta line. {@code 0} means "unknown / not available" and
     * leaves the payload unchanged.
     */
    public static void notifyMilestone(
            @Nullable MilestoneData.PlayerData playerData,
            String playerName,
            TargetKey target,
            MilestoneRecord record,
            boolean worldFirst,
            @Nullable UUID playerUuid,
            long worldFirstEpochMillis) {
        if (!shouldPostToDiscord(playerData)) {
            return;
        }
        // F-150-104 (N201): fourth gate, immediately after the existing opt-out gate and before
        // routing. World-first records are never excluded.
        if (DiscordDeliveryPolicy.isExcluded(worldFirst, target, Config.discordExcludeTargets())) {
            return;
        }
        boolean highlighted = DiscordDeliveryPolicy.isHighlighted(
                worldFirst, target, Config.discordHighlightTargets());
        notifyMilestone(
                Config.ALLOW_DISCORD_OPT_OUT.get(),
                playerData,
                Config.DISCORD_WEBHOOK_URL.get(),
                Config.discordWorldFirstWebhookUrl(),
                System::getenv,
                Config.DISCORD_NOTIFY_SCOPE.get(),
                playerName,
                target,
                DiscordNotifier::serverItemDisplayName,
                record,
                worldFirst,
                Config.displayTimeZone(),
                Config.DISCORD_USE_EMBEDS.get(),
                Config.DISCORD_LANGUAGE.get(),
                Config.discordSilentRecords(),
                highlighted,
                Config.discordMentionMode(),
                Config.discordPostFormat().withAvatarAllowed(avatarAllowed(playerData)),
                playerUuid,
                msg -> ItemMilestoneLog.LOGGER.warn(msg),
                (dest, uri, json) -> enqueueSend(dest, uri, json, playerUuid, worldFirst),
                worldFirstEpochMillis);
    }

    /** F-150-107 (N126) privacy gate: an opted-out player never gets a face URL (D-150-297). */
    private static boolean avatarAllowed(@Nullable MilestoneData.PlayerData playerData) {
        return playerData == null || !playerData.excludeFromDiscord;
    }

    /** Re-applies the F-150-107 privacy gate at every dispatch layer (defence in depth). */
    private static DiscordPostFormat withPrivacy(
            @Nullable DiscordPostFormat format, @Nullable MilestoneData.PlayerData playerData) {
        DiscordPostFormat effective = format != null ? format : DiscordPostFormat.DEFAULT;
        return effective.withAvatarAllowed(effective.avatarAllowed() && avatarAllowed(playerData));
    }

    /**
     * Testable F46-routed single milestone dispatch helper (defaults {@code silentRecords} to {@code false}).
     *
     * @return {@code true} if a message was handed to {@code sender}, {@code false} if suppressed
     */
    static boolean notifyMilestone(
            boolean allowDiscordOptOut,
            @Nullable MilestoneData.PlayerData playerData,
            @Nullable String mainConfiguredUrl,
            @Nullable String worldFirstConfiguredUrl,
            Function<String, String> envLookup,
            String notifyScope,
            String playerName,
            TargetKey target,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            Consumer<String> warnLogger,
            DestinationSender sender) {
        return notifyMilestone(
                allowDiscordOptOut,
                playerData,
                mainConfiguredUrl,
                worldFirstConfiguredUrl,
                envLookup,
                notifyScope,
                playerName,
                target,
                itemDisplayNameResolver,
                record,
                worldFirst,
                zone,
                useEmbeds,
                language,
                false,
                warnLogger,
                sender);
    }

    /**
     * Testable F46 + F53 single milestone dispatch helper.
     *
     * @return {@code true} if a message was handed to {@code sender}, {@code false} if suppressed
     */
    static boolean notifyMilestone(
            boolean allowDiscordOptOut,
            @Nullable MilestoneData.PlayerData playerData,
            @Nullable String mainConfiguredUrl,
            @Nullable String worldFirstConfiguredUrl,
            Function<String, String> envLookup,
            String notifyScope,
            String playerName,
            TargetKey target,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            boolean silentRecords,
            Consumer<String> warnLogger,
            DestinationSender sender) {
        return notifyMilestone(
                allowDiscordOptOut, playerData, mainConfiguredUrl, worldFirstConfiguredUrl, envLookup,
                notifyScope, playerName, target, itemDisplayNameResolver, record, worldFirst, zone,
                useEmbeds, language, silentRecords, false, DiscordMentionPolicy.NONE, warnLogger, sender);
    }

    static boolean notifyMilestone(
            boolean allowDiscordOptOut,
            @Nullable MilestoneData.PlayerData playerData,
            @Nullable String mainConfiguredUrl,
            @Nullable String worldFirstConfiguredUrl,
            Function<String, String> envLookup,
            String notifyScope,
            String playerName,
            TargetKey target,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            boolean silentRecords,
            boolean highlighted,
            String mentionMode,
            Consumer<String> warnLogger,
            DestinationSender sender) {
        return notifyMilestone(
                allowDiscordOptOut, playerData, mainConfiguredUrl, worldFirstConfiguredUrl, envLookup,
                notifyScope, playerName, target, itemDisplayNameResolver, record, worldFirst, zone,
                useEmbeds, language, silentRecords, highlighted, mentionMode,
                DiscordPostFormat.DEFAULT, null, warnLogger, sender);
    }

    /** step 7 PR-6: F-150-105/106/107/108 formatting options plus the player UUID for the avatar. */
    static boolean notifyMilestone(
            boolean allowDiscordOptOut,
            @Nullable MilestoneData.PlayerData playerData,
            @Nullable String mainConfiguredUrl,
            @Nullable String worldFirstConfiguredUrl,
            Function<String, String> envLookup,
            String notifyScope,
            String playerName,
            TargetKey target,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            boolean silentRecords,
            boolean highlighted,
            String mentionMode,
            DiscordPostFormat format,
            @Nullable UUID playerUuid,
            Consumer<String> warnLogger,
            DestinationSender sender) {
        return notifyMilestone(
                allowDiscordOptOut, playerData, mainConfiguredUrl, worldFirstConfiguredUrl, envLookup,
                notifyScope, playerName, target, itemDisplayNameResolver, record, worldFirst, zone,
                useEmbeds, language, silentRecords, highlighted, mentionMode, format, playerUuid,
                warnLogger, sender, 0L);
    }

    /**
     * F-150-109 (N124): same dispatch with the matching world-first epoch appended. A non-positive
     * value keeps the shipped payload (no delta line).
     */
    static boolean notifyMilestone(
            boolean allowDiscordOptOut,
            @Nullable MilestoneData.PlayerData playerData,
            @Nullable String mainConfiguredUrl,
            @Nullable String worldFirstConfiguredUrl,
            Function<String, String> envLookup,
            String notifyScope,
            String playerName,
            TargetKey target,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            boolean silentRecords,
            boolean highlighted,
            String mentionMode,
            DiscordPostFormat format,
            @Nullable UUID playerUuid,
            Consumer<String> warnLogger,
            DestinationSender sender,
            long worldFirstEpochMillis) {
        if (!shouldPostToDiscord(allowDiscordOptOut, playerData)) {
            return false;
        }
        if (!worldFirst && "world_first".equals(notifyScope)) {
            return false;
        }
        DestinationResolution wfRes = worldFirst
                ? resolveDestination(DiscordRouting.Destination.WORLD_FIRST, worldFirstConfiguredUrl, envLookup, warnLogger)
                : DestinationResolution.empty(DiscordRouting.Destination.WORLD_FIRST);
        DestinationResolution mainRes = (!worldFirst || !wfRes.resolved())
                ? resolveDestination(DiscordRouting.Destination.MAIN, mainConfiguredUrl, envLookup, warnLogger)
                : DestinationResolution.empty(DiscordRouting.Destination.MAIN);
        DiscordRouting.Destination dest = DiscordRouting.routeRecord(
                worldFirst, mainRes.resolved(), wfRes.resolved(), notifyScope);
        if (dest == null) {
            return false;
        }
        URI uri = dest == DiscordRouting.Destination.WORLD_FIRST
                ? wfRes.deliverableUri()
                : mainRes.deliverableUri();
        if (uri == null) {
            return false;
        }
        String itemDisplayName = useEmbeds && itemDisplayNameResolver != null
                ? itemDisplayNameResolver.apply(target)
                : null;
        boolean suppressNotifications = shouldSuppressRecordNotifications(silentRecords, worldFirst);
        DiscordPostFormat effective = withPrivacy(format, playerData);
        warnInvalidTemplates(
                effective, playerName, playerUuid, target, record, worldFirst, null, language, warnLogger);
        String json = buildSinglePayloadJson(
                playerName, target, itemDisplayName, record, worldFirst, zone, useEmbeds, language,
                suppressNotifications, highlighted, mentionMode, effective, playerUuid,
                worldFirstEpochMillis);
        if (json.isEmpty()) {
            return false;
        }
        sender.send(dest, uri, json);
        sendGenericWebhook(
                envLookup,
                json,
                buildSinglePlainTextContent(
                        playerName, target, record, worldFirst, zone, language,
                        highlighted, effective, playerUuid, worldFirstEpochMillis),
                new GenericWebhookPayload.Record(
                        playerName, target.itemId(), target.count(), worldFirst, record.epochMillis()),
                warnLogger);
        return true;
    }

    /**
     * Sends a single milestone notification directly to a pre-resolved F46 destination
     * (used when flushing individual items from a pre-routed F27 batch).
     */
    static void notifyMilestoneToDestination(
            @Nullable MilestoneData.PlayerData playerData,
            String playerName,
            TargetKey target,
            MilestoneRecord record,
            boolean worldFirst,
            @Nullable DestinationResolution destination) {
        notifyMilestoneToDestination(playerData, playerName, target, record, worldFirst, destination, null);
    }

    /** step 7 PR-6 (F-150-107): UUID-carrying overload used by the F27 flush path. */
    static void notifyMilestoneToDestination(
            @Nullable MilestoneData.PlayerData playerData,
            String playerName,
            TargetKey target,
            MilestoneRecord record,
            boolean worldFirst,
            @Nullable DestinationResolution destination,
            @Nullable UUID playerUuid) {
        if (!shouldPostToDiscord(playerData) || destination == null || destination.deliverableUri() == null) {
            return;
        }
        // F-150-104 (N201): filter remains after the gate, even for a pre-routed batch.
        if (DiscordDeliveryPolicy.isExcluded(worldFirst, target, Config.discordExcludeTargets())) {
            return;
        }
        boolean highlighted = DiscordDeliveryPolicy.isHighlighted(
                worldFirst, target, Config.discordHighlightTargets());
        notifyMilestoneToDestination(
                Config.ALLOW_DISCORD_OPT_OUT.get(),
                playerData,
                playerName,
                target,
                DiscordNotifier::serverItemDisplayName,
                record,
                worldFirst,
                Config.displayTimeZone(),
                Config.DISCORD_USE_EMBEDS.get(),
                Config.DISCORD_LANGUAGE.get(),
                Config.discordSilentRecords(),
                highlighted,
                Config.discordMentionMode(),
                destination,
                Config.discordPostFormat().withAvatarAllowed(avatarAllowed(playerData)),
                playerUuid,
                (dest, uri, json) -> enqueueSend(dest, uri, json, playerUuid, worldFirst));
    }

    /**
     * Testable F46 + F53 helper for sending an individual record to a pre-resolved destination.
     *
     * @return {@code true} if a message was handed to {@code sender}, {@code false} if suppressed
     */
    static boolean notifyMilestoneToDestination(
            boolean allowDiscordOptOut,
            @Nullable MilestoneData.PlayerData playerData,
            String playerName,
            TargetKey target,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            boolean silentRecords,
            @Nullable DestinationResolution destination,
            DestinationSender sender) {
        return notifyMilestoneToDestination(
                allowDiscordOptOut, playerData, playerName, target, itemDisplayNameResolver, record,
                worldFirst, zone, useEmbeds, language, silentRecords, false,
                DiscordMentionPolicy.NONE, destination, sender);
    }

    static boolean notifyMilestoneToDestination(
            boolean allowDiscordOptOut,
            @Nullable MilestoneData.PlayerData playerData,
            String playerName,
            TargetKey target,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            boolean silentRecords,
            boolean highlighted,
            String mentionMode,
            @Nullable DestinationResolution destination,
            DestinationSender sender) {
        return notifyMilestoneToDestination(
                allowDiscordOptOut, playerData, playerName, target, itemDisplayNameResolver, record,
                worldFirst, zone, useEmbeds, language, silentRecords, highlighted, mentionMode,
                destination, DiscordPostFormat.DEFAULT, null, sender);
    }

    /** step 7 PR-6: F-150-105/106/107/108 formatting options plus the player UUID for the avatar. */
    static boolean notifyMilestoneToDestination(
            boolean allowDiscordOptOut,
            @Nullable MilestoneData.PlayerData playerData,
            String playerName,
            TargetKey target,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            boolean silentRecords,
            boolean highlighted,
            String mentionMode,
            @Nullable DestinationResolution destination,
            DiscordPostFormat format,
            @Nullable UUID playerUuid,
            DestinationSender sender) {
        if (!shouldPostToDiscord(allowDiscordOptOut, playerData)
                || destination == null || destination.deliverableUri() == null) {
            return false;
        }
        String itemDisplayName = useEmbeds && itemDisplayNameResolver != null
                ? itemDisplayNameResolver.apply(target)
                : null;
        boolean suppressNotifications = shouldSuppressRecordNotifications(silentRecords, worldFirst);
        DiscordPostFormat effective = withPrivacy(format, playerData);
        warnInvalidTemplates(
                effective, playerName, playerUuid, target, record, worldFirst, null, language,
                msg -> ItemMilestoneLog.LOGGER.warn(msg));
        String json = buildSinglePayloadJson(
                playerName, target, itemDisplayName, record, worldFirst, zone, useEmbeds, language,
                suppressNotifications, highlighted, mentionMode, effective, playerUuid);
        if (json.isEmpty()) {
            return false;
        }
        sender.send(destination.destination(), destination.deliverableUri(), json);
        sendGenericWebhook(
                System::getenv,
                json,
                buildSinglePlainTextContent(
                        playerName, target, record, worldFirst, zone, language,
                        !worldFirst && highlighted, effective, playerUuid),
                new GenericWebhookPayload.Record(
                        playerName, target.itemId(), target.count(), worldFirst, record.epochMillis()),
                msg -> ItemMilestoneLog.LOGGER.warn(msg));
        return true;
    }

    /**
     * Sends a single grouped Discord notification for multiple simultaneous milestone records (F27)
     * to the primary webhook. {@code entries} must already be filtered for the destination and
     * sorted in {@link TargetKey} order.
     */
    public static void notifyMilestonesGrouped(
            @Nullable MilestoneData.PlayerData playerData,
            String playerName,
            List<MilestoneEntry> entries) {
        notifyMilestonesGrouped(playerData, playerName, entries, null);
    }

    /** step 7 PR-6 (F-150-107): UUID-carrying overload for the avatar template. */
    public static void notifyMilestonesGrouped(
            @Nullable MilestoneData.PlayerData playerData,
            String playerName,
            List<MilestoneEntry> entries,
            @Nullable UUID playerUuid) {
        if (!shouldPostToDiscord(playerData) || entries == null || entries.isEmpty()) {
            return;
        }
        DestinationResolution main = resolveDestination(
                DiscordRouting.Destination.MAIN,
                Config.DISCORD_WEBHOOK_URL.get(),
                System::getenv,
                msg -> ItemMilestoneLog.LOGGER.warn(msg));
        notifyMilestonesGroupedToDestination(playerData, playerName, entries, main, playerUuid);
    }

    /**
     * Sends a grouped Discord notification directly to a pre-resolved F46 destination (F27 + F46).
     */
    static void notifyMilestonesGroupedToDestination(
            @Nullable MilestoneData.PlayerData playerData,
            String playerName,
            List<MilestoneEntry> entries,
            @Nullable DestinationResolution destination) {
        notifyMilestonesGroupedToDestination(playerData, playerName, entries, destination, null);
    }

    /** step 7 PR-6 (F-150-107): UUID-carrying overload used by the F27 flush path. */
    static void notifyMilestonesGroupedToDestination(
            @Nullable MilestoneData.PlayerData playerData,
            String playerName,
            List<MilestoneEntry> entries,
            @Nullable DestinationResolution destination,
            @Nullable UUID playerUuid) {
        if (!shouldPostToDiscord(playerData)
                || entries == null || entries.isEmpty()
                || destination == null || destination.deliverableUri() == null) {
            return;
        }
        // F-150-104 (N201): filter each entry after the gate; world-first entries remain.
        List<MilestoneEntry> filtered = excludeEntries(entries, Config.discordExcludeTargets());
        if (filtered.isEmpty()) {
            return;
        }
        boolean anyWorldFirst = anyWorldFirst(filtered);
        boolean highlighted = DiscordDeliveryPolicy.shouldHighlightGrouped(
                anyWorldFirst, anyTargetMatches(filtered, Config.discordHighlightTargets()));
        notifyMilestonesGroupedToDestination(
                Config.ALLOW_DISCORD_OPT_OUT.get(),
                playerData,
                playerName,
                filtered,
                Config.displayTimeZone(),
                Config.DISCORD_USE_EMBEDS.get(),
                Config.DISCORD_LANGUAGE.get(),
                Config.discordSilentRecords(),
                highlighted,
                Config.discordMaxTargetsPerPost(),
                Config.discordMentionMode(),
                DiscordNotifier::serverItemDisplayName,
                destination,
                Config.discordPostFormat().withAvatarAllowed(avatarAllowed(playerData)),
                playerUuid,
                (dest, uri, json) -> enqueueSend(dest, uri, json, playerUuid, anyWorldFirst));
    }

    private static List<MilestoneEntry> excludeEntries(List<MilestoneEntry> entries, List<String> excludeTargets) {
        if (entries == null || entries.isEmpty() || excludeTargets == null || excludeTargets.isEmpty()) {
            return entries != null ? entries : List.of();
        }
        List<MilestoneEntry> kept = new ArrayList<>(entries.size());
        for (MilestoneEntry entry : entries) {
            if (entry == null) {
                continue;
            }
            if (!DiscordDeliveryPolicy.isExcluded(entry.worldFirst(), entry.target(), excludeTargets)) {
                kept.add(entry);
            }
        }
        return kept;
    }

    private static boolean anyWorldFirst(List<MilestoneEntry> entries) {
        for (MilestoneEntry entry : entries) {
            if (entry != null && entry.worldFirst()) {
                return true;
            }
        }
        return false;
    }

    private static boolean anyTargetMatches(List<MilestoneEntry> entries, List<String> configuredTargets) {
        for (MilestoneEntry entry : entries) {
            if (entry != null && DiscordDeliveryPolicy.matchesAnyTarget(entry.target(), configuredTargets)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Testable F27 + F46 + F53 helper for sending a grouped batch to a pre-resolved destination.
     *
     * @return {@code true} if a message was handed to {@code sender}, {@code false} if suppressed
     */
    static boolean notifyMilestonesGroupedToDestination(
            boolean allowDiscordOptOut,
            @Nullable MilestoneData.PlayerData playerData,
            String playerName,
            List<MilestoneEntry> entries,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            boolean silentRecords,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            @Nullable DestinationResolution destination,
            DestinationSender sender) {
        return notifyMilestonesGroupedToDestination(
                allowDiscordOptOut, playerData, playerName, entries, zone, useEmbeds, language,
                silentRecords, false, NotificationGrouping.DISCORD_MAX_LINES,
                DiscordMentionPolicy.NONE, itemDisplayNameResolver, destination, sender);
    }

    static boolean notifyMilestonesGroupedToDestination(
            boolean allowDiscordOptOut,
            @Nullable MilestoneData.PlayerData playerData,
            String playerName,
            List<MilestoneEntry> entries,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            boolean silentRecords,
            boolean highlighted,
            int maxTargetsPerPost,
            String mentionMode,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            @Nullable DestinationResolution destination,
            DestinationSender sender) {
        return notifyMilestonesGroupedToDestination(
                allowDiscordOptOut, playerData, playerName, entries, zone, useEmbeds, language,
                silentRecords, highlighted, maxTargetsPerPost, mentionMode, itemDisplayNameResolver,
                destination, DiscordPostFormat.DEFAULT, null, sender);
    }

    /** step 7 PR-6: F-150-105/106/107/108 formatting options plus the player UUID for the avatar. */
    static boolean notifyMilestonesGroupedToDestination(
            boolean allowDiscordOptOut,
            @Nullable MilestoneData.PlayerData playerData,
            String playerName,
            List<MilestoneEntry> entries,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            boolean silentRecords,
            boolean highlighted,
            int maxTargetsPerPost,
            String mentionMode,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            @Nullable DestinationResolution destination,
            DiscordPostFormat format,
            @Nullable UUID playerUuid,
            DestinationSender sender) {
        if (!shouldPostToDiscord(allowDiscordOptOut, playerData)
                || entries == null || entries.isEmpty()
                || destination == null || destination.deliverableUri() == null) {
            return false;
        }
        boolean suppressNotifications = shouldSuppressGroupedNotifications(silentRecords, entries);
        String json = buildGroupedPayloadJson(
                playerName, entries, zone, useEmbeds, language, itemDisplayNameResolver,
                suppressNotifications, highlighted, maxTargetsPerPost, mentionMode,
                withPrivacy(format, playerData), playerUuid);
        if (json.isEmpty()) {
            return false;
        }
        sender.send(destination.destination(), destination.deliverableUri(), json);
        sendGenericWebhook(
                System::getenv,
                json,
                buildGroupedPlainTextContent(
                        playerName, entries, zone, language,
                        DiscordDeliveryPolicy.shouldHighlightGrouped(anyWorldFirst(entries), highlighted),
                        maxTargetsPerPost),
                null,
                msg -> ItemMilestoneLog.LOGGER.warn(msg));
        return true;
    }

    /**
     * Resolves only the Discord webhook destinations that could receive records from a queued
     * F27 batch with the given normal/world-first composition and {@code discordNotifyScope}.
     */
    static ResolvedDestinations resolveDestinationsForBatch(
            boolean anyNormal,
            boolean anyWorldFirst,
            String discordScope) {
        return resolveDestinationsForBatch(
                anyNormal,
                anyWorldFirst,
                discordScope,
                Config.DISCORD_WEBHOOK_URL.get(),
                Config.discordWorldFirstWebhookUrl(),
                System::getenv,
                msg -> ItemMilestoneLog.LOGGER.warn(msg));
    }

    static ResolvedDestinations resolveDestinationsForBatch(
            boolean anyNormal,
            boolean anyWorldFirst,
            String discordScope,
            @Nullable String mainConfiguredUrl,
            @Nullable String worldFirstConfiguredUrl,
            Function<String, String> envLookup,
            Consumer<String> warnLogger) {
        DestinationResolution wf = anyWorldFirst
                ? resolveDestination(DiscordRouting.Destination.WORLD_FIRST, worldFirstConfiguredUrl, envLookup, warnLogger)
                : DestinationResolution.empty(DiscordRouting.Destination.WORLD_FIRST);
        boolean needMain = (anyNormal && !"world_first".equals(discordScope))
                || (anyWorldFirst && !wf.resolved());
        DestinationResolution main = needMain
                ? resolveDestination(DiscordRouting.Destination.MAIN, mainConfiguredUrl, envLookup, warnLogger)
                : DestinationResolution.empty(DiscordRouting.Destination.MAIN);
        return new ResolvedDestinations(main, wf);
    }

    /**
     * Posts a preset completion notification to Discord (F19) when
     * {@link Config#DISCORD_NOTIFY_PRESET_COMPLETION} is enabled and the primary webhook is configured.
     * Independent of {@code announcePresetCompletion} and {@code discordNotifyScope};
     * always uses {@link Config#DISCORD_WEBHOOK_URL} (never F46's world-first webhook) and
     * respects per-player opt-out via {@link #shouldPostToDiscord(MilestoneData.PlayerData)} (F45).
     */
    public static void notifyPresetCompletion(
            @Nullable MilestoneData.PlayerData playerData,
            String playerName,
            @Nullable Presets.PresetDefinition preset,
            long epochMillis) {
        if (!Config.DISCORD_NOTIFY_PRESET_COMPLETION.get()) {
            return;
        }
        notifyPresetCompletion(
                true,
                Config.ALLOW_DISCORD_OPT_OUT.get(),
                playerData,
                Config.DISCORD_WEBHOOK_URL.get(),
                System::getenv,
                playerName,
                preset,
                epochMillis,
                Config.DISCORD_USE_EMBEDS.get(),
                Config.DISCORD_LANGUAGE.get(),
                Config.discordMentionMode(),
                Config.discordPostFormat(),
                msg -> ItemMilestoneLog.LOGGER.warn(msg),
                (uri, json) -> enqueueSend(DiscordRouting.Destination.MAIN, uri, json));
    }

    /**
     * Testable dispatch helper for F19 preset completion notifications.
     *
     * @return {@code true} if a message was handed to {@code sender}, {@code false} if suppressed
     */
    static boolean notifyPresetCompletion(
            boolean notifyPresetCompletion,
            boolean allowDiscordOptOut,
            @Nullable MilestoneData.PlayerData playerData,
            @Nullable String configuredUrl,
            Function<String, String> envLookup,
            String playerName,
            @Nullable Presets.PresetDefinition preset,
            long epochMillis,
            boolean useEmbeds,
            String language,
            Consumer<String> warnLogger,
            BiConsumer<URI, String> sender) {
        return notifyPresetCompletion(
                notifyPresetCompletion, allowDiscordOptOut, playerData, configuredUrl, envLookup,
                playerName, preset, epochMillis, useEmbeds, language, DiscordMentionPolicy.NONE,
                warnLogger, sender);
    }

    static boolean notifyPresetCompletion(
            boolean notifyPresetCompletion,
            boolean allowDiscordOptOut,
            @Nullable MilestoneData.PlayerData playerData,
            @Nullable String configuredUrl,
            Function<String, String> envLookup,
            String playerName,
            @Nullable Presets.PresetDefinition preset,
            long epochMillis,
            boolean useEmbeds,
            String language,
            String mentionMode,
            Consumer<String> warnLogger,
            BiConsumer<URI, String> sender) {
        return notifyPresetCompletion(
                notifyPresetCompletion, allowDiscordOptOut, playerData, configuredUrl, envLookup,
                playerName, preset, epochMillis, useEmbeds, language, mentionMode,
                DiscordPostFormat.DEFAULT, warnLogger, sender);
    }

    /** step 7 PR-6 (F-150-105/108): preset posts reuse the wording/thread-name options only. */
    static boolean notifyPresetCompletion(
            boolean notifyPresetCompletion,
            boolean allowDiscordOptOut,
            @Nullable MilestoneData.PlayerData playerData,
            @Nullable String configuredUrl,
            Function<String, String> envLookup,
            String playerName,
            @Nullable Presets.PresetDefinition preset,
            long epochMillis,
            boolean useEmbeds,
            String language,
            String mentionMode,
            DiscordPostFormat format,
            Consumer<String> warnLogger,
            BiConsumer<URI, String> sender) {
        if (!notifyPresetCompletion || preset == null) {
            return false;
        }
        if (!shouldPostToDiscord(allowDiscordOptOut, playerData)) {
            return false;
        }
        URI uri = resolveWebhookUri(configuredUrl, envLookup, warnLogger);
        if (uri == null) {
            return false;
        }
        String json = buildPresetCompletionPayloadJson(
                playerName, preset, epochMillis, useEmbeds, language, mentionMode,
                format != null ? format : DiscordPostFormat.DEFAULT);
        if (json.isEmpty()) {
            return false;
        }
        sender.accept(uri, json);
        sendGenericWebhook(
                envLookup,
                json,
                buildPresetCompletionPlainTextContent(playerName, preset, language),
                null,
                warnLogger);
        return true;
    }

    private static String serverItemDisplayName(TargetKey target) {
        String name = MilestoneService.targetDisplayName(target).getString();
        return (name == null || name.isEmpty()) ? target.formatDisplayId() : name;
    }

    /**
     * Pure payload builder for a single milestone Discord notification (F4 + F18).
     */
    static String buildSinglePayloadJson(
            String playerName,
            TargetKey target,
            @Nullable String itemDisplayName,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            boolean useEmbeds,
            String language) {
        return buildSinglePayloadJson(
                playerName, target, itemDisplayName, record, worldFirst, zone, useEmbeds, language, false);
    }

    /**
     * Pure payload builder for a single milestone Discord notification (F4 + F18 + F53).
     * {@code suppressNotifications} only takes effect when {@code worldFirst} is {@code false}.
     */
    static String buildSinglePayloadJson(
            String playerName,
            TargetKey target,
            @Nullable String itemDisplayName,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            boolean suppressNotifications) {
        return buildSinglePayloadJson(
                playerName, target, itemDisplayName, record, worldFirst, zone, useEmbeds, language,
                suppressNotifications, false, DiscordMentionPolicy.NONE);
    }

    static String buildSinglePayloadJson(
            String playerName,
            TargetKey target,
            @Nullable String itemDisplayName,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            boolean suppressNotifications,
            boolean highlighted,
            String mentionMode) {
        return buildSinglePayloadJson(
                playerName, target, itemDisplayName, record, worldFirst, zone, useEmbeds, language,
                suppressNotifications, highlighted, mentionMode, DiscordPostFormat.DEFAULT, null);
    }

    /** step 7 PR-6: single-record payload with the F-150-105/106/107/108 options applied. */
    static String buildSinglePayloadJson(
            String playerName,
            TargetKey target,
            @Nullable String itemDisplayName,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            boolean suppressNotifications,
            boolean highlighted,
            String mentionMode,
            DiscordPostFormat format,
            @Nullable UUID playerUuid) {
        return buildSinglePayloadJson(
                playerName, target, itemDisplayName, record, worldFirst, zone, useEmbeds, language,
                suppressNotifications, highlighted, mentionMode, format, playerUuid, 0L);
    }

    /**
     * F-150-109 (N124): single-record payload with the matching world-first epoch. A non-positive
     * epoch leaves the payload unchanged.
     */
    static String buildSinglePayloadJson(
            String playerName,
            TargetKey target,
            @Nullable String itemDisplayName,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            boolean suppressNotifications,
            boolean highlighted,
            String mentionMode,
            DiscordPostFormat format,
            @Nullable UUID playerUuid,
            long worldFirstEpochMillis) {
        if (target == null || record == null) {
            return "";
        }
        DiscordPostFormat effective = format != null ? format : DiscordPostFormat.DEFAULT;
        boolean suppress = shouldSuppressRecordNotifications(suppressNotifications, worldFirst);
        boolean highlight = !worldFirst && highlighted;
        if (useEmbeds) {
            String displayName = (itemDisplayName != null && !itemDisplayName.isEmpty())
                    ? itemDisplayName
                    : target.formatDisplayId();
            return buildSingleEmbedJson(
                    playerName, displayName, record, worldFirst, zone, language, suppress, highlight,
                    mentionMode, effective, playerUuid, target, worldFirstEpochMillis);
        }
        return buildPlainTextJson(
                buildSinglePlainTextContent(
                        playerName, target, record, worldFirst, zone, language, highlight,
                        effective, playerUuid, worldFirstEpochMillis),
                suppress, mentionMode, threadNameFor(effective, playerName, target.itemId(),
                        target.count(), null));
    }

    static String buildSinglePlainTextContent(
            String playerName,
            TargetKey target,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            String language) {
        return buildSinglePlainTextContent(playerName, target, record, worldFirst, zone, language, false);
    }

    static String buildSinglePlainTextContent(
            String playerName,
            TargetKey target,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            String language,
            boolean highlighted) {
        return buildSinglePlainTextContent(
                playerName, target, record, worldFirst, zone, language, highlighted,
                DiscordPostFormat.DEFAULT, null);
    }

    static String buildSinglePlainTextContent(
            String playerName,
            TargetKey target,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            String language,
            boolean highlighted,
            DiscordPostFormat format,
            @Nullable UUID playerUuid) {
        return buildSinglePlainTextContent(
                playerName, target, record, worldFirst, zone, language, highlighted, format, playerUuid, 0L);
    }

    /**
     * F-150-109 (N124): appends one world-first time-delta line to a normal single post. The line
     * is only rendered when no custom wording template replaced the shipped content, which keeps
     * D-150-299's "the template can remove it" contract. World-first posts never get the line.
     */
    static String buildSinglePlainTextContent(
            String playerName,
            TargetKey target,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            String language,
            boolean highlighted,
            DiscordPostFormat format,
            @Nullable UUID playerUuid,
            long worldFirstEpochMillis) {
        String escapedName = TextEscaping.escapeDiscordMarkdown(playerName != null ? playerName : "");
        String escapedItem = TextEscaping.escapeDiscordMarkdown(target.formatDisplayId());
        String formattedTime = Playtime.formatRecord(record, zone);
        String key = worldFirst
                ? "discord.itemmilestonelog.world_first"
                : "discord.itemmilestonelog.recorded";
        String content = ServerLang.formatForLang(language, key, escapedName, escapedItem, formattedTime);
        DiscordPostFormat effective = format != null ? format : DiscordPostFormat.DEFAULT;
        boolean templateUsed = effective.hasMessageTemplate();
        if (templateUsed) {
            // D-150-275: substitution happens before escape/truncation; the helper escapes.
            content = DiscordTemplateLogic.orFallback(
                    DiscordTemplateLogic.render(
                            effective.messageTemplate(), playerName, playerUuid,
                            target.itemId(), target.count(), formattedTime, worldFirst),
                    content);
        }
        String deltaLine = templateUsed
                ? null
                : worldFirstDeltaLine(language, record, worldFirst, worldFirstEpochMillis);
        if (deltaLine != null) {
            content = content + "\n" + deltaLine;
        }
        if (highlighted) {
            content = highlightMarker(language) + content;
        }
        return TextEscaping.truncateUtf16(content, PLAIN_CONTENT_MAX_CHARS);
    }

    /**
     * F-150-109 (N124): renders the optional trailing delta line. Returns {@code null} for
     * world-first posts, unknown epochs and a zero difference so callers append nothing.
     */
    @Nullable
    private static String worldFirstDeltaLine(
            String language, MilestoneRecord record, boolean worldFirst, long worldFirstEpochMillis) {
        if (worldFirst || record == null || worldFirstEpochMillis <= 0L) {
            return null;
        }
        long deltaMillis = RankingStatsModel.worldFirstDeltaMillis(record.epochMillis(), worldFirstEpochMillis);
        if (deltaMillis <= 0L) {
            return null;
        }
        long ticks = Math.min(Integer.MAX_VALUE, deltaMillis / 50L);
        return ServerLang.formatForLang(
                language, "discord.itemmilestonelog.time_delta", Playtime.format((int) ticks));
    }

    private static String highlightMarker(String language) {
        return ServerLang.formatForLang(language, "message.itemmilestonelog.discord_highlight_marker");
    }

    static String buildSingleEmbedJson(
            String playerName,
            String itemDisplayName,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            String language) {
        return buildSingleEmbedJson(playerName, itemDisplayName, record, worldFirst, zone, language, false);
    }

    static String buildSingleEmbedJson(
            String playerName,
            String itemDisplayName,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            String language,
            boolean suppressNotifications) {
        return buildSingleEmbedJson(
                playerName, itemDisplayName, record, worldFirst, zone, language, suppressNotifications,
                false, DiscordMentionPolicy.NONE);
    }

    static String buildSingleEmbedJson(
            String playerName,
            String itemDisplayName,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            String language,
            boolean suppressNotifications,
            boolean highlighted,
            String mentionMode) {
        return buildSingleEmbedJson(
                playerName, itemDisplayName, record, worldFirst, zone, language, suppressNotifications,
                highlighted, mentionMode, DiscordPostFormat.DEFAULT, null, null);
    }

    /** step 7 PR-6: single-record embed with F-150-105/106/107/108 formatting options. */
    static String buildSingleEmbedJson(
            String playerName,
            String itemDisplayName,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            String language,
            boolean suppressNotifications,
            boolean highlighted,
            String mentionMode,
            DiscordPostFormat format,
            @Nullable UUID playerUuid,
            @Nullable TargetKey target) {
        return buildSingleEmbedJson(
                playerName, itemDisplayName, record, worldFirst, zone, language, suppressNotifications,
                highlighted, mentionMode, format, playerUuid, target, 0L);
    }

    /**
     * F-150-109 (N124): appends one world-first time-delta line to the embed description. As with
     * the plain-text builder, a configured description template replaces the whole wording and
     * therefore suppresses the automatic line (D-150-299).
     */
    static String buildSingleEmbedJson(
            String playerName,
            String itemDisplayName,
            MilestoneRecord record,
            boolean worldFirst,
            ZoneId zone,
            String language,
            boolean suppressNotifications,
            boolean highlighted,
            String mentionMode,
            DiscordPostFormat format,
            @Nullable UUID playerUuid,
            @Nullable TargetKey target,
            long worldFirstEpochMillis) {
        String safeName = playerName != null ? playerName : "";
        String safeItem = itemDisplayName != null ? itemDisplayName : "";
        String escapedName = TextEscaping.escapeDiscordMarkdown(safeName);
        String escapedItem = TextEscaping.escapeDiscordMarkdown(safeItem);
        DiscordPostFormat effective = format != null ? format : DiscordPostFormat.DEFAULT;

        String title = TextEscaping.truncateUtf16(safeItem, EMBED_TITLE_MAX_CHARS);
        String descKey = worldFirst
                ? "discord.itemmilestonelog.embed.world_first"
                : "discord.itemmilestonelog.embed.recorded";
        String description = TextEscaping.truncateUtf16(
                ServerLang.formatForLang(language, descKey, escapedName, escapedItem),
                EMBED_DESCRIPTION_MAX_CHARS);
        boolean templateUsed = effective.hasEmbedDescriptionTemplate() && target != null;
        if (templateUsed) {
            // D-150-275: substitution before escape/truncation (the helper escapes).
            description = TextEscaping.truncateUtf16(
                    DiscordTemplateLogic.orFallback(
                            DiscordTemplateLogic.render(
                                    effective.embedDescriptionTemplate(), playerName, playerUuid,
                                    target.itemId(), target.count(),
                                    Playtime.formatRecord(record, zone), worldFirst),
                            description),
                    EMBED_DESCRIPTION_MAX_CHARS);
        }
        String deltaLine = templateUsed
                ? null
                : worldFirstDeltaLine(language, record, worldFirst, worldFirstEpochMillis);
        if (deltaLine != null) {
            description = TextEscaping.truncateUtf16(
                    description + "\n" + deltaLine, EMBED_DESCRIPTION_MAX_CHARS);
        }
        int color = worldFirst ? COLOR_WORLD_FIRST
                : (highlighted ? COLOR_HIGHLIGHTED : COLOR_NORMAL);

        JsonObject embed = buildRecordEmbed(title, description, color, safeName, record, zone, language);
        applyEmbedFieldOrder(embed, record, effective.normalizedEmbedFieldOrder());
        applyEmbedAuthor(embed, safeName, playerUuid, effective);
        return buildEmbedsJson(
                embed, shouldSuppressRecordNotifications(suppressNotifications, worldFirst), mentionMode,
                threadNameFor(effective, playerName,
                        target != null ? target.itemId() : null,
                        target != null ? target.count() : 0, null));
    }

    /**
     * Pure payload builder for grouped Discord notifications (F27), defaulting to plain-text mode.
     */
    static String buildGroupedPayloadJson(String playerName, List<MilestoneEntry> entries, ZoneId zone) {
        return buildGroupedPayloadJson(
                playerName, entries, zone, false, ServerLang.DEFAULT_LANG, TargetKey::formatDisplayId, false);
    }

    /**
     * Pure payload builder for grouped Discord notifications (F4 + F18 + F27).
     */
    static String buildGroupedPayloadJson(
            String playerName,
            List<MilestoneEntry> entries,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver) {
        return buildGroupedPayloadJson(
                playerName, entries, zone, useEmbeds, language, itemDisplayNameResolver, false);
    }

    /**
     * Pure payload builder for grouped Discord notifications (F4 + F18 + F27 + F53).
     * {@code suppressNotifications} only takes effect when {@code entries} contains no world first.
     */
    static String buildGroupedPayloadJson(
            String playerName,
            List<MilestoneEntry> entries,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            boolean suppressNotifications) {
        return buildGroupedPayloadJson(
                playerName, entries, zone, useEmbeds, language, itemDisplayNameResolver,
                suppressNotifications, false, NotificationGrouping.DISCORD_MAX_LINES,
                DiscordMentionPolicy.NONE);
    }

    static String buildGroupedPayloadJson(
            String playerName,
            List<MilestoneEntry> entries,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            boolean suppressNotifications,
            boolean highlighted,
            int maxTargetsPerPost,
            String mentionMode) {
        return buildGroupedPayloadJson(
                playerName, entries, zone, useEmbeds, language, itemDisplayNameResolver,
                suppressNotifications, highlighted, maxTargetsPerPost, mentionMode,
                DiscordPostFormat.DEFAULT, null);
    }

    /** step 7 PR-6: grouped payload with the F-150-105/106/107/108 options applied. */
    static String buildGroupedPayloadJson(
            String playerName,
            List<MilestoneEntry> entries,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            boolean suppressNotifications,
            boolean highlighted,
            int maxTargetsPerPost,
            String mentionMode,
            DiscordPostFormat format,
            @Nullable UUID playerUuid) {
        if (entries == null || entries.isEmpty()) {
            return "";
        }
        DiscordPostFormat effective = format != null ? format : DiscordPostFormat.DEFAULT;
        boolean suppress = shouldSuppressGroupedNotifications(suppressNotifications, entries);
        boolean highlight = DiscordDeliveryPolicy.shouldHighlightGrouped(anyWorldFirst(entries), highlighted);
        TargetKey first = entries.get(0).target();
        if (useEmbeds) {
            return buildGroupedEmbedJson(
                    playerName, entries, zone, language, itemDisplayNameResolver, suppress,
                    highlight, maxTargetsPerPost, mentionMode, effective, playerUuid);
        }
        String content = buildGroupedPlainTextContent(
                playerName, entries, zone, language, highlight, maxTargetsPerPost);
        if (content.isEmpty()) {
            return "";
        }
        return buildPlainTextJson(content, suppress, mentionMode,
                threadNameFor(effective, playerName, first != null ? first.itemId() : null,
                        first != null ? first.count() : 0, null));
    }

    static String buildGroupedPlainTextContent(
            String playerName,
            List<MilestoneEntry> entries,
            ZoneId zone,
            String language) {
        return buildGroupedPlainTextContent(
                playerName, entries, zone, language, false, NotificationGrouping.DISCORD_MAX_LINES);
    }

    static String buildGroupedPlainTextContent(
            String playerName,
            List<MilestoneEntry> entries,
            ZoneId zone,
            String language,
            boolean highlighted,
            int maxTargetsPerPost) {
        if (entries == null || entries.isEmpty()) {
            return "";
        }
        String escapedName = TextEscaping.escapeDiscordMarkdown(playerName != null ? playerName : "");
        String formattedTime = Playtime.formatRecord(entries.get(0).record(), zone);
        String header = ServerLang.formatForLang(
                language, "discord.itemmilestonelog.recorded_group", escapedName, entries.size(), formattedTime);
        List<String> itemLines = new ArrayList<>(entries.size());
        for (MilestoneEntry entry : entries) {
            String escapedItem = TextEscaping.escapeDiscordMarkdown(entry.target().formatDisplayId());
            String lineKey = entry.worldFirst()
                    ? "discord.itemmilestonelog.group_line_world_first"
                    : "discord.itemmilestonelog.group_line";
            itemLines.add(ServerLang.formatForLang(language, lineKey, escapedItem));
        }
        String body = NotificationGrouping.assembleDiscordBody(
                header,
                itemLines,
                remaining -> ServerLang.formatForLang(language, "discord.itemmilestonelog.digest.more", remaining),
                NotificationGrouping.normalizeDiscordMaxTargets(maxTargetsPerPost),
                PLAIN_CONTENT_MAX_CHARS);
        return highlighted ? highlightMarker(language) + body : body;
    }

    static String buildGroupedEmbedJson(
            String playerName,
            List<MilestoneEntry> entries,
            ZoneId zone,
            String language,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver) {
        return buildGroupedEmbedJson(playerName, entries, zone, language, itemDisplayNameResolver, false);
    }

    static String buildGroupedEmbedJson(
            String playerName,
            List<MilestoneEntry> entries,
            ZoneId zone,
            String language,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            boolean suppressNotifications) {
        return buildGroupedEmbedJson(
                playerName, entries, zone, language, itemDisplayNameResolver, suppressNotifications,
                false, NotificationGrouping.DISCORD_MAX_LINES, DiscordMentionPolicy.NONE);
    }

    static String buildGroupedEmbedJson(
            String playerName,
            List<MilestoneEntry> entries,
            ZoneId zone,
            String language,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            boolean suppressNotifications,
            boolean highlighted,
            int maxTargetsPerPost,
            String mentionMode) {
        return buildGroupedEmbedJson(
                playerName, entries, zone, language, itemDisplayNameResolver, suppressNotifications,
                highlighted, maxTargetsPerPost, mentionMode, DiscordPostFormat.DEFAULT, null);
    }

    /** step 7 PR-6: grouped embed with the F-150-105/106/107/108 options applied. */
    static String buildGroupedEmbedJson(
            String playerName,
            List<MilestoneEntry> entries,
            ZoneId zone,
            String language,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            boolean suppressNotifications,
            boolean highlighted,
            int maxTargetsPerPost,
            String mentionMode,
            DiscordPostFormat format,
            @Nullable UUID playerUuid) {
        if (entries == null || entries.isEmpty()) {
            return "";
        }
        DiscordPostFormat effective = format != null ? format : DiscordPostFormat.DEFAULT;
        String safeName = playerName != null ? playerName : "";
        Function<TargetKey, String> resolver = itemDisplayNameResolver != null
                ? itemDisplayNameResolver
                : TargetKey::formatDisplayId;

        boolean anyWorldFirst = false;
        List<String> itemLines = new ArrayList<>(entries.size());
        for (MilestoneEntry entry : entries) {
            if (entry.worldFirst()) {
                anyWorldFirst = true;
            }
            String resolved = resolver.apply(entry.target());
            String displayName = (resolved != null && !resolved.isEmpty())
                    ? resolved
                    : entry.target().formatDisplayId();
            String escapedItem = TextEscaping.escapeDiscordMarkdown(displayName);
            String lineKey = entry.worldFirst()
                    ? "discord.itemmilestonelog.group_line_world_first"
                    : "discord.itemmilestonelog.group_line";
            itemLines.add(ServerLang.formatForLang(language, lineKey, escapedItem));
        }

        String title = TextEscaping.truncateUtf16(
                ServerLang.formatForLang(language, "discord.itemmilestonelog.embed.group_title",
                        safeName, entries.size()),
                EMBED_TITLE_MAX_CHARS);
        String description = NotificationGrouping.assembleDiscordBody(
                null,
                itemLines,
                remaining -> ServerLang.formatForLang(language, "discord.itemmilestonelog.digest.more", remaining),
                NotificationGrouping.normalizeDiscordMaxTargets(maxTargetsPerPost),
                EMBED_DESCRIPTION_MAX_CHARS);
        int color = anyWorldFirst ? COLOR_WORLD_FIRST
                : (highlighted ? COLOR_HIGHLIGHTED : COLOR_NORMAL);

        JsonObject embed = buildRecordEmbed(
                title, description, color, safeName, entries.get(0).record(), zone, language);
        applyEmbedFieldOrder(embed, entries.get(0).record(), effective.normalizedEmbedFieldOrder());
        applyEmbedAuthor(embed, safeName, playerUuid, effective);
        TargetKey first = entries.get(0).target();
        return buildEmbedsJson(embed, suppressNotifications && !anyWorldFirst, mentionMode,
                threadNameFor(effective, playerName, first != null ? first.itemId() : null,
                        first != null ? first.count() : 0, null));
    }

    private static JsonObject buildRecordEmbed(
            String title,
            String description,
            int color,
            String playerName,
            MilestoneRecord record,
            ZoneId zone,
            String language) {
        JsonObject embed = new JsonObject();
        embed.addProperty("title", TextEscaping.truncateUtf16(title, EMBED_TITLE_MAX_CHARS));
        embed.addProperty("description", TextEscaping.truncateUtf16(description, EMBED_DESCRIPTION_MAX_CHARS));
        embed.addProperty("color", color);

        JsonArray fields = new JsonArray();
        fields.add(buildInlineField(
                ServerLang.formatForLang(language, "discord.itemmilestonelog.field.playtime"),
                Playtime.format(record.playTicks())));
        if (record.hasDay()) {
            fields.add(buildInlineField(
                    ServerLang.formatForLang(language, "discord.itemmilestonelog.field.day"),
                    String.valueOf(record.day() + 1L)));
        }
        if (record.hasEpoch()) {
            fields.add(buildInlineField(
                    ServerLang.formatForLang(language, "discord.itemmilestonelog.field.date"),
                    Playtime.formatDate(record.epochMillis(), zone)));
        }
        embed.add("fields", fields);

        if (playerName != null && !playerName.isEmpty()) {
            JsonObject footer = new JsonObject();
            footer.addProperty("text", TextEscaping.truncateUtf16(playerName, EMBED_FOOTER_MAX_CHARS));
            embed.add("footer", footer);
        }

        if (record.hasEpoch()) {
            embed.addProperty("timestamp", Instant.ofEpochMilli(record.epochMillis()).toString());
        }
        return embed;
    }

    /**
     * F-150-106 (N203): reorders the already-built {@code fields} array without adding or removing
     * any field. {@code buildRecordEmbed} itself is deliberately unchanged (spec item 3).
     */
    private static void applyEmbedFieldOrder(
            JsonObject embed, MilestoneRecord record, String configuredOrder) {
        if (embed == null || record == null) {
            return;
        }
        JsonArray fields = embed.getAsJsonArray("fields");
        if (fields == null || fields.isEmpty()) {
            return;
        }
        List<String> present = new ArrayList<>(3);
        present.add("playtime");
        if (record.hasDay()) {
            present.add("day");
        }
        if (record.hasEpoch()) {
            present.add("date");
        }
        if (present.size() != fields.size()) {
            return;
        }
        List<String> ordered = DiscordDigestLogic.orderEmbedFieldIds(configuredOrder, present);
        if (ordered.equals(present)) {
            return;
        }
        Map<String, JsonObject> byId = new java.util.LinkedHashMap<>();
        for (int i = 0; i < present.size(); i++) {
            byId.put(present.get(i), fields.get(i).getAsJsonObject());
        }
        JsonArray reordered = new JsonArray();
        for (String id : ordered) {
            JsonObject field = byId.get(id);
            if (field != null) {
                reordered.add(field);
            }
        }
        embed.add("fields", reordered);
    }

    /**
     * F-150-107 (N126): adds exactly one {@code author} object ({@code name} + {@code icon_url})
     * when the avatar template is enabled and valid. The mod never fetches the image; Discord
     * resolves the URL. A blank/invalid template or a null UUID adds nothing (shipped payload).
     */
    private static void applyEmbedAuthor(
            JsonObject embed, String playerName, @Nullable UUID playerUuid, DiscordPostFormat format) {
        if (embed == null || playerUuid == null || format == null || !format.hasAvatarTemplate()) {
            return;
        }
        DiscordAvatarTemplate.Result avatar =
                DiscordAvatarTemplate.render(format.avatarUrlTemplate(), playerName, playerUuid);
        if (!avatar.isReady()) {
            return;
        }
        JsonObject author = new JsonObject();
        author.addProperty("name", TextEscaping.truncateUtf16(
                TextEscaping.escapeDiscordMarkdown(playerName != null ? playerName : ""),
                EMBED_AUTHOR_NAME_MAX_CHARS));
        author.addProperty("icon_url", avatar.url());
        embed.add("author", author);
    }

    /**
     * F-150-108 (N123): renders the optional {@code thread_name}. Returns {@code null} when no
     * template is configured or it is invalid, so the payload stays unchanged. Never called for
     * digest payloads.
     */
    @Nullable
    private static String threadNameFor(
            DiscordPostFormat format,
            @Nullable String playerName,
            @Nullable String itemId,
            int count,
            @Nullable String presetId) {
        if (format == null || !format.hasThreadNameTemplate()) {
            return null;
        }
        DiscordThreadNameLogic.Result result =
                DiscordThreadNameLogic.render(format.threadNameTemplate(), playerName, itemId, count, presetId);
        return result.isReady() ? result.name() : null;
    }

    /**
     * F-150-105/107/108: warns about an unusable configured template without ever logging the
     * template body or the rendered URL (only the localized message key).
     */
    private static void warnInvalidTemplates(
            DiscordPostFormat format,
            String playerName,
            @Nullable UUID playerUuid,
            TargetKey target,
            MilestoneRecord record,
            boolean worldFirst,
            @Nullable String presetId,
            String language,
            @Nullable Consumer<String> warnLogger) {
        if (format == null || warnLogger == null) {
            return;
        }
        String itemId = target != null ? target.itemId() : null;
        int count = target != null ? target.count() : 0;
        String playtime = target != null && record != null ? Playtime.formatRecord(record, null) : null;
        boolean invalidWording = false;
        if (format.hasMessageTemplate()) {
            invalidWording |= !DiscordTemplateLogic.render(
                    format.messageTemplate(), playerName, playerUuid, itemId, count, playtime, worldFirst).isReady();
        }
        if (format.hasEmbedDescriptionTemplate()) {
            invalidWording |= !DiscordTemplateLogic.render(
                    format.embedDescriptionTemplate(), playerName, playerUuid, itemId, count, playtime, worldFirst).isReady();
        }
        if (invalidWording) {
            warnLogger.accept(ServerLang.formatForLang(
                    language, "message.itemmilestonelog.discord_template_invalid"));
        }
        if (format.hasAvatarTemplate()
                && !DiscordAvatarTemplate.render(
                        format.avatarUrlTemplate(), playerName, playerUuid).isReady()) {
            warnLogger.accept(ServerLang.formatForLang(
                    language, "message.itemmilestonelog.discord_avatar_invalid"));
        }
        if (format.hasThreadNameTemplate()) {
            DiscordThreadNameLogic.Result thread = DiscordThreadNameLogic.render(
                    format.threadNameTemplate(), playerName, itemId, count, presetId);
            if (thread.isReady() && thread.truncated()) {
                warnLogger.accept(ServerLang.formatForLang(
                        language, "message.itemmilestonelog.discord_thread_name_truncated"));
            }
        }
    }

    static JsonObject buildInlineField(String name, String value) {
        JsonObject field = new JsonObject();
        field.addProperty("name", TextEscaping.truncateUtf16(name != null ? name : "", EMBED_FIELD_NAME_MAX_CHARS));
        field.addProperty("value", TextEscaping.truncateUtf16(value != null ? value : "", EMBED_FIELD_VALUE_MAX_CHARS));
        field.addProperty("inline", true);
        return field;
    }

    static String buildPlainTextJson(String content) {
        return buildPlainTextJson(content, false, DiscordMentionPolicy.NONE);
    }

    static String buildPlainTextJson(String content, boolean suppressNotifications) {
        return buildPlainTextJson(content, suppressNotifications, DiscordMentionPolicy.NONE);
    }

    static String buildPlainTextJson(String content, boolean suppressNotifications, String mentionMode) {
        return buildPlainTextJson(content, suppressNotifications, mentionMode, null);
    }

    /** step 7 PR-6 (F-150-108): adds the optional top-level {@code thread_name} sibling field. */
    static String buildPlainTextJson(
            String content,
            boolean suppressNotifications,
            String mentionMode,
            @Nullable String threadName) {
        JsonObject body = new JsonObject();
        body.addProperty("content", TextEscaping.truncateUtf16(content != null ? content : "", PLAIN_CONTENT_MAX_CHARS));
        body.add("allowed_mentions", allowedMentions(mentionMode));
        if (suppressNotifications) {
            body.addProperty("flags", SUPPRESS_NOTIFICATIONS);
        }
        addThreadName(body, threadName);
        return body.toString();
    }

    static String buildEmbedsJson(JsonObject embed) {
        return buildEmbedsJson(embed, false, DiscordMentionPolicy.NONE);
    }

    static String buildEmbedsJson(JsonObject embed, boolean suppressNotifications) {
        return buildEmbedsJson(embed, suppressNotifications, DiscordMentionPolicy.NONE);
    }

    static String buildEmbedsJson(JsonObject embed, boolean suppressNotifications, String mentionMode) {
        return buildEmbedsJson(embed, suppressNotifications, mentionMode, null);
    }

    /** step 7 PR-6 (F-150-108): adds the optional top-level {@code thread_name} sibling field. */
    static String buildEmbedsJson(
            JsonObject embed,
            boolean suppressNotifications,
            String mentionMode,
            @Nullable String threadName) {
        JsonObject body = new JsonObject();
        JsonArray embeds = new JsonArray();
        embeds.add(embed);
        body.add("embeds", embeds);
        body.add("allowed_mentions", allowedMentions(mentionMode));
        if (suppressNotifications) {
            body.addProperty("flags", SUPPRESS_NOTIFICATIONS);
        }
        addThreadName(body, threadName);
        return body.toString();
    }

    /**
     * F-150-108 (N123): {@code thread_name} is a top-level sibling of {@code embeds}/{@code content},
     * never an embed field. A blank/null value adds nothing (shipped payload unchanged).
     */
    private static void addThreadName(JsonObject body, @Nullable String threadName) {
        if (threadName != null && !threadName.isBlank()) {
            body.addProperty("thread_name", threadName);
        }
    }

    private static JsonObject allowedMentions(String mentionMode) {
        JsonObject allowedMentions = new JsonObject();
        JsonArray parse = new JsonArray();
        for (String token : DiscordMentionPolicy.allowedMentionParse(mentionMode)) {
            parse.add(token);
        }
        allowedMentions.add("parse", parse);
        return allowedMentions;
    }

    /**
     * Resolves a preset's display name in {@code language} for Discord notifications (F19):
     * built-in presets look up {@code gui.itemmilestonelog.preset.<id>} in the bundled language
     * table (falling back to English), while custom presets resolve their JSON {@code name}
     * (a plain string, or F54 per-language entries, with the ID as fallback) in {@code language}
     * (F18's {@code discordLanguage}).
     */
    static String resolvePresetDisplayName(@Nullable Presets.PresetDefinition preset, @Nullable String language) {
        if (preset == null) {
            return "";
        }
        if (preset.builtin()) {
            String id = preset.id() != null ? preset.id() : "";
            return ServerLang.formatForLang(language, "gui.itemmilestonelog.preset." + id);
        }
        return preset.resolveDisplayName(language);
    }

    /**
     * Pure payload builder for a preset completion Discord notification (F19 + F4 + F18).
     */
    static String buildPresetCompletionPayloadJson(
            String playerName,
            @Nullable Presets.PresetDefinition preset,
            long epochMillis,
            boolean useEmbeds,
            String language) {
        return buildPresetCompletionPayloadJson(
                playerName, preset, epochMillis, useEmbeds, language, DiscordMentionPolicy.NONE);
    }

    static String buildPresetCompletionPayloadJson(
            String playerName,
            @Nullable Presets.PresetDefinition preset,
            long epochMillis,
            boolean useEmbeds,
            String language,
            String mentionMode) {
        return buildPresetCompletionPayloadJson(
                playerName, preset, epochMillis, useEmbeds, language, mentionMode, DiscordPostFormat.DEFAULT);
    }

    /** step 7 PR-6 (F-150-108): preset completion posts may carry a thread_name (never a digest). */
    static String buildPresetCompletionPayloadJson(
            String playerName,
            @Nullable Presets.PresetDefinition preset,
            long epochMillis,
            boolean useEmbeds,
            String language,
            String mentionMode,
            DiscordPostFormat format) {
        if (preset == null) {
            return "";
        }
        DiscordPostFormat effective = format != null ? format : DiscordPostFormat.DEFAULT;
        String threadName = threadNameFor(
                effective, playerName, null, 0, preset.id());
        if (useEmbeds) {
            return buildPresetCompletionEmbedJson(
                    playerName, preset, epochMillis, language, mentionMode, threadName);
        }
        return buildPlainTextJson(
                buildPresetCompletionPlainTextContent(playerName, preset, language), false, mentionMode,
                threadName);
    }

    static String buildPresetCompletionPlainTextContent(
            String playerName,
            @Nullable Presets.PresetDefinition preset,
            String language) {
        if (preset == null) {
            return "";
        }
        String presetDisplayName = resolvePresetDisplayName(preset, language);
        String escapedName = TextEscaping.escapeDiscordMarkdown(playerName != null ? playerName : "");
        String escapedPreset = TextEscaping.escapeDiscordMarkdown(presetDisplayName);
        String content = ServerLang.formatForLang(
                language, "discord.itemmilestonelog.preset_completed", escapedName, escapedPreset);
        return TextEscaping.truncateUtf16(content, PLAIN_CONTENT_MAX_CHARS);
    }

    static String buildPresetCompletionEmbedJson(
            String playerName,
            @Nullable Presets.PresetDefinition preset,
            long epochMillis,
            String language) {
        return buildPresetCompletionEmbedJson(
                playerName, preset, epochMillis, language, DiscordMentionPolicy.NONE);
    }

    static String buildPresetCompletionEmbedJson(
            String playerName,
            @Nullable Presets.PresetDefinition preset,
            long epochMillis,
            String language,
            String mentionMode) {
        return buildPresetCompletionEmbedJson(playerName, preset, epochMillis, language, mentionMode, null);
    }

    /** step 7 PR-6 (F-150-108): embed overload carrying the already-rendered thread_name. */
    static String buildPresetCompletionEmbedJson(
            String playerName,
            @Nullable Presets.PresetDefinition preset,
            long epochMillis,
            String language,
            String mentionMode,
            @Nullable String threadName) {
        if (preset == null) {
            return "";
        }
        String safeName = playerName != null ? playerName : "";
        String presetDisplayName = resolvePresetDisplayName(preset, language);
        String escapedName = TextEscaping.escapeDiscordMarkdown(safeName);
        String escapedPreset = TextEscaping.escapeDiscordMarkdown(presetDisplayName);

        String title = TextEscaping.truncateUtf16(presetDisplayName, EMBED_TITLE_MAX_CHARS);
        String description = TextEscaping.truncateUtf16(
                ServerLang.formatForLang(language, "discord.itemmilestonelog.preset_completed",
                        escapedName, escapedPreset),
                EMBED_DESCRIPTION_MAX_CHARS);

        JsonObject embed = new JsonObject();
        embed.addProperty("title", title);
        embed.addProperty("description", description);
        embed.addProperty("color", COLOR_PRESET_COMPLETED);
        if (!safeName.isEmpty()) {
            JsonObject footer = new JsonObject();
            footer.addProperty("text", TextEscaping.truncateUtf16(safeName, EMBED_FOOTER_MAX_CHARS));
            embed.add("footer", footer);
        }
        if (epochMillis > 0L) {
            embed.addProperty("timestamp", Instant.ofEpochMilli(epochMillis).toString());
        }
        return buildEmbedsJson(embed, false, mentionMode, threadName);
    }

    /**
     * F9: resets the periodic tick counter and runs one digest check at server start.
     */
    public static void checkDigestOnServerStart(@Nullable MinecraftServer server) {
        DIGEST_THROTTLER.reset();
        checkAndSendDigest(server);
    }

    /**
     * F9: called on {@code ServerTickEvent.Post}; runs a digest check roughly once per hour
     * ({@value DiscordDigestLogic#CHECK_INTERVAL_TICKS} ticks).
     */
    public static void tickDigest(@Nullable MinecraftServer server) {
        if (server == null) {
            return;
        }
        if (DIGEST_THROTTLER.tick()) {
            checkAndSendDigest(server);
        }
    }

    /**
     * F9: checks whether a periodic Discord digest should initialize its timestamp or send now.
     * Sends only to {@link Config#DISCORD_WEBHOOK_URL} (never to F46's world-first webhook).
     */
    public static void checkAndSendDigest(@Nullable MinecraftServer server) {
        if (server == null) {
            return;
        }
        if (!Config.discordDigestEnabled()) {
            return;
        }
        String configuredUrl = Config.DISCORD_WEBHOOK_URL.get();
        if (configuredUrl == null || configuredUrl.isBlank()) {
            return;
        }
        MilestoneData data = MilestoneData.get(server);
        checkAndSendDigest(
                data,
                true,
                Config.discordDigestIntervalDays(),
                configuredUrl,
                System::getenv,
                Config.DISCORD_NOTIFY_SCOPE.get(),
                Config.ALLOW_DISCORD_OPT_OUT.get(),
                Config.DISCORD_USE_EMBEDS.get(),
                Config.DISCORD_LANGUAGE.get(),
                Config.displayTimeZone(),
                System.currentTimeMillis(),
                DiscordNotifier::serverItemDisplayName,
                msg -> ItemMilestoneLog.LOGGER.warn(msg),
                (uri, json) -> enqueueSend(DiscordRouting.Destination.MAIN, uri, json));
    }

    /** Outcome of one F-150-54 manual digest attempt, also used by the future audit hook. */
    public record ManualDigestResult(int entries, boolean sent, boolean attempted) {
    }

    /**
     * Optional observer/test sink for one completed F-150-54 manual digest attempt. F-150-57
     * writes {@code DISCORD_MANUAL_DIGEST} from the server-thread command handler, where the
     * acting player's UUID is known; this sink itself stays a non-file-writing test seam.
     */
    @Nullable
    static Consumer<ManualDigestResult> manualDigestAuditSink;

    /** F-150-54: one explicit digest check from the server thread; only enabled/interval are bypassed. */
    static ManualDigestResult sendManualDigest(@Nullable MinecraftServer server) {
        if (server == null) {
            return new ManualDigestResult(0, false, false);
        }
        MilestoneData data = MilestoneData.get(server);
        long now = System.currentTimeMillis();
        ManualDigestResult result = checkAndSendDigestManual(
                data,
                false, // digestEnabled is deliberately ignored by the explicit decision
                Config.discordDigestIntervalDays(),
                Config.DISCORD_WEBHOOK_URL.get(),
                System::getenv,
                Config.DISCORD_NOTIFY_SCOPE.get(),
                Config.ALLOW_DISCORD_OPT_OUT.get(),
                Config.DISCORD_USE_EMBEDS.get(),
                Config.DISCORD_LANGUAGE.get(),
                Config.displayTimeZone(),
                now,
                DiscordNotifier::serverItemDisplayName,
                msg -> ItemMilestoneLog.LOGGER.warn(msg),
                (uri, json) -> enqueueSend(DiscordRouting.Destination.MAIN, uri, json));
        Consumer<ManualDigestResult> audit = manualDigestAuditSink;
        if (audit != null) {
            audit.accept(result);
        }
        return result;
    }

    /**
     * Testable F9 digest check and dispatch helper. Periodic behaviour is unchanged.
     *
     * @return {@code true} if a digest message was queued to {@code sender}, {@code false} otherwise
     */
    static boolean checkAndSendDigest(
            @Nullable MilestoneData data,
            boolean digestEnabled,
            int intervalDays,
            @Nullable String configuredUrl,
            Function<String, String> envLookup,
            String notifyScope,
            boolean allowDiscordOptOut,
            boolean useEmbeds,
            String language,
            ZoneId zone,
            long nowMillis,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            Consumer<String> warnLogger,
            BiConsumer<URI, String> sender) {
        return digestCheck(data, digestEnabled, intervalDays, configuredUrl, envLookup, notifyScope,
                allowDiscordOptOut, useEmbeds, language, zone, nowMillis, itemDisplayNameResolver,
                warnLogger, sender, false).sent();
    }

    /** F-150-54: same path as the periodic check, but the enabled/interval decision is bypassed. */
    static ManualDigestResult checkAndSendDigestManual(
            @Nullable MilestoneData data,
            boolean digestEnabled,
            int intervalDays,
            @Nullable String configuredUrl,
            Function<String, String> envLookup,
            String notifyScope,
            boolean allowDiscordOptOut,
            boolean useEmbeds,
            String language,
            ZoneId zone,
            long nowMillis,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            Consumer<String> warnLogger,
            BiConsumer<URI, String> sender) {
        return digestCheck(data, digestEnabled, intervalDays, configuredUrl, envLookup, notifyScope,
                allowDiscordOptOut, useEmbeds, language, zone, nowMillis, itemDisplayNameResolver,
                warnLogger, sender, true);
    }

    private static ManualDigestResult digestCheck(
            @Nullable MilestoneData data,
            boolean digestEnabled,
            int intervalDays,
            @Nullable String configuredUrl,
            Function<String, String> envLookup,
            String notifyScope,
            boolean allowDiscordOptOut,
            boolean useEmbeds,
            String language,
            ZoneId zone,
            long nowMillis,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            Consumer<String> warnLogger,
            BiConsumer<URI, String> sender,
            boolean explicit) {
        if (data == null || nowMillis <= 0L) {
            return new ManualDigestResult(0, false, false);
        }
        boolean hasConfiguredUrl = configuredUrl != null && !configuredUrl.isBlank();
        int clampedDays = DiscordDigestLogic.clampIntervalDays(intervalDays);
        long lastDigestEpoch = data.lastDigestEpochMillis();
        DiscordDigestLogic.CheckAction action = explicit
                ? DiscordDigestLogic.decideActionForManual(hasConfiguredUrl, lastDigestEpoch, nowMillis)
                : DiscordDigestLogic.decideAction(
                        digestEnabled, hasConfiguredUrl, lastDigestEpoch, nowMillis, clampedDays);
        if (action == DiscordDigestLogic.CheckAction.SKIP) {
            return new ManualDigestResult(0, false, false);
        }
        URI uri = resolveWebhookUri(configuredUrl, envLookup, warnLogger);
        if (uri == null) {
            return new ManualDigestResult(0, false, false);
        }
        if (action == DiscordDigestLogic.CheckAction.INIT_TIMESTAMP_ONLY) {
            data.setLastDigestEpochMillis(nowMillis);
            return new ManualDigestResult(0, false, true);
        }
        List<DiscordDigestLogic.DigestEntry> entries = extractDigestEntries(
                data, lastDigestEpoch, nowMillis, notifyScope, allowDiscordOptOut);
        if (entries.isEmpty()) {
            data.setLastDigestEpochMillis(nowMillis);
            return new ManualDigestResult(0, false, true);
        }
        @Nullable DiscordDigestLogic.WeeklyHighlight highlight = Config.discordDigestWeeklyHighlight()
                ? DiscordDigestLogic.weeklyHighlight(entries, nowMillis, uuid -> {
                    MilestoneData.PlayerData pd = data.playerOrNull(uuid);
                    return pd == null || !pd.hideFromLookup;
                })
                : null;
        String json = buildDigestPayloadJson(
                entries, clampedDays, zone, nowMillis, useEmbeds, language, itemDisplayNameResolver,
                Config.discordMentionMode(), highlight);
        if (json.isEmpty()) {
            data.setLastDigestEpochMillis(nowMillis);
            return new ManualDigestResult(entries.size(), false, true);
        }
        sender.accept(uri, json);
        sendGenericWebhook(
                envLookup,
                json,
                buildDigestPlainTextContent(
                        entries, clampedDays, zone, useEmbeds, language, itemDisplayNameResolver, highlight),
                null,
                warnLogger);
        data.setLastDigestEpochMillis(nowMillis);
        return new ManualDigestResult(entries.size(), true, true);
    }

    /**
     * Extracts qualifying F9 digest entries from {@link MilestoneData} in
     * {@code (lastDigestEpoch, nowMillis]}, delegating filtering and sorting to
     * {@link DiscordDigestLogic#extractEntries}.
     */
    static List<DiscordDigestLogic.DigestEntry> extractDigestEntries(
            @Nullable MilestoneData data,
            long lastDigestEpoch,
            long nowMillis,
            String notifyScope,
            boolean allowDiscordOptOut) {
        if (data == null) {
            return List.of();
        }
        List<DiscordDigestLogic.PlayerSnapshot> players = new ArrayList<>(data.allPlayers().size());
        for (Map.Entry<UUID, MilestoneData.PlayerData> e : data.allPlayers().entrySet()) {
            MilestoneData.PlayerData pd = e.getValue();
            if (pd == null) {
                continue;
            }
            List<DiscordDigestLogic.RecordSnapshot> records = new ArrayList<>(pd.records.size());
            for (Map.Entry<TargetKey, MilestoneRecord> r : pd.records.entrySet()) {
                TargetKey key = r.getKey();
                MilestoneRecord rec = r.getValue();
                if (key != null && rec != null) {
                    records.add(new DiscordDigestLogic.RecordSnapshot(
                            key.itemId(), key.count(), rec.playTicks(), rec.day(), rec.epochMillis()));
                }
            }
            players.add(new DiscordDigestLogic.PlayerSnapshot(
                    e.getKey(), pd.lastKnownName, pd.excludeFromDiscord, records));
        }
        List<DiscordDigestLogic.WorldFirstSnapshot> worldFirsts = new ArrayList<>(data.worldFirsts().size());
        for (WorldFirstRecord wf : data.worldFirsts().values()) {
            if (wf != null) {
                worldFirsts.add(new DiscordDigestLogic.WorldFirstSnapshot(
                        wf.itemId(), wf.count(), wf.playerUuid(), wf.playerName(),
                        wf.playTicks(), wf.day(), wf.epochMillis()));
            }
        }
        return DiscordDigestLogic.extractEntries(
                players, worldFirsts, lastDigestEpoch, nowMillis, notifyScope, allowDiscordOptOut);
    }

    /**
     * Pure payload builder for F9 periodic Discord digest notifications (F4 + F11 + F18).
     */
    static String buildDigestPayloadJson(
            List<DiscordDigestLogic.DigestEntry> entries,
            int intervalDays,
            ZoneId zone,
            long nowMillis,
            boolean useEmbeds,
            String language,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver) {
        return buildDigestPayloadJson(
                entries, intervalDays, zone, nowMillis, useEmbeds, language, itemDisplayNameResolver,
                DiscordMentionPolicy.NONE);
    }

    static String buildDigestPayloadJson(
            List<DiscordDigestLogic.DigestEntry> entries,
            int intervalDays,
            ZoneId zone,
            long nowMillis,
            boolean useEmbeds,
            String language,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            String mentionMode) {
        return buildDigestPayloadJson(
                entries, intervalDays, zone, nowMillis, useEmbeds, language, itemDisplayNameResolver,
                mentionMode, null);
    }

    /**
     * F-150-112 (N76): digest payload with the optional weekly-highlight line prepended. The
     * existing rows, title, timestamp and colour are built exactly as before.
     */
    static String buildDigestPayloadJson(
            List<DiscordDigestLogic.DigestEntry> entries,
            int intervalDays,
            ZoneId zone,
            long nowMillis,
            boolean useEmbeds,
            String language,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            String mentionMode,
            @Nullable DiscordDigestLogic.WeeklyHighlight highlight) {
        if (entries == null || entries.isEmpty()) {
            return "";
        }
        int clampedDays = DiscordDigestLogic.clampIntervalDays(intervalDays);
        Function<TargetKey, String> resolver = itemDisplayNameResolver != null
                ? itemDisplayNameResolver
                : TargetKey::formatDisplayId;
        DigestRendering rendering = renderDigest(entries, clampedDays, zone, useEmbeds, language, resolver);
        String highlightLine = digestHighlightLine(language, highlight);

        if (useEmbeds) {
            String description = DiscordDigestLogic.assembleEmbedDescription(
                    rendering.lines(), moreFormatter(language));
            if (highlightLine != null) {
                description = highlightLine + "\n" + description;
            }
            JsonObject embed = new JsonObject();
            embed.addProperty("title", TextEscaping.truncateUtf16(rendering.title(), EMBED_TITLE_MAX_CHARS));
            embed.addProperty("description", TextEscaping.truncateUtf16(description, EMBED_DESCRIPTION_MAX_CHARS));
            embed.addProperty("color", rendering.anyWorldFirst() ? COLOR_WORLD_FIRST : COLOR_NORMAL);
            if (nowMillis > 0L) {
                embed.addProperty("timestamp", Instant.ofEpochMilli(nowMillis).toString());
            }
            return buildEmbedsJson(embed, false, mentionMode);
        }
        String content = buildDigestPlainTextContent(
                entries, clampedDays, zone, useEmbeds, language, itemDisplayNameResolver, highlight);
        return buildPlainTextJson(content, false, mentionMode);
    }

    /**
     * F-150-110 / F-150-112: plain-text digest wording used both for the Discord plain payload and
     * for the generic webhook's Slack schema. The optional highlight line is prepended unchanged.
     */
    static String buildDigestPlainTextContent(
            List<DiscordDigestLogic.DigestEntry> entries,
            int clampedDays,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            @Nullable Function<TargetKey, String> itemDisplayNameResolver,
            @Nullable DiscordDigestLogic.WeeklyHighlight highlight) {
        if (entries == null || entries.isEmpty()) {
            return "";
        }
        Function<TargetKey, String> resolver = itemDisplayNameResolver != null
                ? itemDisplayNameResolver
                : TargetKey::formatDisplayId;
        DigestRendering rendering = renderDigest(
                entries, DiscordDigestLogic.clampIntervalDays(clampedDays), zone, useEmbeds, language, resolver);
        String content = DiscordDigestLogic.assemblePlainText(
                rendering.title(), rendering.lines(), moreFormatter(language));
        String highlightLine = digestHighlightLine(language, highlight);
        return highlightLine != null ? highlightLine + "\n" + content : content;
    }

    private record DigestRendering(List<String> lines, String title, boolean anyWorldFirst) {
    }

    private static DigestRendering renderDigest(
            List<DiscordDigestLogic.DigestEntry> entries,
            int clampedDays,
            ZoneId zone,
            boolean useEmbeds,
            String language,
            Function<TargetKey, String> resolver) {
        boolean anyWorldFirst = false;
        List<String> lines = new ArrayList<>(entries.size());
        for (DiscordDigestLogic.DigestEntry entry : entries) {
            if (entry.worldFirst()) {
                anyWorldFirst = true;
            }
            TargetKey key = TargetKey.of(entry.itemId(), entry.count());
            MilestoneRecord rec = new MilestoneRecord(entry.playTicks(), entry.day(), entry.epochMillis());
            String formattedPlaytime = Playtime.formatRecord(rec, zone);
            String itemLabel;
            if (useEmbeds) {
                String resolved = resolver.apply(key);
                itemLabel = (resolved != null && !resolved.isEmpty()) ? resolved : key.formatDisplayId();
            } else {
                itemLabel = key.formatDisplayId();
            }
            String escapedName = TextEscaping.escapeDiscordMarkdown(entry.playerName());
            String escapedItem = TextEscaping.escapeDiscordMarkdown(itemLabel);
            String formatted = ServerLang.formatForLang(
                    language, "discord.itemmilestonelog.digest.line", escapedName, escapedItem, formattedPlaytime);
            lines.add(entry.worldFirst() ? DiscordDigestLogic.WORLD_FIRST_PREFIX + formatted : formatted);
        }
        String title = ServerLang.formatForLang(language, "discord.itemmilestonelog.digest.title", clampedDays);
        return new DigestRendering(List.copyOf(lines), title, anyWorldFirst);
    }

    private static IntFunction<String> moreFormatter(String language) {
        return remaining -> ServerLang.formatForLang(language, "discord.itemmilestonelog.digest.more", remaining);
    }

    @Nullable
    private static String digestHighlightLine(
            String language, @Nullable DiscordDigestLogic.WeeklyHighlight highlight) {
        if (highlight == null) {
            return null;
        }
        String template = ServerLang.formatForLang(language, "discord.itemmilestonelog.digest.highlight");
        return DiscordDigestLogic.formatHighlight(template, highlight);
    }

    /**
     * Pure payload builder for {@code /milestonelog discordtest} (F49), honoring F18 language
     * and F4 embed mode.
     */
    static String buildTestPayloadJson(boolean useEmbeds, String language, @Nullable Instant timestamp) {
        return buildTestPayloadJson(useEmbeds, language, timestamp, Config.discordPostFormat());
    }

    /**
     * step 7 PR-6: {@code /milestonelog discordtest payload} previews the configured wording template
     * (F-150-105 item 5). It still never sends anything; with no template the payload is unchanged.
     */
    static String buildTestPayloadJson(
            boolean useEmbeds,
            String language,
            @Nullable Instant timestamp,
            DiscordPostFormat format) {
        DiscordPostFormat effective = format != null ? format : DiscordPostFormat.DEFAULT;
        String message = ServerLang.formatForLang(language, "discord.itemmilestonelog.test");
        if (effective.hasMessageTemplate()) {
            message = DiscordTemplateLogic.orFallback(
                    DiscordTemplateLogic.render(
                            effective.messageTemplate(), null, null, null, 0, null, false),
                    message);
        }
        String threadName = threadNameFor(effective, null, null, 0, null);
        if (!useEmbeds) {
            return buildPlainTextJson(message, false, DiscordMentionPolicy.NONE, threadName);
        }
        String title = ServerLang.formatForLang(language, "discord.itemmilestonelog.test.title");
        String description = message;
        if (effective.hasEmbedDescriptionTemplate()) {
            description = DiscordTemplateLogic.orFallback(
                    DiscordTemplateLogic.render(
                            effective.embedDescriptionTemplate(), null, null, null, 0, null, false),
                    message);
        }
        JsonObject embed = new JsonObject();
        embed.addProperty("title", TextEscaping.truncateUtf16(title, EMBED_TITLE_MAX_CHARS));
        embed.addProperty("description", TextEscaping.truncateUtf16(description, EMBED_DESCRIPTION_MAX_CHARS));
        embed.addProperty("color", COLOR_NORMAL);
        Instant sendTime = timestamp != null ? timestamp : Instant.now();
        embed.addProperty("timestamp", sendTime.toString());
        return buildEmbedsJson(embed, false, DiscordMentionPolicy.NONE, threadName);
    }

    /**
     * Validates the configured primary webhook URL and, if valid and no test send is already in flight,
     * queues a fixed test message on the shared Discord sender thread (F49).
     *
     * <p>Bypasses F35 dead-webhook suppression so admins can verify a repaired webhook; on
     * HTTP 2xx success, clears that destination's dead-webhook stop so normal notifications resume.
     *
     * @param onComplete invoked on the Discord sender thread with the classified send result
     *                   when this method returns {@code null}
     * @return a synchronous failure result ({@code NOT_CONFIGURED}, {@code ENV_MISSING},
     *         {@code INVALID_URL}, or {@code IN_PROGRESS}) if the test was not started, or
     *         {@code null} if the test send was accepted and queued
     */
    @Nullable
    public static DiscordTestResult sendTestMessage(Consumer<DiscordTestResult> onComplete) {
        return sendTestMessage(DiscordRouting.Destination.MAIN, onComplete);
    }

    /**
     * Validates the configured webhook URL for {@code destination} ({@link DiscordRouting.Destination#MAIN}
     * for {@code /milestonelog discordtest}, {@link DiscordRouting.Destination#WORLD_FIRST} for
     * {@code /milestonelog discordtest worldfirst}) and queues a fixed test message (F49 + F46).
     */
    @Nullable
    public static DiscordTestResult sendTestMessage(
            DiscordRouting.Destination destination,
            Consumer<DiscordTestResult> onComplete) {
        return sendTestMessage(destination, onComplete, null);
    }

    /**
     * MN-3: same as above, but {@code onAbandoned} is invoked when the queued test task is discarded
     * (executor shut down or queue full) and no completion can ever be delivered.
     */
    @Nullable
    public static DiscordTestResult sendTestMessage(
            DiscordRouting.Destination destination,
            Consumer<DiscordTestResult> onComplete,
            @Nullable Consumer<DiscordTestResult> onAbandoned) {
        String configuredUrl = destination == DiscordRouting.Destination.WORLD_FIRST
                ? Config.discordWorldFirstWebhookUrl()
                : Config.DISCORD_WEBHOOK_URL.get();
        return sendTestMessage(
                destination,
                configuredUrl,
                System::getenv,
                Config.DISCORD_USE_EMBEDS.get(),
                Config.DISCORD_LANGUAGE.get(),
                Instant.now(),
                onComplete,
                onAbandoned);
    }

    @Nullable
    static DiscordTestResult sendTestMessage(
            @Nullable String configuredUrl,
            Function<String, String> envLookup,
            boolean useEmbeds,
            String language,
            Instant timestamp,
            Consumer<DiscordTestResult> onComplete) {
        return sendTestMessage(
                DiscordRouting.Destination.MAIN, configuredUrl, envLookup, useEmbeds, language, timestamp, onComplete);
    }

    @Nullable
    static DiscordTestResult sendTestMessage(
            DiscordRouting.Destination destination,
            @Nullable String configuredUrl,
            Function<String, String> envLookup,
            boolean useEmbeds,
            String language,
            Instant timestamp,
            Consumer<DiscordTestResult> onComplete) {
        return sendTestMessage(destination, configuredUrl, envLookup, useEmbeds, language, timestamp,
                onComplete, null);
    }

    @Nullable
    static DiscordTestResult sendTestMessage(
            DiscordRouting.Destination destination,
            @Nullable String configuredUrl,
            Function<String, String> envLookup,
            boolean useEmbeds,
            String language,
            Instant timestamp,
            Consumer<DiscordTestResult> onComplete,
            @Nullable Consumer<DiscordTestResult> onAbandoned) {
        if (TEST_IN_PROGRESS.get()) {
            return DiscordTestResult.inProgress();
        }
        DiscordWebhookUrl.Resolution resolution = DiscordWebhookUrl.resolve(configuredUrl, envLookup);
        DiscordTestResult preCheckFailure = DiscordTestResult.classifyPreCheck(resolution);
        if (preCheckFailure != null) {
            return preCheckFailure;
        }
        if (!TEST_IN_PROGRESS.compareAndSet(false, true)) {
            return DiscordTestResult.inProgress();
        }
        boolean handedOff = false;
        try {
            URI uri = resolution.uri();
            String json = buildTestPayloadJson(useEmbeds, language, timestamp);
            enqueueTestSend(destination, uri, json, onComplete, onAbandoned);
            handedOff = true;
            return null;
        } finally {
            if (!handedOff) {
                TEST_IN_PROGRESS.set(false);
            }
        }
    }

    @Nullable
    static DiscordTestResult sendTestMessage(
            @Nullable String configuredUrl,
            Function<String, String> envLookup,
            boolean useEmbeds,
            String language,
            Instant timestamp,
            Executor targetExecutor,
            HttpPostTransport transport,
            RetrySleeper sleeper,
            Consumer<String> warnLogger,
            Consumer<DiscordTestResult> onComplete) {
        return sendTestMessage(
                DiscordRouting.Destination.MAIN,
                configuredUrl, envLookup, useEmbeds, language, timestamp,
                targetExecutor, transport, sleeper, warnLogger, onComplete);
    }

    @Nullable
    static DiscordTestResult sendTestMessage(
            DiscordRouting.Destination destination,
            @Nullable String configuredUrl,
            Function<String, String> envLookup,
            boolean useEmbeds,
            String language,
            Instant timestamp,
            Executor targetExecutor,
            HttpPostTransport transport,
            RetrySleeper sleeper,
            Consumer<String> warnLogger,
            Consumer<DiscordTestResult> onComplete) {
        if (TEST_IN_PROGRESS.get()) {
            return DiscordTestResult.inProgress();
        }
        DiscordWebhookUrl.Resolution resolution = DiscordWebhookUrl.resolve(configuredUrl, envLookup);
        DiscordTestResult preCheckFailure = DiscordTestResult.classifyPreCheck(resolution);
        if (preCheckFailure != null) {
            return preCheckFailure;
        }
        if (!TEST_IN_PROGRESS.compareAndSet(false, true)) {
            return DiscordTestResult.inProgress();
        }
        boolean handedOff = false;
        try {
            URI uri = resolution.uri();
            String json = buildTestPayloadJson(useEmbeds, language, timestamp);
            TestSendTask task = new TestSendTask(() -> {
                DiscordTestResult result = sendTestWithTransport(destination, uri, json, transport, sleeper, warnLogger);
                if (result != null && onComplete != null) {
                    onComplete.accept(result);
                }
            }, null);
            try {
                targetExecutor.execute(task);
            } catch (RuntimeException e) {
                task.cancelDropped();
                throw e;
            }
            handedOff = true;
            return null;
        } finally {
            if (!handedOff) {
                TEST_IN_PROGRESS.set(false);
            }
        }
    }

    /**
     * Clears dead-webhook suppression across all destinations.
     */
    static void resetDeadWebhook() {
        MAIN_STATE.deadWebhooks.reset();
        WORLD_FIRST_STATE.deadWebhooks.reset();
    }

    /**
     * Clears dead-webhook suppression for a single destination (F49 seam).
     */
    static void resetDeadWebhook(DiscordRouting.Destination destination) {
        stateFor(destination).deadWebhooks.reset();
    }

    static void resetEnvWarnings() {
        MAIN_STATE.envWarnings.reset();
        WORLD_FIRST_STATE.envWarnings.reset();
    }

    static boolean isTestInProgress() {
        return TEST_IN_PROGRESS.get();
    }

    static void resetTestInProgress() {
        TEST_IN_PROGRESS.set(false);
    }

    public static void resetDigestThrottler() {
        DIGEST_THROTTLER.reset();
    }

    static boolean isDeadWebhook(@Nullable String resolvedUrl) {
        return MAIN_STATE.deadWebhooks.isDead(resolvedUrl)
                || WORLD_FIRST_STATE.deadWebhooks.isDead(resolvedUrl);
    }

    static boolean isDeadWebhook(DiscordRouting.Destination destination, @Nullable String resolvedUrl) {
        return stateFor(destination).deadWebhooks.isDead(resolvedUrl);
    }

    /**
     * Logs a one-time warning when opening a world on an integrated server (singleplayer / LAN)
     * while either Discord webhook URL resolves, including via {@code env:} (F39 + F46).
     */
    public static void warnIfWebhookConfiguredInSingleplayer() {
        warnIfWebhookConfiguredInSingleplayer(
                Config.DISCORD_WEBHOOK_URL.get(),
                Config.discordWorldFirstWebhookUrl(),
                System::getenv,
                msg -> ItemMilestoneLog.LOGGER.warn(msg));
    }

    static boolean warnIfWebhookConfiguredInSingleplayer(
            @Nullable String configuredUrl,
            Function<String, String> envLookup,
            Consumer<String> warnLogger) {
        return warnIfWebhookConfiguredInSingleplayer(configuredUrl, null, envLookup, warnLogger);
    }

    static boolean warnIfWebhookConfiguredInSingleplayer(
            @Nullable String mainConfiguredUrl,
            @Nullable String worldFirstConfiguredUrl,
            Function<String, String> envLookup,
            Consumer<String> warnLogger) {
        boolean mainResolved = DiscordWebhookUrl.resolve(mainConfiguredUrl, envLookup).isResolved();
        boolean worldFirstResolved = !mainResolved
                && DiscordWebhookUrl.resolve(worldFirstConfiguredUrl, envLookup).isResolved();
        if (!mainResolved && !worldFirstResolved) {
            return false;
        }
        warnLogger.accept(DiscordWebhookUrl.SINGLEPLAYER_WEBHOOK_WARNING);
        return true;
    }

    @Nullable
    static URI resolveWebhookUri(@Nullable String configuredUrl, Consumer<String> warnLogger) {
        return resolveWebhookUri(DiscordRouting.Destination.MAIN, configuredUrl, System::getenv, warnLogger);
    }

    @Nullable
    static URI resolveWebhookUri(
            @Nullable String configuredUrl,
            Function<String, String> envLookup,
            Consumer<String> warnLogger) {
        return resolveWebhookUri(DiscordRouting.Destination.MAIN, configuredUrl, envLookup, warnLogger);
    }

    @Nullable
    static URI resolveWebhookUri(
            DiscordRouting.Destination destination,
            @Nullable String configuredUrl,
            Function<String, String> envLookup,
            Consumer<String> warnLogger) {
        return resolveDestination(destination, configuredUrl, envLookup, warnLogger).deliverableUri();
    }

    static DestinationResolution resolveDestination(
            DiscordRouting.Destination destination,
            @Nullable String configuredUrl,
            Function<String, String> envLookup,
            Consumer<String> warnLogger) {
        DestinationState state = stateFor(destination);
        DiscordWebhookUrl.Resolution resolution = DiscordWebhookUrl.resolve(configuredUrl, envLookup);
        if (resolution.isEnvResolutionError()) {
            if (state.envWarnings.shouldWarn(resolution)) {
                warnLogger.accept(resolution.warningMessage());
            }
            state.deadWebhooks.syncCurrentUrlAndCheckDead(null);
            return DestinationResolution.empty(destination);
        }
        state.envWarnings.shouldWarn(resolution);
        if (resolution.status() == DiscordWebhookUrl.Status.EMPTY) {
            state.deadWebhooks.syncCurrentUrlAndCheckDead(null);
            return DestinationResolution.empty(destination);
        }
        if (!resolution.isResolved()) {
            state.deadWebhooks.syncCurrentUrlAndCheckDead(null);
            String warning = resolution.warningMessage();
            if (warning != null) {
                warnLogger.accept(warning);
            }
            return DestinationResolution.empty(destination);
        }
        if (state.deadWebhooks.syncCurrentUrlAndCheckDead(resolution.resolvedUrl())) {
            return new DestinationResolution(destination, true, null);
        }
        return new DestinationResolution(destination, true, resolution.uri());
    }

    /**
     * F-150-110 (N74): mirrors an already-delivered Discord post to the optional generic webhook.
     * The URL is resolved and validated with the shared {@link DiscordWebhookUrl} rules, treated as
     * a secret, and enqueued on the existing single executor via the {@code MAIN} state. When
     * {@code genericWebhookUrl} is empty this method returns before doing any work.
     */
    private static void sendGenericWebhook(
            @Nullable Function<String, String> envLookup,
            String discordJson,
            String plainText,
            @Nullable GenericWebhookPayload.Record record,
            @Nullable Consumer<String> warnLogger) {
        String configuredUrl = Config.genericWebhookUrl();
        if (configuredUrl == null || configuredUrl.isBlank()) {
            return;
        }
        Function<String, String> lookup = envLookup != null ? envLookup : System::getenv;
        DiscordWebhookUrl.Resolution resolution = DiscordWebhookUrl.resolve(configuredUrl, lookup);
        if (resolution.isEnvResolutionError()) {
            if (MAIN_STATE.envWarnings.shouldWarn(resolution) && warnLogger != null) {
                warnLogger.accept(resolution.warningMessage());
            }
            return;
        }
        if (!resolution.isResolved()) {
            String warning = resolution.warningMessage();
            if (warning != null && warnLogger != null) {
                warnLogger.accept(warning);
            }
            return;
        }
        String json = GenericWebhookPayload.buildPayload(
                Config.genericWebhookSchema(), discordJson, plainText, record);
        if (json.isEmpty()) {
            return;
        }
        enqueueSend(DiscordRouting.Destination.MAIN, resolution.uri(), json, true);
    }

    private static void enqueueSend(DiscordRouting.Destination destination, URI uri, String json) {
        // Digest/preset payloads carry no player identity, but a failed send is still persisted;
        // they are never affected by the opt-out or scope gates on resend.
        enqueueSend(destination, uri, json, false, new RetryContext(null, false, null));
    }

    /** step 7 PR-8 (F-150-111): record sends carry the retry context for a later opt-out/scope recheck. */
    private static void enqueueSend(
            DiscordRouting.Destination destination, URI uri, String json,
            @Nullable UUID playerUuid, boolean worldFirst) {
        enqueueSend(destination, uri, json, false, new RetryContext(playerUuid, worldFirst, null));
    }

    /** F-150-110 (N74): the generic webhook uses the {@code false} flag and no retry context. */
    private static void enqueueSend(
            DiscordRouting.Destination destination, URI uri, String json, boolean generic) {
        enqueueSend(destination, uri, json, generic, null);
    }

    /**
     * F-150-110 (N74): the generic webhook reuses the same single executor and the {@code MAIN}
     * destination state, swapping only the URI and the generic-payload flag.
     */
    private static void enqueueSend(
            DiscordRouting.Destination destination, URI uri, String json, boolean generic,
            @Nullable RetryContext retryContext) {
        synchronized (DiscordNotifier.class) {
            ExecutorService exec = ensureExecutor();
            HttpClient client = ensureClient();
            submitPost(exec, () -> send(client, destination, uri, json, generic, retryContext));
        }
    }

    /** SF-10 test seam: enqueue a no-network post with the same accounting as a real notification. */
    static void submitPostForTest(Runnable post) {
        synchronized (DiscordNotifier.class) {
            submitPost(ensureExecutor(), post);
        }
    }

    /** R2-SF-2 test seam: queue a test task directly, without claiming {@code TEST_IN_PROGRESS}. */
    static void enqueueTestTaskForTest(Runnable action, @Nullable Consumer<DiscordTestResult> onAbandoned) {
        synchronized (DiscordNotifier.class) {
            ensureExecutor().execute(new TestSendTask(action, onAbandoned));
        }
    }

    private static void submitPost(ExecutorService exec, Runnable post) {
        try {
            exec.execute(post);
        } catch (RejectedExecutionException e) {
            noteDropped("queue rejected a post", 1);
        }
    }

    private static void enqueueTestSend(
            DiscordRouting.Destination destination,
            URI uri,
            String json,
            Consumer<DiscordTestResult> onComplete) {
        enqueueTestSend(destination, uri, json, onComplete, null);
    }

    private static void enqueueTestSend(
            DiscordRouting.Destination destination,
            URI uri,
            String json,
            Consumer<DiscordTestResult> onComplete,
            @Nullable Consumer<DiscordTestResult> onAbandoned) {
        synchronized (DiscordNotifier.class) {
            ExecutorService exec = ensureExecutor();
            HttpClient client = ensureClient();
            TestSendTask task = new TestSendTask(() -> {
                DiscordTestResult result = sendTestWithTransport(
                        destination,
                        uri,
                        json,
                        (targetUri, payload) -> executePost(client, targetUri, payload),
                        Thread::sleep,
                        msg -> ItemMilestoneLog.LOGGER.warn(msg));
                if (result != null && onComplete != null) {
                    onComplete.accept(result);
                }
            }, onAbandoned);
            try {
                exec.execute(task);
            } catch (RuntimeException e) {
                task.cancelDropped();
                throw e;
            }
        }
    }

    private static final class TestSendTask implements Runnable {
        private final Runnable action;
        @Nullable
        private final Consumer<DiscordTestResult> onAbandoned;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private TestSendTask(Runnable action, @Nullable Consumer<DiscordTestResult> onAbandoned) {
            this.action = action;
            this.onAbandoned = onAbandoned;
        }

        @Override
        public void run() {
            try {
                action.run();
            } finally {
                release();
            }
        }

        void cancelDropped() {
            if (released.compareAndSet(false, true)) {
                TEST_IN_PROGRESS.set(false);
                if (onAbandoned != null) {
                    onAbandoned.accept(DiscordTestResult.abandoned());
                }
            }
        }

        private void release() {
            if (released.compareAndSet(false, true)) {
                TEST_IN_PROGRESS.set(false);
            }
        }
    }

    private static void send(HttpClient client, DiscordRouting.Destination destination, URI uri, String json) {
        send(client, destination, uri, json, false, null);
    }

    private static void send(
            HttpClient client, DiscordRouting.Destination destination, URI uri, String json, boolean generic) {
        send(client, destination, uri, json, generic, null);
    }

    private static void send(
            HttpClient client, DiscordRouting.Destination destination, URI uri, String json,
            boolean generic, @Nullable RetryContext retryContext) {
        sendWithTransport(
                destination,
                uri,
                json,
                (targetUri, payload) -> executePost(client, targetUri, payload),
                Thread::sleep,
                msg -> ItemMilestoneLog.LOGGER.warn(msg),
                generic,
                retryContext);
    }

    private static HttpPostResult executePost(HttpClient client, URI uri, String json) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
        String retryAfter = response.headers().firstValue("Retry-After").orElse(null);
        return new HttpPostResult(response.statusCode(), retryAfter);
    }

    static void sendWithTransport(
            URI uri,
            String json,
            HttpPostTransport transport,
            RetrySleeper sleeper,
            Consumer<String> warnLogger) {
        sendWithTransport(DiscordRouting.Destination.MAIN, uri, json, transport, sleeper, warnLogger);
    }

    static void sendWithTransport(
            DiscordRouting.Destination destination,
            URI uri,
            String json,
            HttpPostTransport transport,
            RetrySleeper sleeper,
            Consumer<String> warnLogger) {
        sendWithTransport(destination, uri, json, transport, sleeper, warnLogger, false);
    }

    static void sendWithTransport(
            DiscordRouting.Destination destination,
            URI uri,
            String json,
            HttpPostTransport transport,
            RetrySleeper sleeper,
            Consumer<String> warnLogger,
            boolean generic) {
        executeSend(destination, uri, json, false, transport, sleeper, warnLogger, generic, null);
    }

    static void sendWithTransport(
            DiscordRouting.Destination destination,
            URI uri,
            String json,
            HttpPostTransport transport,
            RetrySleeper sleeper,
            Consumer<String> warnLogger,
            boolean generic,
            @Nullable RetryContext retryContext) {
        executeSend(destination, uri, json, false, transport, sleeper, warnLogger, generic, retryContext);
    }

    @Nullable
    static DiscordTestResult sendTestWithTransport(
            URI uri,
            String json,
            HttpPostTransport transport,
            RetrySleeper sleeper,
            Consumer<String> warnLogger) {
        return sendTestWithTransport(DiscordRouting.Destination.MAIN, uri, json, transport, sleeper, warnLogger);
    }

    @Nullable
    static DiscordTestResult sendTestWithTransport(
            DiscordRouting.Destination destination,
            URI uri,
            String json,
            HttpPostTransport transport,
            RetrySleeper sleeper,
            Consumer<String> warnLogger) {
        return executeSend(destination, uri, json, true, transport, sleeper, warnLogger, false, null);
    }

    @Nullable
    private static DiscordTestResult executeSend(
            DiscordRouting.Destination destination,
            URI uri,
            String json,
            boolean isTest,
            HttpPostTransport transport,
            RetrySleeper sleeper,
            Consumer<String> warnLogger) {
        return executeSend(destination, uri, json, isTest, transport, sleeper, warnLogger, false, null);
    }

    @Nullable
    private static DiscordTestResult executeSend(
            DiscordRouting.Destination destination,
            URI uri,
            String json,
            boolean isTest,
            HttpPostTransport transport,
            RetrySleeper sleeper,
            Consumer<String> warnLogger,
            boolean generic,
            @Nullable RetryContext retryContext) {
        DestinationState state = stateFor(destination);
        String urlKey = uri.toString();
        boolean retrySend = retryContext != null && retryContext.entry() != null;
        if (!isTest && !generic && !retrySend && state.deadWebhooks.isDead(urlKey)) {
            return null;
        }
        try {
            HttpPostResult first = transport.post(uri, json);
            HttpPostResult terminal = first;
            boolean wasRetry = false;
            if (first.statusCode() == 429) {
                OptionalLong retryDelayMs = DiscordDeliveryPolicy.parseRetryAfterMillis(first.retryAfterHeader());
                if (retryDelayMs.isEmpty()) {
                    warnLogger.accept("[ItemMilestoneLog] Discord webhook rate limited (HTTP 429); dropping message");
                    finishRetryOutcome(destination, json, retryContext, false);
                    return isTest ? DiscordTestResult.classifyHttpStatus(429) : null;
                }
                long delayMs = retryDelayMs.getAsLong();
                if (delayMs > 0L) {
                    sleeper.sleep(delayMs);
                } else if (Thread.currentThread().isInterrupted()) {
                    releaseRetryInFlight(retryContext);
                    return null;
                }
                if (!isTest && !generic && state.deadWebhooks.isDead(urlKey)) {
                    releaseRetryInFlight(retryContext);
                    return null;
                }
                terminal = transport.post(uri, json);
                wasRetry = true;
            }
            DiscordTestResult result = handleTerminalStatus(
                    state, urlKey, terminal.statusCode(), wasRetry, isTest, warnLogger, generic);
            boolean success = DiscordDeliveryPolicy.isSuccessStatus(terminal.statusCode());
            if (!success && !generic && !isTest
                    && DiscordDeliveryPolicy.isDeadWebhookStatus(terminal.statusCode())
                    && retryContext != null && retryContext.entry() != null) {
                // A resend hit a dead webhook: postpone without counting another attempt.
                DiscordRetryQueue queue = retryQueue;
                if (queue != null) {
                    queue.postpone(retryContext.entry(),
                            System.currentTimeMillis()
                                    + DiscordRetryQueue.backoffMillis(DiscordRetryQueue.BACKOFF_MILLIS.length));
                    persistRetryQueue();
                }
            } else {
                finishRetryOutcome(destination, json, retryContext, success);
            }
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            releaseRetryInFlight(retryContext);
            return null;
        } catch (Exception e) {
            // Never log e.getMessage() or the exception itself in case it embeds the webhook URL.
            String simpleName = DiscordTestResult.safeExceptionName(e);
            warnLogger.accept("[ItemMilestoneLog] Discord webhook request failed (" + simpleName + ")");
            finishRetryOutcome(destination, json, retryContext, false);
            return isTest ? DiscordTestResult.classifyException(e) : null;
        }
    }

    /** Keeps an interrupted/rejected resend eligible for the next tick without counting an attempt. */
    private static void releaseRetryInFlight(@Nullable RetryContext retryContext) {
        DiscordRetryQueue queue = retryQueue;
        if (queue != null && retryContext != null && retryContext.entry() != null) {
            queue.release(retryContext.entry());
        }
    }

    /**
     * step 7 PR-8 (F-150-111): persist a failed initial send, or update the entry behind a retry.
     * Runs on the {@code itemmilestonelog-discord} thread; file writing is delegated to the I/O
     * queue and never happens here.
     */
    private static void finishRetryOutcome(
            DiscordRouting.Destination destination,
            String json,
            @Nullable RetryContext retryContext,
            boolean success) {
        DiscordRetryQueue queue = retryQueue;
        if (queue == null || retryContext == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (retryContext.entry() != null) {
            synchronized (DiscordNotifier.class) {
                queue.complete(retryContext.entry(), success, now);
            }
            persistRetryQueue();
            return;
        }
        if (success || !isExecutorAlive()) {
            return;
        }
        synchronized (DiscordNotifier.class) {
            queue.enqueue(DiscordRetryQueue.destinationKey(destination), json,
                    uuidString(retryContext.playerUuid()), retryContext.worldFirst(), now);
        }
        persistRetryQueue();
    }

    @Nullable
    private static DiscordTestResult handleTerminalStatus(
            DestinationState state,
            String urlKey,
            int status,
            boolean wasRetry,
            boolean isTest,
            Consumer<String> warnLogger) {
        return handleTerminalStatus(state, urlKey, status, wasRetry, isTest, warnLogger, false);
    }

    @Nullable
    private static DiscordTestResult handleTerminalStatus(
            DestinationState state,
            String urlKey,
            int status,
            boolean wasRetry,
            boolean isTest,
            Consumer<String> warnLogger,
            boolean generic) {
        if (generic) {
            // F-150-110: the generic webhook shares the executor and MAIN state but never marks a
            // Discord dead webhook; a 429 is already retried once by executeSend.
            if (!DiscordDeliveryPolicy.isSuccessStatus(status)) {
                warnLogger.accept(genericWebhookFailureMessage(status));
            }
            return null;
        }
        if (DiscordDeliveryPolicy.isSuccessStatus(status)) {
            if (isTest) {
                state.deadWebhooks.reset();
            }
            return isTest ? DiscordTestResult.classifyHttpStatus(status) : null;
        }
        if (status == 429) {
            if (wasRetry) {
                warnLogger.accept("[ItemMilestoneLog] Discord webhook rate limited (HTTP 429) on retry; dropping message");
            } else {
                warnLogger.accept("[ItemMilestoneLog] Discord webhook rate limited (HTTP 429); dropping message");
            }
            return isTest ? DiscordTestResult.classifyHttpStatus(status) : null;
        }
        if (DiscordDeliveryPolicy.isDeadWebhookStatus(status)) {
            if (state.deadWebhooks.markDead(urlKey)) {
                warnLogger.accept("[ItemMilestoneLog] Discord webhook returned HTTP " + status
                        + "; webhook may be deleted or the URL is wrong; sending resumes when the config is fixed");
            }
            return isTest ? DiscordTestResult.classifyHttpStatus(status) : null;
        }
        warnLogger.accept("[ItemMilestoneLog] Discord webhook returned HTTP " + status);
        return isTest ? DiscordTestResult.classifyHttpStatus(status) : null;
    }

    /** F-150-110 (N74): localized generic-webhook failure log line; never includes the URL. */
    private static String genericWebhookFailureMessage(int status) {
        try {
            return ServerLang.formatForLang(
                    Config.DISCORD_LANGUAGE.get(), "message.itemmilestonelog.generic_webhook_failed", status);
        } catch (IllegalStateException notLoaded) {
            return "[ItemMilestoneLog] Generic webhook returned HTTP " + status;
        }
    }

    // ---------------------------------------------------------------------------------------
    // step 7 PR-8 (F-150-111): persisted retry queue
    // ---------------------------------------------------------------------------------------

    /**
     * Creates the per-session retry queue and schedules its lenient load on the I/O thread.
     * The world file is never read or written on the server thread.
     */
    public static void startRetryQueue(@Nullable MinecraftServer server) {
        if (server == null) {
            return;
        }
        Path file = server.getWorldPath(LevelResource.ROOT)
                .resolve(ItemMilestoneLog.MOD_ID)
                .resolve(DiscordRetryQueue.FILE_NAME);
        DiscordRetryQueue queue = new DiscordRetryQueue(file);
        synchronized (DiscordNotifier.class) {
            retryQueue = queue;
            retryLoadSubmitted = false;
        }
        submitRetryLoad(queue);
    }

    private static void submitRetryLoad(DiscordRetryQueue queue) {
        synchronized (DiscordNotifier.class) {
            if (retryQueue != queue || retryLoadSubmitted) {
                return;
            }
            boolean submitted = MilestoneIo.submit(MilestoneIoLogic.TaskKind.DISCORD_RETRY, () -> {
                try {
                    queue.load();
                } finally {
                    synchronized (DiscordNotifier.class) {
                        retryLoadSubmitted = false;
                    }
                }
                if (queue.size() > 0) {
                    persistRetryQueue();
                }
            });
            retryLoadSubmitted = submitted;
        }
    }

    /**
     * Called once per server tick from the existing {@code ServerTickEvent.Post} hook. Reads only
     * in-memory state; every actual send still goes through {@link #enqueueSend}.
     */
    public static void retryDueSends(@Nullable MinecraftServer server) {
        if (server == null) {
            return;
        }
        DiscordRetryQueue queue = retryQueue;
        if (queue == null) {
            return;
        }
        if (!queue.isLoaded()) {
            submitRetryLoad(queue);
            return;
        }
        long now = System.currentTimeMillis();
        for (DiscordRetryQueue.Entry entry : queue.takeDue(now)) {
            try {
                resendRetryEntry(server, queue, entry, now);
            } catch (RuntimeException e) {
                queue.release(entry);
            }
        }
    }

    private static void resendRetryEntry(
            MinecraftServer server, DiscordRetryQueue queue, DiscordRetryQueue.Entry entry, long now) {
        if (!retryStillAllowed(server, entry)) {
            queue.discard(entry);
            persistRetryQueue();
            return;
        }
        Consumer<String> warnLogger = msg -> ItemMilestoneLog.LOGGER.warn(msg);
        DestinationResolution main = resolveDestination(
                DiscordRouting.Destination.MAIN, Config.DISCORD_WEBHOOK_URL.get(), System::getenv, warnLogger);
        DestinationResolution worldFirst = resolveDestination(
                DiscordRouting.Destination.WORLD_FIRST, Config.discordWorldFirstWebhookUrl(),
                System::getenv, warnLogger);
        DiscordRouting.Destination destination;
        URI uri;
        if (DiscordRouting.Destination.WORLD_FIRST.name().equals(entry.destinationKey())) {
            if (worldFirst.resolved()) {
                destination = DiscordRouting.Destination.WORLD_FIRST;
                uri = worldFirst.deliverableUri();
            } else if (main.resolved()) {
                destination = DiscordRouting.Destination.MAIN;
                uri = main.deliverableUri();
            } else {
                queue.discard(entry);
                persistRetryQueue();
                return;
            }
        } else {
            if (!main.resolved()) {
                queue.discard(entry);
                persistRetryQueue();
                return;
            }
            destination = DiscordRouting.Destination.MAIN;
            uri = main.deliverableUri();
        }
        if (uri == null) {
            // Dead-webhook suppression: move the entry forward without counting an attempt.
            queue.postpone(entry, now + DiscordRetryQueue.backoffMillis(DiscordRetryQueue.BACKOFF_MILLIS.length));
            persistRetryQueue();
            return;
        }
        enqueueRetrySend(queue, entry, destination, uri);
    }

    /** Re-evaluates opt-out (D-150-277) and scope before a resend is handed to the sender. */
    private static boolean retryStillAllowed(MinecraftServer server, DiscordRetryQueue.Entry entry) {
        if (entry.playerUuid() == null) {
            return true;
        }
        UUID playerId;
        try {
            playerId = UUID.fromString(entry.playerUuid());
        } catch (IllegalArgumentException e) {
            return true;
        }
        try {
            MilestoneData data = MilestoneData.get(server);
            if (!shouldPostToDiscord(data, playerId)) {
                return false;
            }
            return entry.worldFirst() || !"world_first".equals(Config.DISCORD_NOTIFY_SCOPE.get());
        } catch (RuntimeException notReady) {
            // Keep the entry when SavedData is not available yet; the next tick rechecks it.
            return true;
        }
    }

    private static void enqueueRetrySend(
            DiscordRetryQueue queue,
            DiscordRetryQueue.Entry entry,
            DiscordRouting.Destination destination,
            URI uri) {
        synchronized (DiscordNotifier.class) {
            ExecutorService exec = ensureExecutor();
            HttpClient client = ensureClient();
            RetryContext retryContext =
                    new RetryContext(parseUuid(entry.playerUuid()), entry.worldFirst(), entry);
            try {
                exec.execute(() -> send(client, destination, uri, entry.payload(), false, retryContext));
            } catch (RejectedExecutionException e) {
                queue.release(entry);
                noteDropped("retry queue rejected a resend", 1);
            }
        }
    }

    /** Schedules a full-snapshot write on the I/O thread; never writes from the sender thread. */
    private static void persistRetryQueue() {
        DiscordRetryQueue queue = retryQueue;
        if (queue == null || !queue.isLoaded()) {
            return;
        }
        MilestoneIo.submit(MilestoneIoLogic.TaskKind.DISCORD_RETRY, () -> {
            try {
                queue.writeNow();
            } catch (IOException e) {
                ItemMilestoneLog.LOGGER.warn("[ItemMilestoneLog] Failed to write the Discord retry queue");
            }
        });
    }

    /** Read-only snapshot for {@code /milestonelog discordretry list}. */
    static List<DiscordRetryQueue.Entry> retryEntries() {
        DiscordRetryQueue queue = retryQueue;
        return queue == null || !queue.isLoaded() ? List.of() : queue.entries();
    }

    /** {@code /milestonelog discordretry purge}: returns the number removed. */
    static int purgeRetries() {
        DiscordRetryQueue queue = retryQueue;
        if (queue == null || !queue.isLoaded()) {
            return 0;
        }
        int removed = queue.purge();
        persistRetryQueue();
        return removed;
    }

    /** {@code /milestonelog discordretry resend}: marks every entry due and returns the count. */
    static int forceResendRetries() {
        DiscordRetryQueue queue = retryQueue;
        if (queue == null || !queue.isLoaded()) {
            return 0;
        }
        int forced = queue.forceAllDue(System.currentTimeMillis());
        persistRetryQueue();
        return forced;
    }

    /** Test seam: installs a queue without a live server. */
    static void installRetryQueueForTest(DiscordRetryQueue queue) {
        synchronized (DiscordNotifier.class) {
            retryQueue = queue;
            retryLoadSubmitted = false;
        }
    }

    /** Test seam: clears the installed queue. */
    static void resetRetryQueueForTest() {
        synchronized (DiscordNotifier.class) {
            retryQueue = null;
            retryLoadSubmitted = false;
        }
    }

    /** Test seam: runs the same persistence path used after a queue mutation. */
    static void persistRetryQueueForTest() {
        persistRetryQueue();
    }

    @Nullable
    private static UUID parseUuid(@Nullable String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @Nullable
    private static String uuidString(@Nullable UUID uuid) {
        return uuid != null ? uuid.toString() : null;
    }

    private static synchronized ExecutorService ensureExecutor() {
        if (executor == null || executor.isShutdown()) {
            executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                    r -> {
                        Thread t = new Thread(r, "itemmilestonelog-discord");
                        t.setDaemon(true);
                        return t;
                    },
                    (r, e) -> {
                        if (e.isShutdown()) {
                            noteDropped("executor shut down", 1);
                            if (r instanceof TestSendTask testTask) {
                                testTask.cancelDropped();
                            }
                            return;
                        }
                        // Bounded queue full: make room by discarding the oldest post, and count
                        // every post we throw away instead of dropping it silently (SF-10).
                        Runnable dropped = e.getQueue().poll();
                        if (dropped instanceof TestSendTask testTask) {
                            // Keep the single in-flight discordtest handoff alive; the incoming
                            // post is the one that gets dropped in this branch. The re-queued test
                            // task was not discarded, so it must not be counted as a drop.
                            if (!e.getQueue().offer(testTask)) {
                                noteDropped("queue full, test result discarded", 1);
                                testTask.cancelDropped();
                            }
                            noteDropped("queue full, incoming post discarded", 1);
                            // R2-SF-2: a discarded incoming test task must report ABANDONED to its
                            // callback (and release TEST_IN_PROGRESS) instead of vanishing.
                            if (r instanceof TestSendTask incomingTest) {
                                incomingTest.cancelDropped();
                            }
                            return;
                        }
                        if (dropped != null) {
                            noteDropped("queue full, oldest discarded", 1);
                        }
                        try {
                            e.execute(r);
                        } catch (RejectedExecutionException rejected) {
                            noteDropped("queue full, incoming post rejected", 1);
                            if (r instanceof TestSendTask testTask) {
                                testTask.cancelDropped();
                            }
                        }
                    });
        }
        return executor;
    }

    private static synchronized HttpClient ensureClient() {
        if (httpClient == null) {
            httpClient = HttpClient.newBuilder()
                    .connectTimeout(TIMEOUT)
                    .build();
        }
        return httpClient;
    }

    public static synchronized void shutdown() {
        shutdown(STOP_DELIVERY_WINDOW_MILLIS);
    }

    /**
     * SF-10: gives the stop-time flushed batch a bounded window to actually deliver before the
     * remaining queued posts are cancelled. The window is finite, so server stop still completes
     * promptly; every undelivered post is counted and logged.
     */
    static synchronized void shutdown(long windowMillis) {
        if (executor != null) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(Math.max(0L, windowMillis), TimeUnit.MILLISECONDS)) {
                    discardUndelivered(executor.shutdownNow());
                }
            } catch (InterruptedException e) {
                discardUndelivered(executor.shutdownNow());
                Thread.currentThread().interrupt();
            }
            executor = null;
        }
        if (httpClient != null) {
            // Java 21+ HttpClient.close() waits for in-flight operations; after the executor
            // timeout that could block ServerStoppingEvent for up to TIMEOUT again. Cancel first
            // so close() returns promptly (#111).
            httpClient.shutdownNow();
            httpClient.close();
            httpClient = null;
        }
        MAIN_STATE.reset();
        WORLD_FIRST_STATE.reset();
        TEST_IN_PROGRESS.set(false);
        DIGEST_THROTTLER.reset();
        // step 7 PR-8 (F-150-111): the file is already written by the stop-time I/O drain; the
        // in-memory snapshot is per-session and is re-read on the next server start.
        retryQueue = null;
        retryLoadSubmitted = false;
    }

    private static void discardUndelivered(List<Runnable> undelivered) {
        noteDropped("server stop, undelivered posts cancelled", undelivered.size());
        for (Runnable post : undelivered) {
            if (post instanceof TestSendTask testTask) {
                testTask.cancelDropped();
            }
        }
    }
}
