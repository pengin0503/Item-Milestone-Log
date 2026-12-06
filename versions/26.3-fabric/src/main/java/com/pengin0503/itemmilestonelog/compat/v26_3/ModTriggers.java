package com.pengin0503.itemmilestonelog.compat.v26_3;

import com.pengin0503.itemmilestonelog.ItemMilestoneLog;
import com.pengin0503.itemmilestonelog.api.TargetKey;
import net.fabricmc.fabric.api.entity.FakePlayer;
import net.minecraft.advancements.triggers.CriterionTrigger;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;

import javax.annotation.Nullable;

/**
 * F2: registers the mod's advancement criterion triggers on {@link Registries#TRIGGER_TYPE}.
 * On Fabric the vanilla registry is directly writable during mod initialization, so the
 * NeoForge {@code DeferredRegister} is replaced by a plain {@link Registry#register} call.
 */
public final class ModTriggers {
    public static final String MILESTONE_RECORDED_PATH = "milestone_recorded";

    @Nullable
    private static MilestoneRecordedTrigger milestoneRecorded;

    private ModTriggers() {
    }

    public static void register() {
        if (milestoneRecorded == null) {
            milestoneRecorded = Registry.register(
                    BuiltInRegistries.TRIGGER_TYPES,
                    Identifier.fromNamespaceAndPath(ItemMilestoneLog.MOD_ID, MILESTONE_RECORDED_PATH),
                    new MilestoneRecordedTrigger());
        }
    }

    private static boolean isBound() {
        return milestoneRecorded != null
                && BuiltInRegistries.TRIGGER_TYPES.getKey(milestoneRecorded) != null;
    }

    /**
     * Fires {@code itemmilestonelog:milestone_recorded} for {@code player} if the trigger is bound
     * and {@code player} is a real server player with advancements initialized.
     */
    public static void trigger(
            @Nullable ServerPlayer player,
            @Nullable TargetKey key,
            boolean worldFirst,
            boolean worldFirstEnabled) {
        if (player == null
                || player instanceof FakePlayer
                || key == null
                || player.getAdvancements() == null
                || !isBound()) {
            return;
        }
        milestoneRecorded.trigger(player, key, worldFirst, worldFirstEnabled);
    }
}
