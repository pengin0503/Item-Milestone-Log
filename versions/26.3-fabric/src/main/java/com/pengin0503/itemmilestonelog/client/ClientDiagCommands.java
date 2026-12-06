package com.pengin0503.itemmilestonelog.client;

import com.pengin0503.itemmilestonelog.Platform;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.pengin0503.itemmilestonelog.ClientDiagRender;
import com.pengin0503.itemmilestonelog.ClientProfileStore;
import com.pengin0503.itemmilestonelog.LocalSyncCache;
import com.pengin0503.itemmilestonelog.PinStore;
import com.pengin0503.itemmilestonelog.SearchHistoryStore;
import com.pengin0503.itemmilestonelog.compat.McVersion;
import com.pengin0503.itemmilestonelog.network.MilestoneActionPayload;
import com.pengin0503.itemmilestonelog.network.MilestoneEffectPayload;
import com.pengin0503.itemmilestonelog.network.RequestSyncPayload;
import com.pengin0503.itemmilestonelog.network.SyncExtraPayload;
import com.pengin0503.itemmilestonelog.network.SyncMilestonesPayload;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * F-150-87 (N200): client-only {@code /imlclient diag}. Gathering happens here, in the version
 * tree; rendering happens in the pure {@link ClientDiagRender}. Nothing is sent to the server,
 * no log file is written and the server-side {@code CommandHelp} table is untouched.
 */
public final class ClientDiagCommands {
    private ClientDiagCommands() {
    }

    static LiteralArgumentBuilder<FabricClientCommandSource> build() {
        return LiteralArgumentBuilder.<FabricClientCommandSource>literal("diag")
                .executes(ClientDiagCommands::diag);
    }

    private static int diag(CommandContext<FabricClientCommandSource> context) {
        Minecraft mc = Minecraft.getInstance();
        ClientPacketListener connection = mc.getConnection();
        Path configDir = Platform.configDir();
        LocalSyncCache.LoadResult cached = LocalSyncCache.read(configDir, MilestoneHudOverlay.serverKey());
        LocalSyncCache.Snapshot snapshot = cached.snapshot();
        long fileBytes = 0L;
        try {
            fileBytes = Files.size(LocalSyncCache.fileFor(configDir));
        } catch (IOException | RuntimeException ignored) {
            // A missing/unreadable cache file is simply reported as zero bytes.
        }
        SyncMilestonesPayload live = ClientMilestoneHandler.currentSync();
        ClientDiagRender.Inputs inputs = new ClientDiagRender.Inputs(
                "fabric", McVersion.current().name(),
                channel(connection, RequestSyncPayload.TYPE),
                channel(connection, MilestoneActionPayload.TYPE),
                channel(connection, SyncMilestonesPayload.TYPE),
                channel(connection, SyncExtraPayload.TYPE),
                channel(connection, MilestoneEffectPayload.TYPE),
                new boolean[]{
                        KeyMappingHelper.getBoundKeyOf(ItemMilestoneLogClient.OPEN_GUI_MAPPING) != InputConstants.UNKNOWN,
                        KeyMappingHelper.getBoundKeyOf(ItemMilestoneLogClient.ADD_HOVERED_MAPPING) != InputConstants.UNKNOWN,
                        KeyMappingHelper.getBoundKeyOf(ItemMilestoneLogClient.MUTE_NOTIFICATION_SOUND_MAPPING) != InputConstants.UNKNOWN,
                        KeyMappingHelper.getBoundKeyOf(ItemMilestoneLogClient.COPY_RECENT_MAPPING) != InputConstants.UNKNOWN
                },
                cached.present(), snapshot.savedAtMillis(),
                snapshot.targets().size(), snapshot.records().size(), snapshot.presets().size(),
                fileBytes,
                ClientProfileStore.readAll(configDir).profiles().size(),
                PinStore.read(configDir).size(),
                SearchHistoryStore.read(configDir).size(),
                live == null ? 0 : live.targets().size(),
                live == null ? 0 : live.records().size(),
                live == null ? 0 : live.presets().size());
        MutableComponent out = Component.literal("");
        for (ClientDiagRender.Line line : ClientDiagRender.render(inputs)) {
            out.append("\n").append(Component.translatable(line.key(), (Object[]) line.args()));
        }
        ClientSource.of(context).sendSuccess(() -> out, false);
        return Command.SINGLE_SUCCESS;
    }

    /** Channel negotiation only; a missing channel is reported as "no" and never retried. */
    private static boolean channel(ClientPacketListener connection,
                                   net.minecraft.network.protocol.common.custom.CustomPacketPayload.Type<?> type) {
        return connection != null && net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.canSend(type);
    }

}
