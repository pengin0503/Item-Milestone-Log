package com.pengin0503.itemmilestonelog.api;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Fabric-exposed API events of Item Milestone Log.
 *
 * <p>These replace the NeoForge bus events of the same names: the event objects
 * ({@link MilestoneRecordedEvent}, {@link PresetCompletedEvent}) keep their shape, and listeners
 * register through the standard Fabric {@link Event} callback interfaces:
 *
 * <pre>{@code
 * ItemMilestoneLogEvents.MILESTONE_RECORDED.register(event -> {
 *     if (event.isWorldFirst()) {
 *         event.getPlayer().giveItem(...);
 *     }
 * });
 * }</pre>
 *
 * <p>Both events are server-side, not cancellable, and fire on the server thread.
 */
public final class ItemMilestoneLogEvents {
    /** Fired whenever a player's milestone record is confirmed (gameplay, API or admin grant). */
    public static final Event<MilestoneRecorded> MILESTONE_RECORDED =
            EventFactory.createArrayBacked(MilestoneRecorded.class, listeners -> event -> {
                for (MilestoneRecorded listener : listeners) {
                    listener.onMilestoneRecorded(event);
                }
            });

    /** Fired when a player completes all resolvable targets of a preset for the first time. */
    public static final Event<PresetCompleted> PRESET_COMPLETED =
            EventFactory.createArrayBacked(PresetCompleted.class, listeners -> event -> {
                for (PresetCompleted listener : listeners) {
                    listener.onPresetCompleted(event);
                }
            });

    private ItemMilestoneLogEvents() {
    }

    /** Dispatches one of the mod's own event objects to the matching Fabric event. */
    public static void post(Object event) {
        if (event instanceof MilestoneRecordedEvent recorded) {
            MILESTONE_RECORDED.invoker().onMilestoneRecorded(recorded);
        } else if (event instanceof PresetCompletedEvent completed) {
            PRESET_COMPLETED.invoker().onPresetCompleted(completed);
        }
    }

    /** Listener for {@link MilestoneRecordedEvent}. */
    @FunctionalInterface
    public interface MilestoneRecorded {
        void onMilestoneRecorded(MilestoneRecordedEvent event);
    }

    /** Listener for {@link PresetCompletedEvent}. */
    @FunctionalInterface
    public interface PresetCompleted {
        void onPresetCompleted(PresetCompletedEvent event);
    }
}
