package com.pengin0503.itemmilestonelog;

import com.mojang.logging.LogUtils;
import com.pengin0503.itemmilestonelog.compat.McCompat;
import com.pengin0503.itemmilestonelog.network.ModNetworking;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.resource.ResourceManagerHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.packs.PackType;
import org.slf4j.Logger;

import javax.annotation.Nullable;

/**
 * Item Milestone Log (Minecraft 26.3, Fabric).
 *
 * <p>This is the common ({@code main}) entrypoint: config, networking, commands, reload
 * listeners and the server lifecycle/tick wiring. The server pieces are registered here rather
 * than in the dedicated-server entrypoint so singleplayer integrated servers get them too.
 */
public class ItemMilestoneLog implements ModInitializer {
    public static final String MOD_ID = "itemmilestonelog";
    public static final Logger LOGGER = LogUtils.getLogger();

    /** Config file, in the Fabric config directory (kept outside the world data). */
    public static final String CONFIG_FILE = MOD_ID + ".json";

    /**
     * The server whose data pack reload is currently running. Fabric has no global
     * "current server" accessor, and the datapack preset listener needs it after a
     * {@code /reload}; it is set on {@code SERVER_STARTING} and cleared on stop.
     */
    private static volatile MinecraftServer currentServer;

    @Nullable
    public static MinecraftServer currentServer() {
        return currentServer;
    }

    @Override
    public void onInitialize() {
        Config.SPEC.load(Platform.configDir().resolve(CONFIG_FILE));

        McCompat.triggers().register();
        ModNetworking.register();

        CommandRegistrationCallback.EVENT.register((dispatcher, buildContext, selection) ->
                MilestoneCommands.register(buildContext, dispatcher));

        ResourceManagerHelper.get(PackType.SERVER_DATA)
                .registerReloadListener(new DatapackPresetReloadListener());

        // F-140-2 / review 4-1 defense in depth: run our corruption-evacuation hook before other
        // mods' server-start listeners so the on-disk SavedData is preserved first. Fabric's
        // SERVER_STARTING has no priorities; the hook runs at the start of our own listener, and
        // this mod registers no other SERVER_STARTING listener before it.
        ServerLifecycleEvents.SERVER_STARTING.register(ItemMilestoneLog::onServerStarting);
        ServerLifecycleEvents.SERVER_STARTED.register(ItemMilestoneLog::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPING.register(MilestoneServerStop::onServerStopping);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> onServerStopped());
        ServerLifecycleEvents.AFTER_SAVE.register(
                (server, flush, suppressLog) -> MilestoneBackup.onAfterSave(server));
        ServerTickEvents.END_SERVER_TICK.register(ItemMilestoneLog::onServerTick);

        // Tracker wires the player/tick/datapack events and rebuilds the tag cache.
        Tracker.register();

        LOGGER.info("Item Milestone Log loaded (Fabric, Minecraft 26.3)");
    }

    private static void onServerStarting(MinecraftServer server) {
        currentServer = server;
        // F-140-3 (N45): fresh daemon I/O executor for every server session.
        MilestoneServerStop.onServerStarting();
        // step 7 PR-8 (F-150-111): load <world>/itemmilestonelog/discord-retry.json on the I/O thread.
        DiscordNotifier.startRetryQueue(server);
        int custom = Presets.reload();
        LOGGER.info("[ItemMilestoneLog] Loaded {} preset(s) ({} custom)", Presets.names().size(), custom);
        MilestoneService.warnUnknownFirstJoinPresets();
        MilestoneService.warnUnknownNextPresets();
        MilestoneBackup.initForServer(server);
        // F-140-2 (N141): preserve the on-disk file before the first save can overwrite it.
        CorruptionEvacuation.onServerStarting(server);
    }

    private static void onServerStarted(MinecraftServer server) {
        if (!server.isDedicatedServer()) {
            DiscordNotifier.warnIfWebhookConfiguredInSingleplayer();
        }
        ScoreboardSync.refreshAll(server);
        DiscordNotifier.checkDigestOnServerStart(server);
    }

    private static void onServerTick(MinecraftServer server) {
        DiscordNotifier.tickDigest(server);
    }

    private static void onServerStopped() {
        // F-140-4: clear executor/import state so the next world creates a fresh executor.
        MilestoneServerStop.onServerStopped();
        MilestoneBackup.resetState();
        DiscordNotifier.resetDigestThrottler();
        // F21: data pack presets belong to this world; do not carry them into the next one.
        Presets.clearDatapackPresets();
        currentServer = null;
    }
}
