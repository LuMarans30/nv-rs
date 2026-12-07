package org.nvrs.android;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.LongSupplier;

/** Syncs an installation into the layout used by the native Android launcher. */
final class GameImport {
    private static final String DATA = "Data";
    private static final String MASTER = "FalloutNV.esm";
    private static final String EXE = "FalloutNV.exe";
    private static final String DEFAULT_INI = "Fallout_default.ini";
    private static final String GAME_DIR = "game";
    static final String MODS_CACHE = "folder mods";
    static final String MOD_DISABLED = ".nv-rs-disabled";
    static final String MOD_ORDER = ".nv-rs-order";
    static final String MOD_ORDER_BACKUP = PlayerDataPaths.TEMP_PREFIX + "previous-" + MOD_ORDER;
    private static final int MAX_ORDER_BYTES = 2_000_000; // Also enforced by the native reader.
    private static final int MAX_MODS = 10_000;
    private static final int MAX_MOD_ENTRIES = 500_000;
    private static final String SOURCE_FILE = ".game-source";
    private static final String SYNC_INDEX = ".game-sync.properties";
    private static final int BUFFER_SIZE = 128 * 1024;
    // Leave room for filesystem metadata and allocation beyond the files' logical sizes.
    private static final long SPACE_RESERVE = 16_000_000;

    static final class Progress {
        static final long CHECKING = -2;
        static final long UNKNOWN_TOTAL = -1;
        volatile long totalBytes = CHECKING;
        volatile long copiedBytes;
    }

    private static final class CopyItem {
        final Entry entry;
        final Path target;
        final FileTime reusedTime;
        final FileTime pluginTime;

        CopyItem(Entry entry, Path target, FileTime reusedTime, FileTime pluginTime) {
            this.entry = entry;
            this.target = target;
            this.reusedTime = reusedTime;
            this.pluginTime = pluginTime;
        }
    }

    private static final class SyncIndex {
        private final Properties previous = new Properties();
        private final Properties next = new Properties();

