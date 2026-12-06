package com.pengin0503.itemmilestonelog.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.pengin0503.itemmilestonelog.AccessibilityPolicy;
import com.pengin0503.itemmilestonelog.ClientPrefsStore;
import com.pengin0503.itemmilestonelog.Config;
import com.pengin0503.itemmilestonelog.ExternalIntegrationGate;
import com.pengin0503.itemmilestonelog.HoverCountPolicy;
import com.pengin0503.itemmilestonelog.HoverItemCache;
import com.pengin0503.itemmilestonelog.HoverShortcutPolicy;
import com.pengin0503.itemmilestonelog.ItemMilestoneLog;
import com.pengin0503.itemmilestonelog.Platform;
import com.pengin0503.itemmilestonelog.UnboundKeyHintPolicy;
import com.pengin0503.itemmilestonelog.compat.client.ClientCompat;
import com.pengin0503.itemmilestonelog.network.MilestoneActionPayload;
import com.pengin0503.itemmilestonelog.network.ModNetworking;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.item.v1.ItemTooltipCallback;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingContext;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Client-only entrypoint for Item Milestone Log (Minecraft 26.3, Fabric).
 *
 * <p>Wiring differences from the NeoForge tree, all documented in SUMMARY.md:
 * key mappings use {@link KeyMappingHelper} + {@link KeyMappingContext}, screen input uses the
 * Fabric screen events, the HUD uses {@link HudElementRegistry}, chat styling uses
 * {@code ClientReceiveMessageEvents}, and the client sound filter has no event to hook (graceful
 * degradation: no client-side sound suppression).
 */
public final class ItemMilestoneLogClient implements ClientModInitializer {
    // KeyMapping.Category.register is the Fabric/vanilla equivalent of NeoForge's
    // RegisterKeyMappingsEvent#registerCategory: it adds the category to the Controls list.
    public static final KeyMapping.Category KEY_CATEGORY = KeyMapping.Category.register(
            Identifier.fromNamespaceAndPath(ItemMilestoneLog.MOD_ID, "general"));
    public static final String KEY_OPEN_GUI = "key." + ItemMilestoneLog.MOD_ID + ".open_gui";
    public static final String KEY_ADD_HOVERED = "key." + ItemMilestoneLog.MOD_ID + ".add_hovered";
    public static final String KEY_MUTE_NOTIFICATION_SOUND =
            "key." + ItemMilestoneLog.MOD_ID + ".mute_notification_sound";

    /** F-150-71 (N68): fourth and final key; unbound by default like the other three. */
    public static final String KEY_COPY_RECENT = "key." + ItemMilestoneLog.MOD_ID + ".copy_recent";

    // No default key: M, the obvious choice, is also the full-screen map key of FTB Chunks,
    // which All the Mods 10 includes (issue #17). Players pick a key under Controls.
    public static final KeyMapping OPEN_GUI_MAPPING = new KeyMapping(
            KEY_OPEN_GUI,
            InputConstants.Type.KEYBOARD,
            InputConstants.UNKNOWN.getValue(),
            KEY_CATEGORY
    );

    // Same category as the GUI key and also unbound by default (F41). Registered with the
    // IN_SCREEN context so it is only active while a screen is open.
    public static final KeyMapping ADD_HOVERED_MAPPING = new KeyMapping(
            KEY_ADD_HOVERED,
            InputConstants.Type.KEYBOARD,
            InputConstants.UNKNOWN.getValue(),
            KEY_CATEGORY
    );

    // F-150-50 (N121): third optional key, unbound by default like the existing two.
    public static final KeyMapping MUTE_NOTIFICATION_SOUND_MAPPING = new KeyMapping(
            KEY_MUTE_NOTIFICATION_SOUND,
            InputConstants.Type.KEYBOARD,
            InputConstants.UNKNOWN.getValue(),
            KEY_CATEGORY
    );

    // F-150-71 (N68): fourth optional key. InputConstants.UNKNOWN avoids the FTB Chunks M-key
    // collision (issue #17) and keeps four total key mappings in every tree.
    public static final KeyMapping COPY_RECENT_MAPPING = new KeyMapping(
            KEY_COPY_RECENT,
            InputConstants.Type.KEYBOARD,
            InputConstants.UNKNOWN.getValue(),
            KEY_CATEGORY
    );

