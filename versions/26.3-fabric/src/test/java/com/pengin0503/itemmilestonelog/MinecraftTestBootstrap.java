package com.pengin0503.itemmilestonelog;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Bootstraps Minecraft once for the unit tests, the Fabric equivalent of ModDevGradle's
 * {@code neoForge.unitTest { enable() }} harness.
 *
 * <p>Most common tests are pure Java, but the tests that touch item ids, tags or
 * {@link SharedConstants} need the vanilla registries bound. Loom runs the tests on a plain JVM
 * with no game launcher, so this extension does the two calls the vanilla main class would:
 * detect the version and bootstrap the built-in registries.
 *
 * <p>It is auto-registered through {@code META-INF/services} and JUnit's extension autodetection
 * (enabled by the {@code test} task); a failure to bootstrap is reported as a test error rather
 * than silently skipped, because a missing data pack means the suite is not trustworthy.
 */
public final class MinecraftTestBootstrap implements BeforeAllCallback {
    private static volatile boolean bootstrapped;

    @Override
    public void beforeAll(ExtensionContext context) {
        ensureBootstrapped();
    }

    /** Runs the one-time bootstrap; safe to call from several test classes. */
    public static void ensureBootstrapped() {
        if (bootstrapped) {
            return;
        }
        synchronized (MinecraftTestBootstrap.class) {
            if (bootstrapped) {
                return;
            }
            try {
                SharedConstants.tryDetectVersion();
            } catch (RuntimeException | LinkageError e) {
                // Version detection is best effort; the registries below are what the tests need.
                ItemMilestoneLog.LOGGER.debug("[ItemMilestoneLog] test version detection skipped: {}",
                        e.getMessage());
            }
            Bootstrap.bootStrap();
            bootstrapped = true;
        }
    }
}
