package com.pengin0503.itemmilestonelog.network;

import com.pengin0503.itemmilestonelog.ItemMilestoneLog;
import com.pengin0503.itemmilestonelog.MilestoneService;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.level.ServerPlayer;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Registers optional network payloads for GUI synchronization and actions, on Fabric.
 *
 * <p>Every channel is registered without a "required" flag: a vanilla client (or a client
 * without this mod) can connect to the server and use the commands normally, and every
 * client-bound send is gated on {@link ServerPlayNetworking#canSend}. This preserves the
 * NeoForge {@code registrar(...).optional()} behaviour.
 */
public final class ModNetworking {
    private static final long REFILL_INTERVAL_NANOS = 50_000_000L; // 20 actions/sec steady rate
    private static final int MAX_BURST_TOKENS = 40;
    private static final int MAX_RATE_LIMIT_ENTRIES = 1024;
    private static final long RATE_LIMIT_IDLE_NANOS = 60_000_000_000L; // 60s; a bucket fully refills in ~2s, so older entries are equivalent to fresh ones
    private static final long CLEANUP_COOLDOWN_NANOS = 10_000_000_000L; // 10s between cleanup sweeps when the map stays large
    private static final Map<UUID, RateLimitState> RATE_LIMITS = new ConcurrentHashMap<>();
    private static volatile long lastCleanupNanos = System.nanoTime();

    private static final class RateLimitState {
        long lastNanos;
        int tokens = MAX_BURST_TOKENS;

        RateLimitState(long now) {
            this.lastNanos = now;
        }
    }

    /** Drops a player's rate-limit state, e.g. when they log out, so the map stays bounded by online players. */
    public static void removeRateLimit(UUID uuid) {
        RATE_LIMITS.remove(uuid);
    }

    private static boolean tryAcquireRateLimit(ServerPlayer player) {
        return tryAcquireRateLimit(player.getUUID());
    }

    // Package-private for tests (a ServerPlayer cannot be constructed without a live server).
    static boolean tryAcquireRateLimit(UUID playerId) {
        return tryAcquireRateLimit(playerId, System.nanoTime());
    }

    /**
     * #123 test seam: the same rate-limit decision with an injectable clock so refill and cleanup
     * boundaries can be tested with virtual time. Production behaviour is unchanged: the real
     * entry point delegates with {@link System#nanoTime()}.
     */
    static boolean tryAcquireRateLimit(UUID playerId, long now) {
        if (RATE_LIMITS.size() > MAX_RATE_LIMIT_ENTRIES && now - lastCleanupNanos > CLEANUP_COOLDOWN_NANOS) {
            lastCleanupNanos = now;
            // Evict only idle entries instead of clearing every player's limits.
            RATE_LIMITS.entrySet().removeIf(entry -> {
                RateLimitState s = entry.getValue();
                synchronized (s) {
                    return now - s.lastNanos > RATE_LIMIT_IDLE_NANOS;
                }
            });
        }
        RateLimitState state = RATE_LIMITS.computeIfAbsent(playerId, u -> new RateLimitState(now));
        synchronized (state) {
            long elapsed = now - state.lastNanos;
            if (elapsed >= REFILL_INTERVAL_NANOS) {
                int refill = (int) (elapsed / REFILL_INTERVAL_NANOS);
                if (state.tokens + refill >= MAX_BURST_TOKENS) {
                    state.tokens = MAX_BURST_TOKENS;
                    state.lastNanos = now;
                } else {
                    state.tokens += refill;
                    state.lastNanos += refill * REFILL_INTERVAL_NANOS;
                }
            }
            if (state.tokens <= 0) {
                return false;
            }
            state.tokens--;
            return true;
        }
    }

    private static volatile Consumer<SyncMilestonesPayload> clientSyncHandler = payload -> {
    };
    private static volatile Consumer<SyncExtraPayload> clientSyncExtraHandler = payload -> {
    };
    // F-150-69: the single optional S2C effect channel; default sink is a safe no-op.
    private static volatile Consumer<MilestoneEffectPayload> clientEffectHandler = payload -> {
    };

    private ModNetworking() {
    }

    public static void setClientSyncHandler(Consumer<SyncMilestonesPayload> handler) {
        clientSyncHandler = handler != null ? handler : payload -> {
        };
    }

    public static void setClientSyncExtraHandler(Consumer<SyncExtraPayload> handler) {
        clientSyncExtraHandler = handler != null ? handler : payload -> {
        };
    }

    public static void setClientEffectHandler(Consumer<MilestoneEffectPayload> handler) {
        clientEffectHandler = handler != null ? handler : payload -> {
        };
    }

    /** Registers the payload types and the server-bound receivers (common initializer). */
    public static void register() {
        PayloadTypeRegistry.serverboundPlay().register(RequestSyncPayload.TYPE, RequestSyncPayload.STREAM_CODEC);
        PayloadTypeRegistry.serverboundPlay().register(MilestoneActionPayload.TYPE, MilestoneActionPayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(SyncMilestonesPayload.TYPE, SyncMilestonesPayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(SyncExtraPayload.TYPE, SyncExtraPayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(MilestoneEffectPayload.TYPE, MilestoneEffectPayload.STREAM_CODEC);

        ServerPlayNetworking.registerGlobalReceiver(RequestSyncPayload.TYPE,
                (payload, context) -> handleRequestSync(payload, context.player()));
        ServerPlayNetworking.registerGlobalReceiver(MilestoneActionPayload.TYPE,
                (payload, context) -> handleAction(payload, context.player()));
    }

    /** Registers the client-bound receivers; called from the client entrypoint only. */
    public static void registerClientReceivers() {
        ClientPlayNetworking.registerGlobalReceiver(SyncMilestonesPayload.TYPE,
                (payload, context) -> handleSyncClient(payload));
        ClientPlayNetworking.registerGlobalReceiver(SyncExtraPayload.TYPE,
                (payload, context) -> handleSyncExtraClient(payload));
        ClientPlayNetworking.registerGlobalReceiver(MilestoneEffectPayload.TYPE,
                (payload, context) -> handleEffectClient(payload));
    }

    private static void handleRequestSync(RequestSyncPayload payload, ServerPlayer player) {
        if (player == null || !tryAcquireRateLimit(player)) {
            return;
        }
        ItemMilestoneLog.LOGGER.debug("[ItemMilestoneLog] Received RequestSyncPayload from {}",
                player.getGameProfile().name());
        MilestoneService.sendSync(player, true, null);
    }

    private static void handleAction(MilestoneActionPayload payload, ServerPlayer player) {
        if (player == null || !tryAcquireRateLimit(player)) {
            return;
        }
        MilestoneService.ActionResult result = switch (payload.action()) {
            case ADD_TARGET -> MilestoneService.addTarget(player, payload.argument(), payload.count());
            case ADD_HAND -> MilestoneService.addHandTarget(player, payload.count());
            case REMOVE_TARGET -> MilestoneService.removeTarget(player, payload.argument(), payload.count());
            case APPLY_PRESET -> MilestoneService.applyPreset(player, payload.argument());
            case RESET_RECORD -> MilestoneService.resetRecord(player, payload.argument(), payload.count());
            case RESET_ALL -> MilestoneService.resetAllRecords(player);
            case SAVE_PRESET -> MilestoneService.savePreset(player, payload.argument());
            case DELETE_PRESET -> MilestoneService.deletePreset(player, payload.argument());
            case MUTE_NOTIFICATION_SOUND -> MilestoneService.toggleMuteNotificationSounds(player);
        };
        MilestoneService.sendSync(player, false, result.message());
        if (result.success() && (payload.action() == MilestoneActionPayload.Action.SAVE_PRESET
                || payload.action() == MilestoneActionPayload.Action.DELETE_PRESET)) {
            MilestoneService.syncAllOnlineGuiPlayers(player.level().getServer(), player);
        }
    }

    private static void handleSyncClient(SyncMilestonesPayload payload) {
        ItemMilestoneLog.LOGGER.debug(
                "[ItemMilestoneLog] Received SyncMilestonesPayload (targets={}, records={}, presets={}, openScreen={})",
                payload.targets().size(), payload.records().size(), payload.presets().size(), payload.openScreen());
        clientSyncHandler.accept(payload);
    }

    private static void handleSyncExtraClient(SyncExtraPayload payload) {
        ItemMilestoneLog.LOGGER.debug(
                "[ItemMilestoneLog] Received SyncExtraPayload (worldFirsts={}, readOnlyPresets={})",
                payload.worldFirsts().size(), payload.readOnlyPresets().size());
        clientSyncExtraHandler.accept(payload);
    }

    private static void handleEffectClient(MilestoneEffectPayload payload) {
        clientEffectHandler.accept(payload);
    }
}
