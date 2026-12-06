package com.pengin0503.itemmilestonelog.client;

import com.pengin0503.itemmilestonelog.Platform;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.pengin0503.itemmilestonelog.ClientBackupRotation;
import com.pengin0503.itemmilestonelog.ClientCarryStore;
import com.pengin0503.itemmilestonelog.ClientExportLogic;
import com.pengin0503.itemmilestonelog.ClientProfileStore;
import com.pengin0503.itemmilestonelog.ClientStorageIO;
import com.pengin0503.itemmilestonelog.Config;
import com.pengin0503.itemmilestonelog.LocalSyncCache;
import com.pengin0503.itemmilestonelog.PinStore;
import com.pengin0503.itemmilestonelog.SearchHistoryStore;
import com.pengin0503.itemmilestonelog.network.SyncMilestonesPayload;
import com.pengin0503.itemmilestonelog.network.TargetEntry;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * F-150-62 (N113): client-only {@code /imlclient pin} command tree. It is registered through
 * {@code RegisterClientCommandsEvent} (D-150-185) — the server command registry, permissions and
 * {@code CommandHelp} are untouched. Pins are stored locally and only ids present in the current
 * sync snapshot can be added.
 */
public final class ClientPinCommands {
    static final String ROOT = "imlclient";
    static final String PIN = "pin";

    private ClientPinCommands() {
    }

