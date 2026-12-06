package com.pengin0503.itemmilestonelog.client;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PR-3 lesson 1 / PR-6, Fabric build.
 *
 * <p>The NeoForge original pinned that the two listeners were registered on concrete loader event
 * classes ({@code ClientChatReceivedEvent}, {@code PlaySoundEvent}). On Fabric the chat listener is
 * a concrete callback interface, and the sound filter has no event at all (documented degradation,
 * see SUMMARY.md). This test therefore pins the Fabric-equivalent invariants: the sound gate is a
 * loader-independent mute mirror with no reflective/event dependency, and the chat listener entry
 * point is a concrete (non-abstract) method on the client initializer.
 */
class ClientEventConcretenessTest {
    @Test
    void soundGateAndChatListenerAreLoaderIndependentAndConcrete() throws ReflectiveOperationException {
        // The sound gate must not depend on any loader event class.
        for (Method method : ClientSoundGate.class.getDeclaredMethods()) {
            for (Class<?> parameter : method.getParameterTypes()) {
                assertFalse(parameter.getName().startsWith("net.neoforged"),
                        method.getName() + " must not take a NeoForge event");
            }
        }
        assertFalse(Modifier.isAbstract(ClientSoundGate.class.getModifiers()));

        // The mute mirror itself still behaves as before.
        ClientSoundGate.resetMuted();
        assertFalse(ClientSoundGate.isMuted());
        ClientSoundGate.toggleMuted();
        assertTrue(ClientSoundGate.isMuted());
        ClientSoundGate.resetMuted();
        assertFalse(ClientSoundGate.isMuted());

        // The chat restyle entry point is a concrete static method on the client initializer.
        Method chat = ItemMilestoneLogClient.class.getDeclaredMethod("onClientChat",
                net.minecraft.network.chat.Component.class, boolean.class);
        assertTrue(Modifier.isStatic(chat.getModifiers()));
        assertEquals(2, chat.getParameterCount());
    }
}
