package com.pengin0503.itemmilestonelog.client;

import com.pengin0503.itemmilestonelog.ItemMilestoneLog;
import com.pengin0503.itemmilestonelog.network.MilestoneEffectPayload;
import com.pengin0503.itemmilestonelog.network.ModNetworking;
import com.pengin0503.itemmilestonelog.network.SyncExtraPayload;
import com.pengin0503.itemmilestonelog.network.SyncMilestonesPayload;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;

/**
 * Client-bound payload receivers.
 *
 * <p>Kept out of {@link ModNetworking} on purpose: the main initializer runs on a dedicated
 * server, where client-only Fabric classes must never be resolved. Fabric's client handlers run
 * on the client thread, so they dispatch straight into the existing client handlers.
 */
public final class ClientNetworking {
    private ClientNetworking() {
    }

    /** Registers the three optional S2C receivers; called from the client entrypoint only. */
    public static void register() {
        ClientPlayNetworking.registerGlobalReceiver(SyncMilestonesPayload.TYPE,
                (payload, context) -> handleSync(payload));
        ClientPlayNetworking.registerGlobalReceiver(SyncExtraPayload.TYPE,
                (payload, context) -> handleSyncExtra(payload));
        ClientPlayNetworking.registerGlobalReceiver(MilestoneEffectPayload.TYPE,
                (payload, context) -> handleEffect(payload));
    }

    private static void handleSync(SyncMilestonesPayload payload) {
        ItemMilestoneLog.LOGGER.debug(
                "[ItemMilestoneLog] Received SyncMilestonesPayload (targets={}, records={}, presets={}, openScreen={})",
                payload.targets().size(), payload.records().size(), payload.presets().size(), payload.openScreen());
        ModNetworking.dispatchClientSync(payload);
    }

    private static void handleSyncExtra(SyncExtraPayload payload) {
        ItemMilestoneLog.LOGGER.debug(
                "[ItemMilestoneLog] Received SyncExtraPayload (worldFirsts={}, readOnlyPresets={})",
                payload.worldFirsts().size(), payload.readOnlyPresets().size());
        ModNetworking.dispatchClientSyncExtra(payload);
    }

    private static void handleEffect(MilestoneEffectPayload payload) {
        ModNetworking.dispatchClientEffect(payload);
    }
}
