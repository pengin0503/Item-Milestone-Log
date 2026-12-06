package com.pengin0503.itemmilestonelog;

import com.pengin0503.itemmilestonelog.permission.PermissionNode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import javax.annotation.Nullable;
import java.util.List;

/**
 * F43 / F-150-51: permission nodes for the mod's admin-gated commands, on Fabric.
 *
 * <p>Fabric has no permission API in the vanilla game, so the default resolver of every node is
 * the vanilla level-2 check - exactly the fallback the NeoForge tree used when no permission
 * handler was installed. {@link #check(CommandSourceStack, PermissionNode, boolean)} is still the
 * single decision point used by command {@code requires} predicates and the {@code isPrivileged}
 * sites, and it keeps the shared migration rule from {@link MilestonePermissionLogic}:
 * <ul>
 *   <li>player source: the call site's legacy check OR the node's resolved value;</li>
 *   <li>non-player source (console / RCON / command block / functions): the legacy check only -
 *       no node is ever resolved without a {@link ServerPlayer}.</li>
 * </ul>
 * Because the node is ORed with the legacy check, a node can grant access but cannot revoke OP
 * access. Node names and metadata live in the shared, unit-tested
 * {@link MilestonePermissionLogic} table.
 */
public final class MilestonePermissions {
    /** The single level-2 default resolver shared by all sixteen nodes. */
    private static final PermissionNode.PermissionResolver<Boolean> DEFAULT_RESOLVER =
            player -> player != null && Commands.LEVEL_GAMEMASTERS.check(player.permissions());

    public static final PermissionNode<Boolean> ADMIN = node(MilestonePermissionLogic.ADMIN);
    public static final PermissionNode<Boolean> FIRSTS_RESET = node(MilestonePermissionLogic.FIRSTS_RESET);
    public static final PermissionNode<Boolean> EXPORT_ALL = node(MilestonePermissionLogic.EXPORT_ALL);
    public static final PermissionNode<Boolean> IMPORT_ALL = node(MilestonePermissionLogic.IMPORT_ALL);
    public static final PermissionNode<Boolean> PRUNEDATA = node(MilestonePermissionLogic.PRUNEDATA);
    public static final PermissionNode<Boolean> RENAMEITEM = node(MilestonePermissionLogic.RENAMEITEM);
    public static final PermissionNode<Boolean> DISCORDTEST = node(MilestonePermissionLogic.DISCORDTEST);
    public static final PermissionNode<Boolean> PRESETS_MANAGE = node(MilestonePermissionLogic.PRESETS_MANAGE);
    public static final PermissionNode<Boolean> VIEWHIDDEN = node(MilestonePermissionLogic.VIEWHIDDEN);

    // F-150-51 (N89): seven step-5 nodes appended after the nine F43 nodes. The declarations above
    // are byte-for-byte unchanged, and the default resolver below is shared by all sixteen nodes.
    public static final PermissionNode<Boolean> DOCTOR = documentedNode(MilestonePermissionLogic.DOCTOR);
    public static final PermissionNode<Boolean> DEBUG = documentedNode(MilestonePermissionLogic.DEBUG);
    public static final PermissionNode<Boolean> DISCORD_STATUS = documentedNode(MilestonePermissionLogic.DISCORD_STATUS);
    public static final PermissionNode<Boolean> DISCORD_DIGEST = documentedNode(MilestonePermissionLogic.DISCORD_DIGEST);
    public static final PermissionNode<Boolean> BACKUP_MANAGE = documentedNode(MilestonePermissionLogic.BACKUP_MANAGE);
    public static final PermissionNode<Boolean> BACKUP_VIEW = documentedNode(MilestonePermissionLogic.BACKUP_VIEW);
    public static final PermissionNode<Boolean> AUDIT_VIEW = documentedNode(MilestonePermissionLogic.AUDIT_VIEW);

    /** Every node this build documents: the nine F43 nodes, then the seven F-150-51 nodes. */
    public static final List<PermissionNode<?>> NODES = List.of(
            ADMIN,
            FIRSTS_RESET,
            EXPORT_ALL,
            IMPORT_ALL,
            PRUNEDATA,
            RENAMEITEM,
            DISCORDTEST,
            PRESETS_MANAGE,
            VIEWHIDDEN,
            DOCTOR,
            DEBUG,
            DISCORD_STATUS,
            DISCORD_DIGEST,
            BACKUP_MANAGE,
            BACKUP_VIEW,
            AUDIT_VIEW);

    private MilestonePermissions() {
    }

    private static PermissionNode<Boolean> node(String fullName) {
        return PermissionNode.of(fullName, DEFAULT_RESOLVER);
    }

    /** Gives a new node the human-readable name/description keys recommended by permission mods. */
    private static PermissionNode<Boolean> documentedNode(String fullName) {
        return node(fullName).withInformation(
                Component.translatable("permission.name." + fullName),
                Component.translatable("permission.desc." + fullName));
    }

    /**
     * F43 decision for a command source: legacy check OR node for players; legacy check only for
     * non-player sources (a node is never resolved without a {@link ServerPlayer}).
     */
    public static boolean check(@Nullable CommandSourceStack source,
                                PermissionNode<Boolean> node,
                                boolean legacyAllowed) {
        return check(source != null ? source.getPlayer() : null, node, legacyAllowed);
    }

    /** F43 decision for a player-only site (GUI preset save/delete, sync payload capability). */
    public static boolean check(@Nullable ServerPlayer player,
                                PermissionNode<Boolean> node,
                                boolean legacyAllowed) {
        boolean playerSource = player != null;
        // Non-player sources have no player to resolve; pass the neutral gate so the shared check
        // reduces to the legacy permission-level result only.
        boolean nodeGranted = !playerSource || Boolean.TRUE.equals(node.resolve(player));
        return MilestonePermissionLogic.check(playerSource, legacyAllowed, nodeGranted);
    }

    /** The legacy vanilla gate this build uses for every admin node. */
    public static boolean legacyAdmin(CommandSourceStack source) {
        return Commands.hasPermission(Commands.LEVEL_GAMEMASTERS).test(source);
    }
}
