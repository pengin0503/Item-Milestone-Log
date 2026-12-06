package com.pengin0503.itemmilestonelog.permission;

import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import javax.annotation.Nullable;

/**
 * Loader-neutral stand-in for the NeoForge permission node the Fabric port used to expose.
 *
 * <p>The names come from the shared, unit-tested {@link
 * com.pengin0503.itemmilestonelog.MilestonePermissionLogic} table. On the Fabric build the
 * default resolver is the vanilla level-2 check (the same fallback NeoForge's permission API
 * uses when no permission handler is installed), so node access and legacy OP access stay
 * identical. A future permission-mod integration can replace the resolver without changing
 * any call site.
 */
public final class PermissionNode<T> {
    /** Resolves a node value for an online player; the NeoForge default resolver's shape. */
    @FunctionalInterface
    public interface PermissionResolver<T> {
        T resolve(@Nullable ServerPlayer player);
    }

    private final String fullName;
    private final PermissionResolver<T> defaultResolver;
    private final Component readableName;
    private final Component description;

    private PermissionNode(String fullName, PermissionResolver<T> defaultResolver,
                           @Nullable Component readableName, @Nullable Component description) {
        this.fullName = fullName;
        this.defaultResolver = defaultResolver;
        this.readableName = readableName;
        this.description = description;
    }

    public static <T> PermissionNode<T> of(String fullName, PermissionResolver<T> defaultResolver) {
        return new PermissionNode<>(fullName, defaultResolver, null, null);
    }

    /** Returns a copy carrying the human-readable name/description used by permission-mod UIs. */
    public PermissionNode<T> withInformation(Component readableName, Component description) {
        return new PermissionNode<>(fullName, defaultResolver, readableName, description);
    }

    /** The node's fully qualified name, e.g. {@code itemmilestonelog.admin}. */
    public String fullName() {
        return fullName;
    }

    /** The node's default resolver. */
    public PermissionResolver<T> getDefaultResolver() {
        return defaultResolver;
    }

    /** Human-readable name, or {@code null} for nodes without metadata. */
    @Nullable
    public Component getReadableName() {
        return readableName;
    }

    /** Description, or {@code null} for nodes without metadata. */
    @Nullable
    public Component getDescription() {
        return description;
    }

    /** Resolves this node for an online player through the default resolver. */
    @Nullable
    public T resolve(@Nullable ServerPlayer player) {
        return defaultResolver.resolve(player);
    }

    @Override
    public String toString() {
        return fullName;
    }
}