    /** Builds the tree so a plain JUnit test can assert its shape without a Minecraft runtime. */
    public static LiteralArgumentBuilder<FabricClientCommandSource> build() {
        return LiteralArgumentBuilder.<FabricClientCommandSource>literal(ROOT)
                .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal(PIN)
                        .executes(ClientPinCommands::help)
                        .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("add")
                                .then(com.mojang.brigadier.builder.RequiredArgumentBuilder
                                        .<FabricClientCommandSource, String>argument("id", StringArgumentType.greedyString())
                                        .executes(ClientPinCommands::add)))
                        .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("remove")
                                .then(com.mojang.brigadier.builder.RequiredArgumentBuilder
                                        .<FabricClientCommandSource, String>argument("id", StringArgumentType.greedyString())
                                        .executes(ClientPinCommands::remove)))
                        .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("list")
                                .executes(ClientPinCommands::list))
                        .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("clear")
                                .executes(ClientPinCommands::clear)))
                // F-150-84: client-only history cleanup; no server command or help entry.
                .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("history")
                        .executes(ClientPinCommands::historyHelp)
                        .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("clear")
                                .executes(ClientPinCommands::historyClear)))
                // PR-5: all three subcommands touch client-local files only (no server data).
                .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("export")
                        .executes(ClientPinCommands::exportHelp)
                        .then(com.mojang.brigadier.builder.RequiredArgumentBuilder
                                .<FabricClientCommandSource, String>argument("format", StringArgumentType.word())
                                .executes(ClientPinCommands::exportData)))
                .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("backup")
                        .executes(ClientPinCommands::backup))
                .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("carry")
                        .executes(ClientPinCommands::carryHelp)
                        .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("export")
                                .executes(ClientPinCommands::carryExport))
                        .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("import")
                                .executes(ClientPinCommands::carryImport))
                        .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("list")
                                .executes(ClientPinCommands::carryList)))
                // F-150-64: offline cache browsing through the existing MilestoneScreen.
                .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("cache")
                        .executes(ClientPinCommands::cacheHelp)
                        .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("open")
                                .executes(ClientPinCommands::cacheOpen)))
                // F-150-72: per-server display profiles, client-only (D-150-185).
                .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("profile")
                        .executes(ClientPinCommands::profileHelp)
                        .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("save")
                                .executes(ClientPinCommands::profileSave))
                        .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("list")
                                .executes(ClientPinCommands::profileList))
                        .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("clear")
                                .executes(ClientPinCommands::profileClear)))
                // F-150-87 (N200): client-only diagnostics; no server help entry is added.
                .then(ClientDiagCommands.build());
    }

    public static void register(CommandDispatcher<FabricClientCommandSource> dispatcher) {
        dispatcher.register(build());
    }

    private static Path configDir() {
        return Platform.configDir();
    }

    private static int help(CommandContext<FabricClientCommandSource> context) {
        ClientSource.of(context).sendSuccess(() -> Component.translatable(
                "command.itemmilestonelog.imlclient.pin.help"), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int add(CommandContext<FabricClientCommandSource> context) {
        String raw = StringArgumentType.getString(context, "id");
        PinStore.AddResult result = PinStore.add(configDir(), raw, MilestoneHudOverlay.availableIds());
        switch (result.outcome()) {
            case ADDED -> {
                MilestoneHudOverlay.onPinsChanged();
                success(context, "command.itemmilestonelog.imlclient.pin.add", raw);
            }
            case DUPLICATE -> failure(context, "command.itemmilestonelog.imlclient.pin.duplicate", raw);
            case INVALID_ID -> failure(context, "command.itemmilestonelog.imlclient.pin.invalid", raw);
            case NO_SYNC -> ClientSource.of(context).sendFailure(Component.translatable(
                    "message.itemmilestonelog.pin_no_sync"));
            case NOT_IN_SYNC -> failure(context,
                    "command.itemmilestonelog.imlclient.pin.not_in_sync", raw);
        }
        return Command.SINGLE_SUCCESS;
    }

    private static int remove(CommandContext<FabricClientCommandSource> context) {
        String raw = StringArgumentType.getString(context, "id");
        if (PinStore.remove(configDir(), raw)) {
            MilestoneHudOverlay.onPinsChanged();
            success(context, "command.itemmilestonelog.imlclient.pin.remove", raw);
        } else {
            failure(context, "command.itemmilestonelog.imlclient.pin.invalid", raw);
        }
        return Command.SINGLE_SUCCESS;
    }

    private static int list(CommandContext<FabricClientCommandSource> context) {
        List<PinStore.Pin> pins = PinStore.read(configDir());
        if (pins.isEmpty()) {
            ClientSource.of(context).sendSuccess(() -> Component.translatable(
                    "command.itemmilestonelog.imlclient.pin.list_empty"), false);
            return Command.SINGLE_SUCCESS;
        }
        MutableComponent lines = Component.literal("");
        for (PinStore.Pin pin : pins) {
            lines.append(Component.literal("\n- " + pin.encoded()));
        }
        ClientSource.of(context).sendSuccess(() -> Component.translatable(
                "command.itemmilestonelog.imlclient.pin.list", pins.size()).append(lines), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int clear(CommandContext<FabricClientCommandSource> context) {
        int count = PinStore.read(configDir()).size();
        PinStore.clear(configDir());
        MilestoneHudOverlay.onPinsChanged();
        ClientSource.of(context).sendSuccess(() -> Component.translatable(
                "command.itemmilestonelog.imlclient.pin.clear", count), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int historyHelp(CommandContext<FabricClientCommandSource> context) {
        ClientSource.of(context).sendSuccess(() -> Component.translatable(
                "command.itemmilestonelog.imlclient.history.help"), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int historyClear(CommandContext<FabricClientCommandSource> context) {
        int count = SearchHistoryStore.read(configDir()).size();
        SearchHistoryStore.clear(configDir());
        ClientSource.of(context).sendSuccess(() -> Component.translatable(
                "command.itemmilestonelog.imlclient.history.clear", count), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int exportHelp(CommandContext<FabricClientCommandSource> context) {
        ClientSource.of(context).sendSuccess(() -> Component.translatable(
                "command.itemmilestonelog.imlclient.export.help"), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int exportData(CommandContext<FabricClientCommandSource> context) {
        String format = StringArgumentType.getString(context, "format").toLowerCase(Locale.ROOT);
        if (!"json".equals(format) && !"csv".equals(format)) {
            failure(context, "command.itemmilestonelog.imlclient.export.invalid", format);
            return Command.SINGLE_SUCCESS;
        }
        SyncMilestonesPayload live = ClientMilestoneHandler.currentSync();
        LocalSyncCache.Snapshot snapshot = live != null ? ClientLocalOutput.cacheSnapshot(live)
                : LocalSyncCache.read(configDir(), MilestoneHudOverlay.serverKey()).snapshot();
        if (snapshot == null) {
            ClientSource.of(context).sendFailure(Component.translatable(
                    "command.itemmilestonelog.imlclient.export.no_sync"));
            return Command.SINGLE_SUCCESS;
        }
        try {
            ClientExportLogic.Result result = ClientExportLogic.export(configDir(),
                    Config.CLIENT_EXPORT_DIR.get(), format, snapshot,
                    live == null || snapshot.offline(), Instant.now(), ZoneId.systemDefault());
            success(context, "message.itemmilestonelog.export_written",
                    result.file().getFileName().toString());
        } catch (IOException | RuntimeException e) {
            failure(context, "command.itemmilestonelog.imlclient.export.failed",
                    String.valueOf(e.getMessage()));
        }
        return Command.SINGLE_SUCCESS;
    }

    private static int backup(CommandContext<FabricClientCommandSource> context) {
        if (!Files.exists(LocalSyncCache.fileFor(configDir()))) {
            ClientSource.of(context).sendFailure(Component.translatable(
                    "command.itemmilestonelog.imlclient.backup.missing"));
            return Command.SINGLE_SUCCESS;
        }
        try {
            ClientBackupRotation.Result result = ClientBackupRotation.rotate(configDir(),
                    Instant.now(), ZoneId.systemDefault(), Config.CLIENT_BACKUP_GENERATIONS.get());
            if (!result.written()) {
                ClientSource.of(context).sendFailure(Component.translatable(
                        "command.itemmilestonelog.imlclient.backup.missing"));
                return Command.SINGLE_SUCCESS;
            }
            success(context, "command.itemmilestonelog.imlclient.backup.written",
                    result.backupFile().getFileName().toString());
        } catch (RuntimeException e) {
            failure(context, "command.itemmilestonelog.imlclient.backup.failed",
                    String.valueOf(e.getMessage()));
        }
        return Command.SINGLE_SUCCESS;
    }

    private static int carryHelp(CommandContext<FabricClientCommandSource> context) {
        ClientSource.of(context).sendSuccess(() -> Component.translatable(
                "command.itemmilestonelog.imlclient.carry.help"), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int carryExport(CommandContext<FabricClientCommandSource> context) {
        List<ClientCarryStore.Entry> pins = new ArrayList<>();
        for (PinStore.Pin pin : PinStore.read(configDir())) {
            pins.add(new ClientCarryStore.Entry(pin.itemId(), pin.count()));
        }
        List<ClientCarryStore.Entry> targets = new ArrayList<>();
        SyncMilestonesPayload live = ClientMilestoneHandler.currentSync();
        if (live != null) {
            for (TargetEntry target : live.targets()) {
                if (target.personal() && !target.defaultTarget()) {
                    targets.add(new ClientCarryStore.Entry(target.itemId(), target.count()));
                }
            }
        }
        try {
            int count = ClientCarryStore.export(configDir(), pins, targets);
            success(context, "command.itemmilestonelog.imlclient.carry.export", String.valueOf(count));
            localOnlyNotice(context);
        } catch (IOException | RuntimeException e) {
            failure(context, "command.itemmilestonelog.imlclient.carry.failed",
                    String.valueOf(e.getMessage()));
        }
        return Command.SINGLE_SUCCESS;
    }

    private static int carryImport(CommandContext<FabricClientCommandSource> context) {
        List<ClientCarryStore.Entry> entries = ClientCarryStore.importCandidates(configDir());
        success(context, "command.itemmilestonelog.imlclient.carry.import",
                String.valueOf(entries.size()));
        showCandidates(context, entries);
        localOnlyNotice(context);
        return Command.SINGLE_SUCCESS;
    }

    /** F-150-85-1: shows the in-memory, display-only candidate list; never sends to a server. */
    private static int carryList(CommandContext<FabricClientCommandSource> context) {
        List<ClientCarryStore.Entry> entries = ClientCarryStore.imported();
        success(context, "command.itemmilestonelog.imlclient.carry.list",
                String.valueOf(entries.size()));
        showCandidates(context, entries);
        localOnlyNotice(context);
        return Command.SINGLE_SUCCESS;
    }

    private static void showCandidates(CommandContext<FabricClientCommandSource> context,
                                       List<ClientCarryStore.Entry> entries) {
        if (entries.isEmpty()) {
            return;
        }
        MutableComponent lines = Component.literal("");
        for (ClientCarryStore.Entry entry : entries) {
            lines.append(Component.literal("\n- " + entry.encoded()));
        }
        ClientSource.of(context).sendSuccess(() -> lines, false);
    }

    private static int cacheHelp(CommandContext<FabricClientCommandSource> context) {
        ClientSource.of(context).sendSuccess(() -> Component.translatable(
                "command.itemmilestonelog.imlclient.cache.help"), false);
        return Command.SINGLE_SUCCESS;
    }

    /** F-150-64-4: opens the cached snapshot read-only, or reports that there is no data. */
    private static int cacheOpen(CommandContext<FabricClientCommandSource> context) {
        if (!ClientMilestoneHandler.openOfflineCacheView(configDir())) {
            ClientSource.of(context).sendFailure(Component.translatable(
                    "command.itemmilestonelog.imlclient.cache.empty"));
            return Command.SINGLE_SUCCESS;
        }
        ClientSource.of(context).sendSuccess(() -> Component.translatable(
                "command.itemmilestonelog.imlclient.cache.opened"), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int profileHelp(CommandContext<FabricClientCommandSource> context) {
        ClientSource.of(context).sendSuccess(() -> Component.translatable(
                "command.itemmilestonelog.imlclient.profile.help"), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int profileSave(CommandContext<FabricClientCommandSource> context) {
        String key = MilestoneHudOverlay.serverKey();
        if (!ClientStorageIO.isServerKey(key)) {
            noServerProfile(context);
            return Command.SINGLE_SUCCESS;
        }
        Map<String, String> overrides = MilestoneHudOverlay.effectiveOptions().toOverrides();
        ClientProfileStore.save(configDir(), key, overrides);
        MilestoneHudOverlay.reloadOptions();
        success(context, "command.itemmilestonelog.imlclient.profile.saved",
                String.valueOf(overrides.size()));
        return Command.SINGLE_SUCCESS;
    }

    private static int profileList(CommandContext<FabricClientCommandSource> context) {
        Map<String, Map<String, String>> profiles = ClientProfileStore.readAll(configDir()).profiles();
        success(context, "command.itemmilestonelog.imlclient.profile.list",
                String.valueOf(profiles.size()));
        MutableComponent lines = Component.literal("");
        for (Map.Entry<String, Map<String, String>> entry : profiles.entrySet()) {
            lines.append(Component.literal("\n- " + entry.getKey() + "=" + entry.getValue()));
        }
        ClientSource.of(context).sendSuccess(() -> lines, false);
        return Command.SINGLE_SUCCESS;
    }

    private static int profileClear(CommandContext<FabricClientCommandSource> context) {
        String key = MilestoneHudOverlay.serverKey();
        if (!ClientStorageIO.isServerKey(key)) {
            noServerProfile(context);
            return Command.SINGLE_SUCCESS;
        }
        ClientProfileStore.clear(configDir(), key);
        MilestoneHudOverlay.reloadOptions();
        ClientSource.of(context).sendSuccess(() -> Component.translatable(
                "command.itemmilestonelog.imlclient.profile.cleared"), false);
        return Command.SINGLE_SUCCESS;
    }

    private static void noServerProfile(CommandContext<FabricClientCommandSource> context) {
        ClientSource.of(context).sendFailure(Component.translatable(
                "command.itemmilestonelog.imlclient.profile.no_server"));
    }

    private static void localOnlyNotice(CommandContext<FabricClientCommandSource> context) {
        ClientSource.of(context).sendSuccess(() -> Component.translatable(
                "message.itemmilestonelog.carry_local_only"), false);
    }

    private static void success(CommandContext<FabricClientCommandSource> context, String key, String arg) {
        ClientSource.of(context).sendSuccess(() -> Component.translatable(key, arg), false);
    }

    private static void failure(CommandContext<FabricClientCommandSource> context, String key, String arg) {
        ClientSource.of(context).sendFailure(Component.translatable(key, arg));
    }
}
