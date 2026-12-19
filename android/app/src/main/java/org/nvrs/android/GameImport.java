package org.nvrs.android;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Shared SAF naming, mod order, and legacy copy cleanup helpers.
 *
 * <p>The launcher no longer copies the game or its mods into app storage: the native game reads
 * both selected folders in place through the snapshot bridge. What remains here is the naming and
 * ordering metadata the launcher and the Player data mods folder share, and the cleanup that
 * reclaims the copies older releases made.
 */
final class GameImport {
    static final String DATA = "Data";
    static final String MASTER = "FalloutNV.esm";
    static final String EXE = "FalloutNV.exe";
    static final String DEFAULT_INI = "Fallout_default.ini";
    static final String MODS_CACHE = "folder mods";
    static final String MOD_DISABLED = ".nv-rs-disabled";
    static final String MOD_ORDER = ".nv-rs-order";
    static final String MOD_ORDER_BACKUP = PlayerDataPaths.TEMP_PREFIX + "previous-" + MOD_ORDER;
    private static final int MAX_ORDER_BYTES = 2_000_000; // Also enforced by the native reader.
    static final int MAX_MODS = 10_000;
    static final int MAX_MOD_ENTRIES = 500_000;

    /** Everything older releases copied into internal storage, with its staging names. */
    private static final List<String> LEGACY_PATHS = Arrays.asList(
            "game",
            ".game-import",
            ".game-old",
            ".game-import-reuse",
            MODS_CACHE,
            ".folder-mods-import",
            ".folder-mods-old",
            ".folder-mods-import-reuse",
            "modgame",
            "modgame.nv-rs-state",
            "modgame.nv-rs-state.part"
    );

    private static final Set<String> LEFT_OUT_ARCHIVES = new HashSet<>(Arrays.asList(
            ".7z", ".zip", ".rar", ".fomod"
    ));

    private GameImport() {
    }

    /**
     * The official masters the Ultimate Edition ships, lower case: a plugin list names the ones
     * the installation's `Data` has, and a mod's own copies of them count as present too.
     */
    static final Set<String> OFFICIAL_MASTERS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "deadmoney.esm",
            "honesthearts.esm",
            "oldworldblues.esm",
            "lonesomeroad.esm",
            "gunrunnersarsenal.esm",
            "classicpack.esm",
            "mercenarypack.esm",
            "tribalpack.esm",
            "caravanpack.esm"
    )));

    /** Whether any copy an older release made is still there (checked before taking the lock). */
    static boolean hasLegacyStorage(File files) {
        Path root = files.toPath();
        for (String name : LEGACY_PATHS) {
            if (!Files.notExists(root.resolve(name), LinkOption.NOFOLLOW_LINKS)) return true;
        }
        return false;
    }

    /** Reclaim the internal storage older releases used for their copies. Caller holds nothing. */
    static synchronized void cleanupLegacyStorage(File files) throws IOException {
        if (!hasLegacyStorage(files)) return;
        try (ProfileSession ignored = ProfileSession.open(files, false)) {
            cleanupLegacyStorageLocked(files);
        }
    }

    /**
     * The same clean-up for a caller that already holds {@link ProfileSession}: a launcher
     * operation cannot open a second session (the lock is not reentrant), and taking it again
     * would fail the whole operation with "The profile is busy".
     */
    static synchronized void cleanupLegacyStorageLocked(File files) throws IOException {
        Path root = files.toPath();
        for (String name : LEGACY_PATHS) {
            deleteTree(root.resolve(name));
        }
    }

    static String modKey(String name) { return name.toLowerCase(Locale.ROOT); }

    /** Native safe_name also permits leading dots; those hide a folder from mod sync. */
    static String installFolder(String name) throws IOException {
        String visible = name.replaceFirst("^[. ]+", "").trim();
        return visible.isEmpty() ? "Mod" : checkedModName(visible);
    }

    // Reconcile edits in Files: ignore stale and duplicate entries and append new folders
    // alphabetically. Publish the exact spelling from SAF for the native reader.
    static List<String> orderModNames(List<String> names, List<String> saved) {
        Map<String, String> remaining = new TreeMap<>();
        for (String name : names) remaining.put(modKey(name), name);
        List<String> order = new ArrayList<>(names.size());
        for (String name : saved) {
            String actual = remaining.remove(modKey(name));
            if (actual != null) order.add(actual);
        }
        order.addAll(remaining.values());
        return order;
    }

    static List<String> orderAfterInstall(List<String> existing, List<String> saved, String added) {
        List<String> order = orderModNames(existing, saved);
        if (order.stream().noneMatch(name -> modKey(name).equals(modKey(added)))) order.add(added);
        return order;
    }

    static List<String> readModOrder(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = in.read(buffer)) != -1;) {
            if (out.size() + n > MAX_ORDER_BYTES) throw new IOException("Mod order file is too large.");
            out.write(buffer, 0, n);
        }
        List<String> order = new ArrayList<>();
        for (String line : new String(out.toByteArray(), StandardCharsets.UTF_8).split("\n")) {
            String name = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
            if (!name.isEmpty()) order.add(name);
        }
        return order;
    }

    static byte[] encodeModOrder(List<String> order) throws IOException {
        byte[] bytes = String.join("\n", order).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_ORDER_BYTES) throw new IOException("Mod order file is too large.");
        return bytes;
    }

    /**
     * Files a mod folder never contributes to the overlay: the plugin list it may carry, the
     * installer's own notes and archives. Matches {@code mod-install::overlay::left_out}.
     */
    static boolean isLeftOut(String name, boolean isDir) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (isDir) return "installed archives".equals(lower);
        if ("plugins.txt".equals(lower) || lower.startsWith("read me")
                || "nv-rs install.txt".equals(lower)) {
            return true;
        }
        for (String ext : LEFT_OUT_ARCHIVES) {
            if (lower.endsWith(ext)) return true;
        }
        return false;
    }

    /** A Data file or folder name, checked before it is packed for the native VFS. */
    static String checkedName(String name) throws IOException {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
            throw new IOException("The Data folder contains an invalid file or folder name.");
        }
        return name;
    }

    static String checkedModName(String name) throws IOException {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0
                || name.chars().anyMatch(Character::isISOControl)) {
            throw new IOException("The mods folder contains an invalid file or folder name.");
        }
        return name;
    }

    static void deleteTree(Path root) throws IOException {
        if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