    private static final Identifier HUD_ELEMENT_ID =
            Identifier.fromNamespaceAndPath(ItemMilestoneLog.MOD_ID, "hud");

    // F-150-77: one-time, delayed local hint; all four bindings are inspected now.
    private static final UnboundKeyHintPolicy UNBOUND_HINT = new UnboundKeyHintPolicy();
    private static boolean unboundHintStored;
    private static boolean keyConflictChecked;
    // F-150-59: soft integration only. No JEI/EMI/REI class or API is referenced; when none of
    // the three is loaded, the tooltip cache is never populated (a pure no-op).
    private static boolean hoverModsPresent;
    // F-150-73: soft integration flags, read only once at client construction.
    private static boolean externalJade;
    private static boolean externalWthit;
    private static boolean externalTop;
    /** Last client-side health value, for the damage-triggered HUD retreat (F-150-80). */
    private static float lastHealth = Float.NaN;

    @Override
    public void onInitializeClient() {
        hoverModsPresent = Platform.isModLoaded("jei") || Platform.isModLoaded("emi")
                || Platform.isModLoaded("rei");
        // F-150-73: one ModList-equivalent check at construction; never reflect into these mods.
        externalJade = Platform.isModLoaded("jade");
        externalWthit = Platform.isModLoaded("wthit");
        externalTop = Platform.isModLoaded("top");

        ModNetworking.setClientSyncHandler(payload -> {
            ClientMilestoneHandler.onSyncReceived(payload);
            // Fabric has no client "tags updated" event; refresh the tooltip index on every sync.
            ClientMilestoneHandler.onTagsUpdated();
        });
        ModNetworking.setClientSyncExtraHandler(ClientMilestoneHandler::onSyncExtraReceived);
        ModNetworking.setClientEffectHandler(ClientEffects::onEffect);
        ClientNetworking.register();

        KeyMappingHelper.registerKeyMapping(OPEN_GUI_MAPPING, KeyMappingContext.IN_GAME);
        KeyMappingHelper.registerKeyMapping(ADD_HOVERED_MAPPING, KeyMappingContext.IN_SCREEN);
        KeyMappingHelper.registerKeyMapping(MUTE_NOTIFICATION_SOUND_MAPPING, KeyMappingContext.IN_GAME);
        KeyMappingHelper.registerKeyMapping(COPY_RECENT_MAPPING, KeyMappingContext.IN_GAME);

        ClientTickEvents.END_CLIENT_TICK.register(ItemMilestoneLogClient::onClientTick);
        ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
            ScreenKeyboardEvents.afterKeyPress(screen)
                    .register((activeScreen, keyEvent) -> onScreenKeyPressed(activeScreen, keyEvent));
            ScreenMouseEvents.afterMouseClick(screen)
                    .register((activeScreen, mouseEvent, doubled) -> {
                        onScreenMousePressed(activeScreen, mouseEvent);
                        return false;
                    });
        });
        ItemTooltipCallback.EVENT.register(ItemMilestoneLogClient::onItemTooltip);
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> onClientLoggingIn());
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> onClientLoggingOut());
        ClientReceiveMessageEvents.MODIFY_GAME.register(ItemMilestoneLogClient::onClientChat);
        ClientCommandRegistrationCallback.EVENT.register(
                (dispatcher, buildContext) -> ClientPinCommands.register(dispatcher));
        HudElementRegistry.addLast(HUD_ELEMENT_ID,
                (graphics, deltaTracker) -> MilestoneHudOverlay.render(graphics));
    }

    private static void onClientLoggingOut() {
        // PR-5: flush cache, rotate backup, optional export - before snapshots are cleared.
        ClientLocalOutput.onLogout();
        ClientMilestoneHandler.clearExtraData();
        ClientMilestoneHandler.clearTooltipData();
        ClientMilestoneHandler.clearHoverCache();
        MilestoneHudOverlay.onLogout();
        ClientEffects.onLogout();
        ClientSoundGate.resetMuted();
        UNBOUND_HINT.clear();
        lastHealth = Float.NaN;
    }

    /** F-150-74: restyle only this mod's own chat messages; the default mode returns unchanged. */
    private static Component onClientChat(Component message, boolean overlay) {
        if (message == null) {
            return null;
        }
        Component styled = ChatStyler.apply(message);
        return styled != null && styled != message ? styled : message;
    }

    /** F-150-82: report a duplicate key binding once; never change a player's assignment. */
    private static void warnKeyConflicts() {
        Map<String, Integer> bindings = new HashMap<>();
        bindings.put(KEY_OPEN_GUI, KeyMappingHelper.getBoundKeyOf(OPEN_GUI_MAPPING).getValue());
        bindings.put(KEY_ADD_HOVERED, KeyMappingHelper.getBoundKeyOf(ADD_HOVERED_MAPPING).getValue());
        bindings.put(KEY_MUTE_NOTIFICATION_SOUND, KeyMappingHelper.getBoundKeyOf(MUTE_NOTIFICATION_SOUND_MAPPING).getValue());
        bindings.put(KEY_COPY_RECENT, KeyMappingHelper.getBoundKeyOf(COPY_RECENT_MAPPING).getValue());
        List<AccessibilityPolicy.Conflict> conflicts = AccessibilityPolicy.detectConflicts(bindings);
        if (!conflicts.isEmpty()) {
            ClientNotice.overlay(Component.translatable("message.itemmilestonelog.key_conflict",
                    conflicts.get(0).keyCode()));
        }
    }

    /** F-150-77: schedule the once-only hint on login; the tick handler applies the 2 s delay. */
    private static void onClientLoggingIn() {
        try {
            unboundHintStored = ClientPrefsStore.unboundHintShown(Platform.configDir());
        } catch (RuntimeException | LinkageError e) {
            // If local preferences cannot be read, do not show a hint that could repeat.
            unboundHintStored = true;
        }
        UNBOUND_HINT.schedule(System.currentTimeMillis());
        Minecraft mc = Minecraft.getInstance();
        MilestoneHudOverlay.onLogin(mc);
        // Fabric has no client tag-packet event: the play connection is established after the
        // login tag sync, so rebuilding the tooltip index here sees the bound tags.
        ClientMilestoneHandler.onTagsUpdated();
        lastHealth = mc.player != null ? mc.player.getHealth() : Float.NaN;
    }

    private static UnboundKeyHintPolicy.Keys unboundKeys() {
        return new UnboundKeyHintPolicy.Keys(
                KeyMappingHelper.getBoundKeyOf(OPEN_GUI_MAPPING) == InputConstants.UNKNOWN,
                KeyMappingHelper.getBoundKeyOf(ADD_HOVERED_MAPPING) == InputConstants.UNKNOWN,
                KeyMappingHelper.getBoundKeyOf(MUTE_NOTIFICATION_SOUND_MAPPING) == InputConstants.UNKNOWN,
                KeyMappingHelper.getBoundKeyOf(COPY_RECENT_MAPPING) == InputConstants.UNKNOWN);
    }

    /**
     * F42: appends milestone status lines to item tooltips. Registered client-side only, so the
     * callback never runs on a dedicated server.
     */
    private static void onItemTooltip(ItemStack stack, Item.TooltipContext context,
                                      net.minecraft.world.item.TooltipFlag flag,
                                      List<Component> toolTip) {
        if (stack == null || stack.isEmpty()) {
            return;
        }
        if (hoverModsPresent) {
            ClientMilestoneHandler.rememberTooltipStack(stack);
        }
        String itemId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        List<Component> lines = ClientMilestoneHandler.tooltipLines(itemId);
        boolean addedF42 = false;
        if (Config.itemTooltipStatus() && !lines.isEmpty() && !toolTip.contains(lines.get(0))) {
            toolTip.addAll(lines);
            addedF42 = true;
        }
        // F-150-73: at most one line even when all three mods are present; the existing
        // Component and colour are reused, and a duplicate F42 row suppresses it (D-150-208).
        if (ExternalIntegrationGate.addLine(Config.externalTooltipIntegration(),
                externalJade, externalWthit, externalTop, addedF42) && !lines.isEmpty()) {
            toolTip.add(lines.get(0));
        }
    }

    private static void onClientTick(Minecraft mc) {
        if (!keyConflictChecked) {
            keyConflictChecked = true;
            warnKeyConflicts();
        }
        while (MUTE_NOTIFICATION_SOUND_MAPPING.consumeClick()) {
            ClientSoundGate.toggleMuted();
            // sendAction checks connection/channel and does nothing for vanilla-only peers.
            ClientMilestoneHandler.sendAction(
                    MilestoneActionPayload.Action.MUTE_NOTIFICATION_SOUND, "");
        }
        // F-150-86: coalesce HUD row-cache rebuilds only when low-power mode is on.
        MilestoneHudOverlay.onClientTick();
        // F-150-71: copy the newest local record; never sends anything to the server.
        while (COPY_RECENT_MAPPING.consumeClick()) {
            ClientRecentCopy.copyRecent();
        }
        // F-150-80: Fabric has no client living-damage event; a health drop on the local player is
        // the equivalent signal and starts the same three-second HUD retreat.
        if (mc.player != null) {
            float health = mc.player.getHealth();
            if (!Float.isNaN(lastHealth) && health < lastHealth) {
                MilestoneHudOverlay.onDamage();
            }
            lastHealth = health;
            if (ClientCompat.screens().currentScreen(mc) != null) {
                return;
            }
            while (OPEN_GUI_MAPPING.consumeClick()) {
                ClientMilestoneHandler.requestOpenGui();
            }
            if (UNBOUND_HINT.shouldShow(System.currentTimeMillis(), unboundKeys(), unboundHintStored)) {
                mc.player.sendOverlayMessage(Component.translatable("message.itemmilestonelog.unbound_key_hint"));
                UNBOUND_HINT.markShown();
                unboundHintStored = true;
                try {
                    ClientPrefsStore.markUnboundHintShown(Platform.configDir());
                } catch (RuntimeException | LinkageError ignored) {
                    // Local preference write failure must never interrupt the game.
                }
            }
        }
    }

    /**
     * F41: only the after-key-press screen event is used, so a key typed into a search field has
     * already been consumed by the screen and never adds the hovered item.
     */
    private static void onScreenKeyPressed(Screen screen, KeyEvent keyEvent) {
        if (!KeyMappingHelper.isActiveAndMatches(ADD_HOVERED_MAPPING, keyEvent)) {
            return;
        }
        handleHoverShortcut(screen, HoverShortcutPolicy.Modifiers.fromGlfw(keyEvent.modifiers()));
    }

    /** F41: the same hovered-slot action for a mouse button assigned to {@code ADD_HOVERED_MAPPING}. */
    private static void onScreenMousePressed(Screen screen, MouseButtonEvent mouseEvent) {
        if (!KeyMappingHelper.isActiveAndMatches(ADD_HOVERED_MAPPING, mouseEvent)) {
            return;
        }
        handleHoverShortcut(screen, HoverShortcutPolicy.Modifiers.fromGlfw(mouseEvent.modifiers()));
    }

    /**
     * F-150-59/60/61/78: resolves the hover target (slot first, short-lived tooltip cache second)
     * and sends one of the existing ADD_TARGET / REMOVE_TARGET / ADD_HAND actions. No new key,
     * button, screen or Action ordinal is involved (FL-4/FL-7).
     */
    private static void handleHoverShortcut(Screen screen, HoverShortcutPolicy.Modifiers modifiers) {
        HoverShortcutPolicy.Operation operation = HoverShortcutPolicy.choose(modifiers);
        if (operation == HoverShortcutPolicy.Operation.ADD_HAND) {
            Minecraft mc = Minecraft.getInstance();
            ClientMilestoneHandler.addHandTarget(mc.player == null ? null : mc.player.getMainHandItem());
            return;
        }
        HoverItemCache.Entry target = null;
        if (screen instanceof AbstractContainerScreen<?> container) {
            Slot slot = ClientCompat.screens().hoveredSlot(container);
            if (slot != null && slot.hasItem()) {
                target = ClientMilestoneHandler.entryFrom(slot.getItem());
            }
        }
        if (target == null && hoverModsPresent && Config.hoverModIntegration()) {
            target = ClientMilestoneHandler.hoveredStack();
        }
        if (target == null || target.isEmpty()) {
            if (hoverModsPresent && Config.hoverModIntegration()) {
                ClientMilestoneHandler.showHoverUnavailable();
            }
            return;
        }
        switch (operation) {
            case ADD_COUNT_ONE -> ClientMilestoneHandler.addHoveredTarget(target, 1);
            case ADD_STACK_COUNT -> ClientMilestoneHandler.addHoveredTarget(target,
                    HoverCountPolicy.forStack(true, target.count()));
            case REMOVE_TARGET -> ClientMilestoneHandler.removeHoveredTarget(target);
            case ADD_HAND -> { /* handled before resolving the hover target */ }
        }
    }
}
