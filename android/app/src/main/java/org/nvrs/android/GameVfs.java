package org.nvrs.android;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * The indexed game and mod trees, handed from the launcher to the game process.
 *
 * <p>Building the snapshot means one SAF query per folder, which is too slow to happen before the
 * game's activity can draw (Android then calls the game unresponsive). The launcher walks both
 * trees in {@link PlayOperation}, writes the packed rows here, and `engine_platform::game_io`
 * loads them instead of walking SAF again. The files are small (one row per file and folder).
 *
 * <p>Each payload has a fingerprint beside it: the listing of the few roots whose change can add,
 * remove or alter a game file (the installation's top level and its `Data`, the mods folder and
 * each enabled mod's content root). A repeated Play whose fingerprint is unchanged reuses the
 * payload and skips the walk; anything the launcher changes itself removes the cache too.
 *
 * <p>The fingerprints start with `nv-rs vfs 1`: bump that number in `GameDocumentTree.fingerprint`
 * and `PlayerDataTree.modsFingerprint` whenever a payload's encoding changes, or an unchanged
 * fingerprint would keep feeding the new decoder a payload the previous version wrote.
 */
final class GameVfs {
    private static final String DIR = ".game-vfs";
    private static final String BASE = "base.snapshot";
    private static final String BASE_FINGERPRINT = "base.fingerprint";
    private static final String MODS = "mods.snapshot";
    private static final String MODS_FINGERPRINT = "mods.fingerprint";
    private static final String PLUGINS_KEY = "plugins.key";
    private static final String PLUGINS_RESULT = "plugins.result";

    private GameVfs() {
    }

    static File directory(File files) {
        return new File(files, DIR);
    }

    /**
     * Whether the snapshot on disk is the one this fingerprint describes: a Play can publish
     * nothing at all and the game loads the payload already there. Cheaper than reading it, and
     * a large modpack's rows are megabytes.
     */
    static boolean current(File files, boolean mods, String fingerprint) throws IOException {
        Path dir = directory(files).toPath();
        String saved = readText(dir.resolve(mods ? MODS_FINGERPRINT : BASE_FINGERPRINT));
        if (saved == null || fingerprint == null || !saved.equals(fingerprint)) return false;
        return Files.exists(dir.resolve(mods ? MODS : BASE));
    }

    /** What `plugins.txt` generation answered last time, and that file's content then. */
    static final class Plugins {
        final String profile;
        final String digest;

        Plugins(String profile, String digest) {
            this.profile = profile;
            this.digest = digest;
        }
    }

    /** The cached answer for `key`, or null when anything it depends on changed. */
    static Plugins readPlugins(File files, String key) throws IOException {
        Path dir = directory(files).toPath();
        String saved = readText(dir.resolve(PLUGINS_KEY));
        if (saved == null || !saved.equals(key)) return null;
        String result = readText(dir.resolve(PLUGINS_RESULT));
        if (result == null) return null;
        String[] fields = result.split("\n", -1);
        // An asset-only modpack generates an empty `plugins.txt`, whose digest is the empty string:
        // still an answer, and pluginsStillMatch compares it against the file's own digest.
        if (fields.length != 2) return null;
        return new Plugins(fields[0], fields[1]);
    }

    /**
     * @param digest the generated `plugins.txt`'s content, as {@code ModStore} writes it: its size
     *               alone would not notice a same-size rewrite by anything but the launcher.
     */
    static void writePlugins(File files, String key, String profile, String digest)
            throws IOException {
        Path dir = directory(files).toPath();
        Files.createDirectories(dir);
        writeAtomically(dir.resolve(PLUGINS_KEY), key.getBytes(StandardCharsets.UTF_8));
        writeAtomically(dir.resolve(PLUGINS_RESULT),
                (profile + "\n" + digest).getBytes(StandardCharsets.UTF_8));
    }

    /** The payload the launcher last published, for the game process that loads it. */
    static byte[] readPacked(File files, boolean mods) throws IOException {
        return readBytes(directory(files).toPath().resolve(mods ? MODS : BASE));
    }

    /**
     * Publishes the installation's rows, or nothing when the payload on disk is already those
     * rows (a null `payload` means the launcher reused what it found). Each file is written
     * atomically, so a game started after a killed Play reads a complete payload, never a
     * half-written one.
     */
    static void writeBase(File files, String fingerprint, byte[] payload) throws IOException {
        if (payload == null) return;
        Path dir = directory(files).toPath();
        Files.createDirectories(dir);
        writeAtomically(dir.resolve(BASE), payload);
        writeAtomically(dir.resolve(BASE_FINGERPRINT), fingerprint.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Publishes the enabled mods' rows, or nothing when they are already there (a null `payload`
     * means the launcher reused what it found). The rows go first and the fingerprint after, so a
     * Play that dies between the two rebuilds rather than trusting a half-published pair.
     */
    static void writeMods(File files, String fingerprint, byte[] payload) throws IOException {
        if (payload == null) return;
        Path dir = directory(files).toPath();
        Files.createDirectories(dir);
        writeAtomically(dir.resolve(MODS), payload);
        writeAtomically(dir.resolve(MODS_FINGERPRINT),
                fingerprint.getBytes(StandardCharsets.UTF_8));
    }

    /** The last mod was disabled or removed: its packed rows must not stay behind. */
    static void removeMods(File files) {
        Path dir = directory(files).toPath();
        for (String name : new String[] { MODS, MODS_FINGERPRINT }) {
            try {
                Files.deleteIfExists(dir.resolve(name));
            } catch (IOException | RuntimeException e) {
                android.util.Log.w("nv-rs", "Could not remove the game index " + name, e);
            }
        }
    }

    /**
     * Settings' Re-scan: the next Play walks the installation again.
     *
     * <p>For a change a fingerprint cannot see, such as a file replaced deeper inside `Data/`:
     * Play would otherwise reuse the rows it already has. The mods' rows stay, and so does the
     * walk of their own folder.
     */
    static void invalidateGame(File files) {
        Path dir = directory(files).toPath();
        for (String name : new String[] {
                BASE, BASE_FINGERPRINT, PLUGINS_KEY, PLUGINS_RESULT
        }) {
            try {
                Files.deleteIfExists(dir.resolve(name));
            } catch (IOException | RuntimeException e) {
                android.util.Log.w("nv-rs", "Could not remove the game index " + name, e);
            }
        }
    }

    /**
     * The launcher changed the mods folder itself: the next Play walks it again.
     *
     * <p>The installation's payload stays: no mod action touches the game folder, and walking
     * its `Data` tree again is the seconds-long start this cache exists to avoid.
     */
    static void invalidateMods(File files) {
        Path dir = directory(files).toPath();
        for (String name : new String[] { MODS, MODS_FINGERPRINT, PLUGINS_KEY, PLUGINS_RESULT }) {
            try {
                Files.deleteIfExists(dir.resolve(name));
            } catch (IOException | RuntimeException e) {
                android.util.Log.w("nv-rs", "Could not remove the game index " + name, e);
            }
        }
    }

    private static byte[] readBytes(Path path) throws IOException {
        try {
            return Files.readAllBytes(path);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    private static String readText(Path path) throws IOException {
        byte[] bytes = readBytes(path);
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    private static void writeAtomically(Path target, byte[] bytes) throws IOException {
        Path temporary = target.resolveSibling(target.getFileName() + ".part");
        Files.write(temporary, bytes);
        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
    }
}
