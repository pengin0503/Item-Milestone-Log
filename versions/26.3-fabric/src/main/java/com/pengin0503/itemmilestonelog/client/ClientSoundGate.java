package com.pengin0503.itemmilestonelog.client;

/**
 * F-150-81 (N194): client-side sound on/off gate.
 *
 * <p>On Fabric there is no {@code PlaySoundEvent} to cancel a single notification sound before it
 * reaches the sound engine, so the client-side sound filter is a documented degradation (see
 * SUMMARY.md): the local mute mirror below is still maintained, and the server-side
 * {@code MUTE_NOTIFICATION_SOUND} action still stops the server from sending the notification.
 * A future mixin into the sound manager could restore exact filtering without changing this API.
 */
public final class ClientSoundGate {
    private static volatile boolean mutedLocally;

    private ClientSoundGate() {
    }

    /** The local mirror of the F-150-50 mute key; the server action is unchanged. */
    public static void toggleMuted() {
        mutedLocally = !mutedLocally;
    }

    public static boolean isMuted() {
        return mutedLocally;
    }

    /** Resets the local-only mirror on logout; never persisted and never sent to the server. */
    public static void resetMuted() {
        mutedLocally = false;
    }
}
