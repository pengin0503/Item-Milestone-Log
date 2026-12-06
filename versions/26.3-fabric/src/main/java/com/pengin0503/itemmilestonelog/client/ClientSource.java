package com.pengin0503.itemmilestonelog.client;

import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.network.chat.Component;

import java.util.function.Supplier;

/**
 * Adapter that lets the mod's client command bodies keep the neoForge-shaped
 * {@code sendSuccess(Supplier, boolean)} / {@code sendFailure(Component)} calls on Fabric's
 * {@link FabricClientCommandSource}, which only offers {@code sendFeedback} / {@code sendError}.
 */
final class ClientSource {
    private final FabricClientCommandSource delegate;

    private ClientSource(FabricClientCommandSource delegate) {
        this.delegate = delegate;
    }

    static ClientSource of(com.mojang.brigadier.context.CommandContext<FabricClientCommandSource> context) {
        return new ClientSource(context.getSource());
    }

    void sendSuccess(Supplier<Component> message, boolean broadcastToOps) {
        delegate.sendFeedback(message.get());
    }

    void sendFailure(Component message) {
        delegate.sendError(message);
    }
}
