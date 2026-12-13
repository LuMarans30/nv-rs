package org.nvrs.android;

import java.util.Locale;

/** Files the game may access in the selected Player data tree. */
final class PlayerDataPaths {
    static final String SAVES = "Saves";
    static final String MOD_FILES = "nv-rs mod files";
    static final String INI = "Fallout.ini";
    static final String PREFS = "FalloutPrefs.ini";
    // Launcher-only: recover interrupted replacements without granting game access.
    static final String TOUCH = "nv-rs-touch-layout.ini";
    static final String TEMP_PREFIX = ".nvrs-sync-";
    private static final int MAX_DEPTH = 32;

    static String key(String name) { return name.toLowerCase(Locale.ROOT); }

    static boolean safeName(String name) {
        return name != null && !name.isEmpty() && !name.equals(".") && !name.equals("..")
                && name.indexOf('/') < 0 && name.indexOf('\\') < 0 && name.indexOf('\0') < 0;
    }

    static boolean recoverable(String path) {
        return TOUCH.equalsIgnoreCase(path) || managed(path);
    }

    static boolean managed(String path) {
        String[] parts = path.split("/", -1);
        if (parts.length > MAX_DEPTH + 1) return false;
        for (String part : parts) {
            String lower = key(part);
            if (!safeName(part) || lower.startsWith(TEMP_PREFIX) || lower.endsWith(".part")) return false;
        }
        if (parts.length == 1) return INI.equalsIgnoreCase(path) || PREFS.equalsIgnoreCase(path);
        if (MOD_FILES.equalsIgnoreCase(parts[0])) return true;
        String file = key(parts[parts.length - 1]);
        return parts.length == 2 && SAVES.equalsIgnoreCase(parts[0])
                && (file.endsWith(".fos") || file.endsWith(".nvse"));
    }
}
