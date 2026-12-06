package com.pengin0503.itemmilestonelog;

import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Path;

/**
 * Loader-neutral access to the paths this mod used to read through NeoForge's
 * {@code FMLPaths}. On Fabric the config and game directories come from
 * {@link FabricLoader}.
 */
public final class Platform {
    private Platform() {
    }

    /** The loader's config directory ({@code <game>/config}). */
    public static Path configDir() {
        return FabricLoader.getInstance().getConfigDir();
    }

    /** The loader's game directory. */
    public static Path gameDir() {
        return FabricLoader.getInstance().getGameDir();
    }

    /** Whether another mod is loaded, replacing NeoForge's {@code ModList#isLoaded}. */
    public static boolean isModLoaded(String modId) {
        return FabricLoader.getInstance().isModLoaded(modId);
    }
}
