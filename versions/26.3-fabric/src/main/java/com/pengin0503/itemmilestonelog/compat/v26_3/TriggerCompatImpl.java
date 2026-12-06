package com.pengin0503.itemmilestonelog.compat.v26_3;

import com.pengin0503.itemmilestonelog.api.TargetKey;
import com.pengin0503.itemmilestonelog.compat.TriggerCompat;
import net.minecraft.server.level.ServerPlayer;

import javax.annotation.Nullable;

/**
 * Per-version {@link TriggerCompat}: delegates to this version's {@link ModTriggers},
 * whose registered trigger classes differ per 26.x version. Loaded reflectively by
 * {@code McCompat}; only the running version's variant is ever loaded.
 */
public final class TriggerCompatImpl implements TriggerCompat {
    @Override
    public void register() {
        ModTriggers.register();
    }

    @Override
    public void trigger(@Nullable ServerPlayer player, @Nullable TargetKey key,
                        boolean worldFirst, boolean worldFirstEnabled) {
        ModTriggers.trigger(player, key, worldFirst, worldFirstEnabled);
    }
}