        SyncIndex(Path oldGame, String source, String rootId) {
            Path path = oldGame == null ? null : oldGame.resolve(SYNC_INDEX);
            if (path != null && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                try (InputStream in = new BufferedInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS))) {
                    previous.load(in);
                    if (!source.equals(previous.getProperty("source")) || !rootId.equals(previous.getProperty("root"))) {
                        previous.clear();
                    }
                } catch (IOException | IllegalArgumentException ignored) {
                    previous.clear();
                }
            }
            next.setProperty("source", source);
            next.setProperty("root", rootId);
        }

        private static String stamp(Entry entry, FileTime installedTime) {
            return entry.size + " " + entry.modified + " " + installedTime + " " + entry.id;
        }

        boolean matches(Path relative, Entry entry, BasicFileAttributes installed) {
            return entry.hasSyncMetadata() && entry.size == installed.size()
                    && stamp(entry, installed.lastModifiedTime()).equals(previous.getProperty("file:" + relative));
        }

        void record(Path relative, Entry entry, FileTime installedTime) {
            next.setProperty("file:" + relative, stamp(entry, installedTime));
        }

        boolean unchanged() { return previous.equals(next); }

        void write(Path file) throws IOException {
            try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(file, StandardOpenOption.CREATE_NEW))) {
                next.store(out, null);
            }
        }
    }

    private static final class CopyPlan {
        final Source source;
        final Path stage;
        final SyncIndex index;
        final List<CopyItem> items = new ArrayList<>();
        final List<Path> flags = new ArrayList<>();
        final Set<Path> targets = new HashSet<>();
        final byte[] incoming = new byte[BUFFER_SIZE];
        final byte[] installed = new byte[BUFFER_SIZE];
        long knownBytes;
        boolean hasUnknownSize;

        CopyPlan(Source source, Path stage, SyncIndex index) {
            this.source = source;
            this.stage = stage;
            this.index = index;
        }

        void add(Entry entry, Path target, Path oldParent) throws IOException {
            if (!targets.add(target)) throw new IOException("Multiple entries named " + entry.name + ".");
            CopyItem item = planItem(entry, target, oldParent);
            if (item.reusedTime != null && entry.hasSyncMetadata()) {
                index.record(stage.relativize(target), entry, item.reusedTime);
            }
            if (!entry.directory && item.reusedTime == null) {
                if (entry.size < 0) {
                    hasUnknownSize = true;
                } else {
                    if (entry.size > Long.MAX_VALUE - SPACE_RESERVE - knownBytes) {
                        throw new IOException("The selected game files are too large to import.");
                    }
                    knownBytes += entry.size;
                }
            }
            items.add(item);
        }

        private CopyItem planItem(Entry entry, Path target, Path oldParent) throws IOException {
            if (entry.directory) return new CopyItem(entry, target, null, null);

            boolean plugin = entry.isPlugin();
            FileTime time = plugin ? entry.modified : null;
            Path old = oldParent == null ? null : oldParent.resolve(target.getFileName());
            BasicFileAttributes attrs = old == null ? null : regularFileAttributes(old);
            if (attrs == null) return new CopyItem(entry, target, null, time);

            // Plugin mtimes determine load order. Never retime an inode needed for rollback.
            FileTime installedTime = attrs.lastModifiedTime();
            if (plugin && time == null) time = installedTime;
            boolean reuse = (time == null || time.equals(installedTime))
                    && (entry.size < 0 || entry.size == attrs.size())
                    && (index.matches(stage.relativize(target), entry, attrs)
                        || sameContents(source, entry, old, attrs.size(), incoming, installed));
            return new CopyItem(entry, target, reuse ? installedTime : null, time);
        }
    }

    interface Source {
        String identity();
        List<Entry> children(String id) throws IOException;
        InputStream open(String id) throws IOException;
    }

    static final class Entry {
        final String id, name;
        final boolean directory;
        final long size;
        final FileTime modified;

        Entry(String id, String name, boolean directory, long size, FileTime modified) {
            this.id = id;
            this.name = name;
            this.directory = directory;
            this.size = size;
            this.modified = modified;
        }

        boolean hasSyncMetadata() {
            return size >= 0 && modified != null;
        }

        boolean isPlugin() {
            String lower = name.toLowerCase(Locale.ROOT);
            return lower.endsWith(".esm") || lower.endsWith(".esp");
        }
    }

    static boolean isInstalled(File files) {
        File game = new File(files, GAME_DIR);
        return new File(game, EXE).isFile()
                && new File(new File(game, DATA), MASTER).isFile();
    }

    static String currentFolder(File files) {
        if (!isInstalled(files)) return null;
        Path marker = files.toPath().resolve(GAME_DIR).resolve(SOURCE_FILE);
        try {
            if (Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = Files.readAllBytes(marker);
                String text = new String(bytes, StandardCharsets.UTF_8).trim();
                if (!text.isEmpty()) return text;
            }
        } catch (IOException ignored) {
        }
        return "Imported game";
    }

    static String formatMb(long bytes) {
        return String.format(Locale.getDefault(), "%.1f MB", bytes / 1_000_000.0);
    }

    static String syncStatus(long totalBytes) {
        if (totalBytes == Progress.CHECKING) {
            return "Checking game files and free space… You can leave this screen.";
        }
        if (totalBytes == 0) return "Applying game file changes…";
        return "Copying new and changed files… You can leave this screen.";
    }

    /** "42% · 2.1 GB / 5.0 GB" for a known total; copied bytes only while the total is unknown. */
    static String transfer(long total, long copied) {
        if (total < 0)
            return formatMb(copied) + " copied";
        int percent = (int) Math.min(100, copied * 100 / Math.max(1, total));
        return percent + "% · " + size(copied) + " / " + size(total);
    }

    private static String size(long bytes) {
        return bytes >= 1_000_000_000L
                ? String.format(Locale.getDefault(), "%.1f GB", bytes / 1_000_000_000.0)
                : formatMb(bytes);
    }

    private static final class Swap {
        final Path current, stage, backup, journal;

        Swap(Path root, String folder, String stem) {
            current = root.resolve(folder);
            stage = root.resolve(stem + "-import");
            backup = root.resolve(stem + "-old");
            journal = root.resolve(stem + "-import-reuse");
        }

        boolean interrupted() {
            return Files.notExists(current, LinkOption.NOFOLLOW_LINKS)
                    && !Files.notExists(backup, LinkOption.NOFOLLOW_LINKS);
        }

        void clearScratch() throws IOException {
            deleteTree(stage);
            deleteTree(backup);
            Files.deleteIfExists(journal);
        }
    }

    private static Swap gameSwap(File files) { return new Swap(files.toPath(), GAME_DIR, ".game"); }

    static boolean hasInterruptedSwap(File files) { return gameSwap(files).interrupted(); }

    /** Restore without a source. Serialize requests from Home and the import service. */
    static synchronized void recoverInterruptedSwap(File files) throws IOException {
        Swap swap = gameSwap(files);
        if (!swap.interrupted()) return;
        try (ProfileSession ignored = ProfileSession.open(files, false)) {
            restoreLocked(swap);
        }
    }

    static void install(File files, Source source, String rootId, String displayPath, Progress progress)
            throws IOException {
        install(files, source, rootId, displayPath, progress, files::getUsableSpace);
    }

    static void install(File files, Source source, String rootId, String displayPath, Progress progress,
            LongSupplier usableSpace) throws IOException {
        Swap swap = gameSwap(files);
        // Fail fast if the game is running, and recover any interrupted swap before cleanup.
        try (ProfileSession ignored = ProfileSession.open(files, false)) {
            restoreLocked(swap);
        }
        swap.clearScratch();

        List<Entry> top = source.children(rootId);
        Entry data = require(top, DATA, true, DATA + " folder");
        Entry exe = require(top, EXE, false, EXE);
        Entry ini = require(top, DEFAULT_INI, false, DEFAULT_INI);
        Entry high = find(top, "high.ini", false);
        List<Entry> contents = source.children(data.id);
        require(contents, MASTER, false, DATA + "/" + MASTER);

        Path stage = swap.stage;
        Path oldGame = existingDirectory(stage.getParent(), GAME_DIR);
        CopyPlan plan = new CopyPlan(source, stage, new SyncIndex(oldGame, source.identity(), rootId));
        plan.add(exe, stage.resolve(EXE), oldGame);
        plan.add(ini, stage.resolve(DEFAULT_INI), oldGame);
        if (high != null) plan.add(high, stage.resolve("high.ini"), oldGame);
        Path dataTarget = stage.resolve(DATA);
        plan.add(data, dataTarget, oldGame);
        planDirectory(plan, contents, dataTarget, existingDirectory(oldGame, DATA), 0);
        String label = displayPath == null ? "" : displayPath.trim();
        if (gameTreeUnchanged(oldGame, plan, label)) {
            progress.totalBytes = 0;
            return;
        }
        copyAndPublish(swap, plan, label, null, progress, usableSpace, files);
    }

    private static boolean gameTreeUnchanged(Path old, CopyPlan plan, String label) throws IOException {
        if (old == null || plan.hasUnknownSize || plan.knownBytes != 0 || !plan.index.unchanged()) return false;
        for (CopyItem item : plan.items) {
            if (item.entry.directory) {
                Path installed = old.resolve(plan.stage.relativize(item.target));
                if (!Files.isDirectory(installed, LinkOption.NOFOLLOW_LINKS)) return false;
            } else if (item.reusedTime == null) {
                return false; // A new zero-byte file doesn't contribute to knownBytes.
            }
        }
        Path marker = old.resolve(SOURCE_FILE);
        byte[] expected = label.getBytes(StandardCharsets.UTF_8);
        BasicFileAttributes attrs = regularFileAttributes(marker);
        if (attrs == null || attrs.size() != expected.length || !Arrays.equals(Files.readAllBytes(marker), expected)) {
            return false;
        }
        Path index = old.resolve(SYNC_INDEX);
        // Every planned entry exists. Reject extra files and directories, including stale empty ones.
        boolean[] clean = {true};
        Files.walkFileTree(old, new SimpleFileVisitor<Path>() {
            private FileVisitResult check(Path path) {
                if (plan.targets.contains(plan.stage.resolve(old.relativize(path)))) return FileVisitResult.CONTINUE;
                clean[0] = false;
                return FileVisitResult.TERMINATE;
            }

            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                return dir.equals(old) ? FileVisitResult.CONTINUE : check(dir);
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                return file.equals(marker) || file.equals(index) ? FileVisitResult.CONTINUE : check(file);
            }
        });
        if (!clean[0]) return false;
        validateGame(old);
        return true;
    }

    /** Sync an independent mirror. The caller holds ProfileSession throughout. */
    static void syncModsLocked(File files, Source source, String rootId) throws IOException {
        Swap swap = new Swap(files.toPath(), MODS_CACHE, ".folder-mods");
        restoreLocked(swap);
        swap.clearScratch();
        Path old = existingDirectory(swap.current.getParent(), MODS_CACHE);
        CopyPlan plan = new CopyPlan(source, swap.stage, new SyncIndex(old, source.identity(), rootId));
        List<Entry> entries = source.children(rootId);
        List<String> names = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        for (Entry mod : entries) {
            if (!mod.directory || (mod.name != null && mod.name.startsWith("."))) continue;
            String name = checkedModName(mod.name);
            if (!keys.add(modKey(name))) throw new IOException("More than one mod named " + name + ".");
            if (keys.size() > MAX_MODS) throw new IOException("The mods folder has too many mods.");
            names.add(name);
            List<Entry> contents = source.children(mod.id);
            Path target = swap.stage.resolve(name);
            plan.add(mod, target, old);
            if (findModMetadata(contents, MOD_DISABLED) != null) {
                plan.flags.add(target.resolve(MOD_DISABLED));
                continue;
            }
            Entry data = find(contents, DATA, true);
            planModDirectory(plan, data == null ? contents : source.children(data.id), target,
                    existingDirectory(old, name), 0);
        }
        Entry orderFile = findModMetadata(entries, MOD_ORDER);
        if (orderFile == null) orderFile = findModMetadata(entries, MOD_ORDER_BACKUP);
        List<String> saved;
        try (InputStream in = orderFile == null ? null : open(source, orderFile)) {
            saved = in == null ? Collections.emptyList() : readModOrder(in);
        }
        byte[] order = encodeModOrder(orderModNames(names, saved));
        if (plan.items.isEmpty() && Files.notExists(swap.current, LinkOption.NOFOLLOW_LINKS)) return;
        if (!refreshModCacheInPlace(old, swap, plan, order)) {
            copyAndPublish(swap, plan, null, order, new Progress(), files::getUsableSpace, null);
        }
    }

    static String modKey(String name) { return name.toLowerCase(Locale.ROOT); }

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

    private static Entry findModMetadata(List<Entry> entries, String name) throws IOException {
        Entry match = null;
        for (Entry entry : entries) {
            if (entry.name == null || !name.equals(modKey(entry.name))) continue;
            if (match != null) throw new IOException("Multiple entries named " + name + ".");
            if (entry.directory) throw new IOException(name + " is not a file.");
            match = entry;
        }
        return match;
    }

    private static boolean refreshModCacheInPlace(Path old, Swap swap, CopyPlan plan, byte[] modOrder)
            throws IOException {
        if (old == null || !Files.isRegularFile(old.resolve(SYNC_INDEX), LinkOption.NOFOLLOW_LINKS)) return false;
        for (CopyItem item : plan.items) {
            if (item.entry.directory) {
                if (existingDirectory(old, plan.stage.relativize(item.target).toString()) == null) return false;
            } else if (item.reusedTime == null) {
                return false; // Includes newly added empty files and files of unknown size.
            }
        }
        Set<Path> missingFlags = new HashSet<>();
        for (Path flag : plan.flags) missingFlags.add(old.resolve(plan.stage.relativize(flag)));
        List<Path> staleFlags = new ArrayList<>();
        // Track top-level flags separately so toggling an empty mod needs no swap.
        int[] count = {0};
        boolean[] clean = {true};
        Path index = old.resolve(SYNC_INDEX), order = old.resolve(MOD_ORDER);
        Files.walkFileTree(old, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(old)) count[0]++;
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (!attrs.isRegularFile()) {
                    clean[0] = false;
                    return FileVisitResult.TERMINATE;
                }
                if (file.equals(index) || file.equals(order)) return FileVisitResult.CONTINUE;
                if (MOD_DISABLED.equals(file.getFileName().toString()) && old.equals(file.getParent().getParent())) {
                    if (!missingFlags.remove(file)) staleFlags.add(file);
                } else {
                    count[0]++;
                }
                return FileVisitResult.CONTINUE;
            }
        });
        if (!clean[0] || count[0] != plan.items.size()) return false;
        // Everything matches except metadata. The caller holds ProfileSession; if
        // interrupted, the next sync reconciles any remaining marker changes.
        for (Path flag : missingFlags) Files.createFile(flag);
        for (Path flag : staleFlags) Files.delete(flag);
        if (!plan.index.unchanged()) replaceCacheMetadata(swap, SYNC_INDEX, plan.index::write);
        updateCachedOrder(swap, modOrder);
        return true;
    }

    private static void updateCachedOrder(Swap swap, byte[] order) throws IOException {
        Path target = swap.current.resolve(MOD_ORDER);
        BasicFileAttributes attrs = regularFileAttributes(target);
        if (attrs != null && attrs.size() == order.length && Arrays.equals(Files.readAllBytes(target), order)) return;
        replaceCacheMetadata(swap, MOD_ORDER, stage -> Files.write(stage, order, StandardOpenOption.CREATE_NEW));
    }

    private interface MetadataWriter { void write(Path path) throws IOException; }

    private static void replaceCacheMetadata(Swap swap, String name, MetadataWriter writer) throws IOException {
        try {
            writer.write(swap.stage);
            Files.move(swap.stage, swap.current.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(swap.stage);
        }
    }

    private static void planModDirectory(CopyPlan plan, List<Entry> entries, Path target, Path old, int depth)
            throws IOException {
        if (depth > 64) throw new IOException("A mod folder is nested too deeply.");
        Set<String> names = new HashSet<>();
        for (Entry entry : entries) {
            String name = checkedModName(entry.name);
            if (name.startsWith(".") || (depth == 0 && !entry.directory && name.equalsIgnoreCase("plugins.txt"))) continue;
            if (!names.add(modKey(name))) {
                throw new IOException("Conflicting names in mod folder: " + plan.stage.relativize(target.resolve(name)) + ".");
            }
            if (plan.items.size() >= MAX_MOD_ENTRIES) throw new IOException("The mods folder has too many files.");
            Path child = target.resolve(name);
            plan.add(entry, child, old);
            if (entry.directory) planModDirectory(plan, plan.source.children(entry.id), child, existingDirectory(old, name), depth + 1);
        }
    }

    static String checkedModName(String name) throws IOException {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0
                || name.chars().anyMatch(Character::isISOControl)) {
            throw new IOException("The mods folder contains an invalid file or folder name.");
        }
        return name;
    }

    private static void copyAndPublish(Swap swap, CopyPlan plan, String gameLabel, byte[] modOrder, Progress progress,
            LongSupplier usableSpace, File sessionFiles) throws IOException {
        Path stage = swap.stage;
        long available = usableSpace.getAsLong();
        long required = plan.knownBytes == 0 && !plan.hasUnknownSize ? 0 : plan.knownBytes + SPACE_RESERVE;
        if (available < required) {
            throw new IOException("Not enough free space. The import needs "
                    + (plan.hasUnknownSize ? "at least " : "") + formatMb(required)
                    + " free, but only " + formatMb(available) + " is available. Free up space and try again.");
        }
        progress.totalBytes = plan.hasUnknownSize ? Progress.UNKNOWN_TOTAL : plan.knownBytes;

        Files.createDirectory(stage);
        try (Closeable cleanup = () -> {
            // If rollback failed, some of the old files may still be in the staging tree.
            if (!swap.interrupted()) {
                deleteTree(stage);
                Files.deleteIfExists(swap.journal);
            }
        }) {
            List<Path> reuse = new ArrayList<>();
            try {
                for (CopyItem item : plan.items) {
                    if (item.entry.directory) {
                        Files.createDirectory(item.target);
                        continue;
                    }
                    Path relative = stage.relativize(item.target);
                    if (item.reusedTime != null) {
                        reuse.add(relative);
                    } else {
                        copyFile(plan.source, item.entry, item.target, plan.incoming, progress);
                        if (item.pluginTime != null) Files.setLastModifiedTime(item.target, item.pluginTime);
                    }
                    if (item.reusedTime == null && item.entry.hasSyncMetadata()) {
                        plan.index.record(relative, item.entry, Files.getLastModifiedTime(item.target, LinkOption.NOFOLLOW_LINKS));
                    }
                }
                // Publish the index with the staged files so a failed sync leaves the old index intact.
                for (Path flag : plan.flags) Files.createFile(flag);
                plan.index.write(stage.resolve(SYNC_INDEX));
                if (gameLabel != null) Files.write(stage.resolve(SOURCE_FILE), gameLabel.getBytes(StandardCharsets.UTF_8));
                if (modOrder != null) Files.write(stage.resolve(MOD_ORDER), modOrder);
                if (!reuse.isEmpty()) writeReuseJournal(swap.journal, reuse);
            } catch (IOException e) {
                // Provider sizes can be unavailable, and other apps may use space after the check.
                if (usableSpace.getAsLong() < SPACE_RESERVE) {
                    throw new IOException("Not enough free space to finish importing. Free up space and try again.", e);
                }
                throw e;
            }

            if (sessionFiles == null) commitLocked(swap, reuse, false);
            else try (ProfileSession ignored = ProfileSession.open(sessionFiles, false)) {
                commitLocked(swap, reuse, true);
            }
            deleteTree(swap.backup);
        }
    }

    private static void commitLocked(Swap swap, List<Path> reuse, boolean game) throws IOException {
        if (Files.exists(swap.current, LinkOption.NOFOLLOW_LINKS)) {
            Files.move(swap.current, swap.backup, StandardCopyOption.ATOMIC_MOVE);
        }
        try {
            // Android may forbid hard links; journaled renames let rollback reclaim reused files.
            for (Path path : reuse) {
                Files.move(swap.backup.resolve(path), swap.stage.resolve(path), StandardCopyOption.ATOMIC_MOVE);
            }
            if (game) validateGame(swap.stage);
            Files.move(swap.stage, swap.current, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            try {
                restoreLocked(swap);
            } catch (IOException restoreError) {
                e.addSuppressed(restoreError);
            }
            throw e;
        }
    }

    private static void writeReuseJournal(Path journal, List<Path> reuse) throws IOException {
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(
                Files.newOutputStream(journal, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)))) {
            out.writeInt(reuse.size());
            for (Path path : reuse) out.writeUTF(path.toString());
        }
    }

    private static void restoreLocked(Swap swap) throws IOException {
        if (!swap.interrupted()) return;
        Path backup = swap.backup;
        Path stage = swap.stage;
        Path journal = swap.journal;
        if (!Files.notExists(journal, LinkOption.NOFOLLOW_LINKS)) {
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(journal)))) {
                int count = in.readInt();
                if (count < 0) throw new IOException("Invalid game sync journal.");
                for (int i = 0; i < count; i++) {
                    String name = in.readUTF();
                    Path relative = backup.getFileSystem().getPath(name);
                    if (name.isEmpty() || relative.isAbsolute() || relative.startsWith("..")
                            || !relative.normalize().equals(relative)) {
                        throw new IOException("Invalid path in the game sync journal.");
                    }
                    Path old = backup.resolve(relative);
                    if (Files.notExists(old, LinkOption.NOFOLLOW_LINKS)) {
                        Files.move(stage.resolve(relative), old, StandardCopyOption.ATOMIC_MOVE);
                    }
                }
            }
        }
        Files.move(backup, swap.current, StandardCopyOption.ATOMIC_MOVE);
        deleteTree(stage);
        Files.deleteIfExists(journal);
    }

    private static Entry find(List<Entry> entries, String name, boolean directory) throws IOException {
        Entry match = null;
        for (Entry entry : entries) {
            if (!name.equalsIgnoreCase(entry.name)) continue;
            if (match != null) throw new IOException("Multiple entries named " + name + ".");
            match = entry;
        }
        return match != null && match.directory == directory ? match : null;
    }

    private static Entry require(List<Entry> entries, String name, boolean directory, String display)
            throws IOException {
        Entry entry = find(entries, name, directory);
        if (entry == null || (!directory && entry.size == 0)) {
            throw new IOException("Missing or empty " + display + ". Select the Fallout: New Vegas installation folder.");
        }
        return entry;
    }

    private static void validateGame(Path game) throws IOException {
        // Providers may omit the size of required files.
        requireNonempty(game.resolve(EXE));
        requireNonempty(game.resolve(DEFAULT_INI));
        requireNonempty(game.resolve(DATA).resolve(MASTER));
    }

    private static void requireNonempty(Path file) throws IOException {
        BasicFileAttributes attrs = regularFileAttributes(file);
        if (attrs == null || attrs.size() == 0) throw new IOException("The selected " + file.getFileName() + " is empty or not a regular file.");
    }

    private static BasicFileAttributes regularFileAttributes(Path path) throws IOException {
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attrs.isRegularFile() ? attrs : null;
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    private static Path existingDirectory(Path parent, String name) {
        if (parent == null) return null;
        Path path = parent.resolve(name);
        return Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) ? path : null;
    }

    private static void planDirectory(CopyPlan plan, List<Entry> entries, Path target, Path oldDir, int depth)
            throws IOException {
        if (depth > 64) throw new IOException("The Data folder is nested too deeply.");
        for (Entry entry : entries) {
            String name = checkedName(entry.name);
            // Android's native entry checks this filename with exact casing.
            if (depth == 0 && MASTER.equalsIgnoreCase(name)) name = MASTER;
            Path child = target.resolve(name);
            plan.add(entry, child, oldDir);
            if (entry.directory) {
                planDirectory(plan, plan.source.children(entry.id), child, existingDirectory(oldDir, name), depth + 1);
            }
        }
    }

    private static String checkedName(String name) throws IOException {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
            throw new IOException("The Data folder contains an invalid file or folder name.");
        }
        return name;
    }

    private static boolean sameContents(Source source, Entry entry, Path old, long size, byte[] incoming, byte[] installed)
            throws IOException {
        try (DataInputStream next = new DataInputStream(open(source, entry));
                DataInputStream previous = new DataInputStream(Files.newInputStream(old, LinkOption.NOFOLLOW_LINKS))) {
            for (long left = size; left > 0; ) {
                int count = (int) Math.min(left, incoming.length);
                next.readFully(incoming, 0, count);
                previous.readFully(installed, 0, count);
                for (int i = 0; i < count; i++) {
                    if (incoming[i] != installed[i]) return false;
                }
                left -= count;
            }
            return next.read() == -1 && previous.read() == -1;
        } catch (EOFException e) {
            return false;
        }
    }

    private static InputStream open(Source source, Entry entry) throws IOException {
        InputStream input = source.open(entry.id);
        if (input == null) throw new IOException("Could not open " + entry.name + ".");
        return input;
    }

    private static void copyFile(Source source, Entry entry, Path target, byte[] buffer, Progress progress)
            throws IOException {
        long copied = 0;
        try (InputStream input = open(source, entry)) {
            try (OutputStream output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (entry.size >= 0 && count > entry.size - copied) break;
                    output.write(buffer, 0, count);
                    copied += count;
                    progress.copiedBytes += count;
                }
                if (count == -1 && (entry.size < 0 || copied == entry.size)) return;
            }
        }
        throw new IOException(entry.name + " changed or was not fully readable. Try selecting the folder again.");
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
