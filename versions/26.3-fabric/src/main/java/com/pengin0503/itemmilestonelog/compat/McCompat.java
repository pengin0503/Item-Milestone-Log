package com.pengin0503.itemmilestonelog.compat;

/**
 * N251: single access point for the version-specific compat implementations.
 * All implementations live in {@code compat.v26_*} packages and are loaded
 * reflectively by name, so a class compiled against another version's API is
 * only ever loaded on that version (docs/DESIGN_1.3.0.md). The Fabric port only
 * needs the advancement-trigger seam; config and tag-event differences are gone
 * because the loader-neutral config and the server reload events replace them.
 */
public final class McCompat {
    private static final TriggerCompat TRIGGERS = load(TriggerCompat.class, "TriggerCompatImpl");

    private McCompat() {
    }

    public static TriggerCompat triggers() {
        return TRIGGERS;
    }

    private static <T> T load(Class<T> iface, String simpleName) {
        String className = "com.pengin0503.itemmilestonelog.compat."
                + McVersion.current().packageSuffix() + "." + simpleName;
        try {
            return iface.cast(Class.forName(className).getDeclaredConstructor().newInstance());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to load compat implementation " + className, e);
        }
    }
}
