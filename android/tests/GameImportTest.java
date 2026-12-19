package org.nvrs.android;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Host-only tests for the helpers the launcher kept once the game and mods stopped being copied:
 * mod ordering, the overlay's left-out names, and the cleanup that reclaims the old copies.
 */
public final class GameImportTest {
    public static void main(String[] args) throws IOException {
        orderModNamesKeepsOrderAndSpelling();
        installAppendsAfterUnlistedFolders();
        modOrderRoundTrips();
        leftOutMatchesTheOverlay();
        namesAreCheckedBeforePacking();
        cleanupReclaimsLegacyCopies();
        cleanupDoesNothingWithoutLegacyCopies();
        System.out.println("Game import checks passed");
    }

    private static void orderModNamesKeepsOrderAndSpelling() {
        List<String> names = Arrays.asList("First", "later", "Zulu");
        check(GameImport.orderModNames(names, Collections.emptyList())
                        .equals(Arrays.asList("First", "later", "Zulu")),
                "Folders not yet in the order come after listed ones, alphabetically");
        check(GameImport.orderModNames(names, Arrays.asList("later", "First"))
                        .equals(Arrays.asList("later", "First", "Zulu")),
                "Saved order wins, actual spelling kept");
        check(GameImport.orderModNames(names, Arrays.asList("../game", "later", "later", "Gone"))
                        .equals(Arrays.asList("later", "First", "Zulu")),
                "Stale and duplicate order lines are ignored");
        check(GameImport.orderModNames(names, Arrays.asList("LATER"))
                        .equals(Arrays.asList("later", "First", "Zulu")),
                "Order lines match without case");
    }

    private static void installAppendsAfterUnlistedFolders() throws IOException {
        List<String> existing = Arrays.asList("Zulu", "Beta", "Delta");
        List<String> saved = Arrays.asList("Zulu", "alpha", "Missing");
        check(GameImport.installFolder(". .").equals("Mod"), "An invisible name uses the fallback folder");
        check(GameImport.orderAfterInstall(existing, saved, GameImport.installFolder(".. zULU"))
                        .equals(Arrays.asList("Zulu", "Beta", "Delta")),
                "A matching destination never gets a second entry or a new priority");
        List<String> order = GameImport.orderAfterInstall(existing, saved, "Alpha");
        check(order.equals(Arrays.asList("Zulu", "Beta", "Delta", "Alpha")),
                "A new mod goes last even with a stale entry and unlisted folders");
        check(GameImport.orderModNames(existing, order).equals(GameImport.orderModNames(existing, saved)),
                "An interrupted publish does not change the visible order");
        check(GameImport.orderAfterInstall(existing, Collections.emptyList(), "123")
                        .equals(Arrays.asList("Beta", "Delta", "Zulu", "123")),
                "A numeric name goes last even without a saved order");
    }

    private static void modOrderRoundTrips() throws IOException {
        List<String> order = Arrays.asList("First", "Second mod");
        byte[] encoded = GameImport.encodeModOrder(order);
        check(Arrays.equals(encoded, "First\nSecond mod".getBytes(StandardCharsets.UTF_8)),
                "Mod order is one name per line");
        check(GameImport.readModOrder(new ByteArrayInputStream(encoded)).equals(order),
                "Mod order reads back");
        check(GameImport.readModOrder(new ByteArrayInputStream(
                        "First\r\n\r\nSecond\r\n".getBytes(StandardCharsets.UTF_8)))
                        .equals(Arrays.asList("First", "Second")),
                "CRLF and empty lines are handled");
    }

    private static void leftOutMatchesTheOverlay() {
        check(GameImport.isLeftOut("plugins.txt", false), "plugins.txt is never overlaid");
        check(GameImport.isLeftOut("READ ME.txt", false), "readme files are never overlaid");
        check(GameImport.isLeftOut("nv-rs install.txt", false), "the installer record is left out");
        check(GameImport.isLeftOut("Installed Archives", true), "installed archives folder is left out");
        check(GameImport.isLeftOut("Pack.7z", false), "archives are left out");
        check(GameImport.isLeftOut("Pack.ZIP", false), "archive extensions match without case");
        check(!GameImport.isLeftOut("Textures", true), "Data folders are kept");
        check(!GameImport.isLeftOut("One.esp", false), "plugins are kept");
    }

    private static void namesAreCheckedBeforePacking() throws IOException {
        for (String good : new String[] {"FalloutNV.esm", "One.esp", "a b.bsa"}) {
            check(GameImport.checkedName(good).equals(good), "Valid Data name: " + good);
            check(GameImport.checkedModName(good).equals(good), "Valid mod name: " + good);
        }
        for (String bad : new String[] {"", ".", "..", "a/b", "a\\b", "a\0b"}) {
            checkRejected(bad, false);
        }
        checkRejected("a:b", true);
        checkRejected("a\tb", true);
    }

    private static void checkRejected(String name, boolean mod) {
        try {
            if (mod) GameImport.checkedModName(name);
            else GameImport.checkedName(name);
            throw new AssertionError("Accepted invalid name: " + name);
        } catch (IOException expected) {
        }
    }

    private static void cleanupReclaimsLegacyCopies() throws IOException {
        Path dir = Files.createTempDirectory("nvrs-legacy-");
        try {
            // The copies older releases made, with enough of their contents to be real trees.
            for (String tree : new String[] {"game", "folder mods", "modgame"}) {
                Path data = dir.resolve(tree).resolve("Data");
                Files.createDirectories(data);
                Files.write(data.resolve("FalloutNV.esm"), new byte[] {1, 2, 3});
            }
            Files.write(dir.resolve("game/FalloutNV.exe"), new byte[] {4});
            Files.createDirectories(dir.resolve("folder mods/Mod/sub"));
            Files.write(dir.resolve("folder mods/Mod/One.esp"), new byte[] {5});
            Files.write(dir.resolve("folder mods/Mod/sub/t.dds"), new byte[] {6});
            Files.write(dir.resolve("modgame.nv-rs-state"), new byte[] {7});
            Files.write(dir.resolve("modgame.nv-rs-state.part"), new byte[] {8});
            Files.write(dir.resolve("game-old-file"), new byte[] {9});
            Files.write(dir.resolve("keep.txt"), new byte[] {10});

            check(GameImport.hasLegacyStorage(dir.toFile()), "Legacy copies detected");
            GameImport.cleanupLegacyStorage(dir.toFile());
            check(!GameImport.hasLegacyStorage(dir.toFile()), "Legacy copies removed");
            for (String tree : new String[] {"game", "folder mods", "modgame"}) {
                check(Files.notExists(dir.resolve(tree)), "Removed " + tree);
            }
            check(Files.notExists(dir.resolve("modgame.nv-rs-state")), "Removed the overlay state");
            check(Files.notExists(dir.resolve("modgame.nv-rs-state.part")), "Removed the partial state");
            check(Files.exists(dir.resolve("game-old-file")), "An unrelated file is kept");
            check(Files.exists(dir.resolve("keep.txt")), "A user file is kept");
        } finally {
            GameImport.deleteTree(dir);
        }
    }

    private static void cleanupDoesNothingWithoutLegacyCopies() throws IOException {
        Path dir = Files.createTempDirectory("nvrs-clean-");
        try {
            Files.write(dir.resolve("keep.txt"), new byte[] {1});
            check(!GameImport.hasLegacyStorage(dir.toFile()), "Nothing to clean");
            GameImport.cleanupLegacyStorage(dir.toFile());
            check(Files.exists(dir.resolve("keep.txt")), "Cleanup leaves user files alone");
        } finally {
            GameImport.deleteTree(dir);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
