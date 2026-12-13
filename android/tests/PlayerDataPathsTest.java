package org.nvrs.android;

/** Host checks for the Player data tree's game-facing path allowlist. */
public final class PlayerDataPathsTest {
    public static void main(String[] args) {
        expect(true, "Fallout.ini", "FALLOUTPREFS.INI", "saves/Slot.FOS", "Saves/Slot.nvse",
                "nv-rs mod files/Mod/config.ini");
        expect(false, "mods/Example/Example.esp", "Saves/README.txt", "Saves/subfolder/Slot.fos",
                "FalloutNV.exe", "Data/FalloutNV.esm", "../Fallout.ini", "Saves/../Slot.fos",
                "nv-rs mod files/../Fallout.ini", "nv-rs mod files/a\\b", "nv-rs mod files/a\0b",
                "nv-rs mod files/.nvrs-sync-new-config.ini", "nv-rs mod files/config.ini.part",
                "nv-rs mod files/", "nv-rs mod files//config.ini");
        expect(false, "nv-rs-touch-layout.ini", "NV-RS-TOUCH-LAYOUT.INI");
        if (!PlayerDataPaths.recoverable("NV-RS-TOUCH-LAYOUT.INI")
                || PlayerDataPaths.recoverable("Saves/nv-rs-touch-layout.ini")
                || PlayerDataPaths.recoverable("../nv-rs-touch-layout.ini"))
            throw new AssertionError("Only the root touch layout is recoverable");
        System.out.println("Player data path checks passed");
    }

    private static void expect(boolean allowed, String... paths) {
        for (String path : paths) {
            if (PlayerDataPaths.managed(path) != allowed) throw new AssertionError("Unexpected access: " + path);
        }
    }
}
