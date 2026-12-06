package com.pengin0503.itemmilestonelog;

import net.fabricmc.api.DedicatedServerModInitializer;

/**
 * Item Milestone Log (Minecraft 26.3, Fabric) — dedicated-server entrypoint.
 *
 * <p>All behaviour that must also run in a singleplayer integrated server is registered from
 * the common entrypoint ({@link ItemMilestoneLog}) instead. This entrypoint exists so a
 * dedicated server has an explicit loader entrypoint for the mod and so dedicated-only
 * startup diagnostics have a place to live.
 */
public final class ItemMilestoneLogServer implements DedicatedServerModInitializer {
    @Override
    public void onInitializeServer() {
        ItemMilestoneLog.LOGGER.info("Item Milestone Log dedicated-server entrypoint initialized");
    }
}
