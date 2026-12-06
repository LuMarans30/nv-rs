package org.nvrs.android;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.function.LongSupplier;

/** Syncs an installation into the layout used by the native Android launcher. */
final class GameImport {
    private static final String DATA = "Data";
    private static final String MASTER = "FalloutNV.esm";
    private static final String EXE = "FalloutNV.exe";
    private static final String DEFAULT_INI = "Fallout_default.ini";
    private static final String GAME_DIR = "game";
    private static final String STAGE_DIR = ".game-import";
    private static final String BACKUP_DIR = ".game-old";
    private static final String REUSE_JOURNAL = ".game-import-reuse";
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
            if (oldGame != null) {
                try (InputStream in = new BufferedInputStream(Files.newInputStream(oldGame.resolve(SYNC_INDEX)))) {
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

        void writeTo(Path stage) throws IOException {
            try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(stage.resolve(SYNC_INDEX)))) {
                next.store(out, null);
            }
        }
    }

    private static final class CopyPlan {
        final Source source;
        final Path stage;
        final SyncIndex index;
        final List<CopyItem> items = new ArrayList<>();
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
            if (Files.notExists(marker)) marker = files.toPath().resolve(SOURCE_FILE); // Legacy import.
            if (Files.isRegularFile(marker)) {
                byte[] bytes = Files.readAllBytes(marker);
                String text = new String(bytes, StandardCharsets.UTF_8).trim();
                if (!text.isEmpty()) return text;
            }
        } catch (IOException ignored) {
        }
        return "Previously imported";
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

    static boolean hasInterruptedSwap(File files) {
        return hasInterruptedSwap(files.toPath());
    }

    private static boolean hasInterruptedSwap(Path root) {
        return Files.notExists(root.resolve(GAME_DIR), LinkOption.NOFOLLOW_LINKS)
                && !Files.notExists(root.resolve(BACKUP_DIR), LinkOption.NOFOLLOW_LINKS);
    }

    /** Restore without a source. Serialize requests from Home and the import service. */
    static synchronized void recoverInterruptedSwap(File files) throws IOException {
        Path root = files.toPath();
        if (!hasInterruptedSwap(root)) return;
        try (ProfileSession ignored = ProfileSession.open(files, false)) {
            restoreGameLocked(root);
        }
    }

    static void install(File files, Source source, String rootId, String displayPath, Progress progress)
            throws IOException {
        install(files, source, rootId, displayPath, progress, files::getUsableSpace);
    }

    static void install(File files, Source source, String rootId, String displayPath, Progress progress,
            LongSupplier usableSpace) throws IOException {
        Path root = files.toPath();
        Path stage = root.resolve(STAGE_DIR);
        Path backup = root.resolve(BACKUP_DIR);
        Path journal = root.resolve(REUSE_JOURNAL);
        Path game = root.resolve(GAME_DIR);
        // Fail fast if the game is running, and recover any interrupted swap before cleanup.
        try (ProfileSession ignored = ProfileSession.open(files, false)) {
            restoreGameLocked(root);
        }
        deleteTree(stage);
        deleteTree(backup);
        Files.deleteIfExists(journal);
        Files.deleteIfExists(root.resolve(".game-source.tmp")); // Legacy staging marker.

        List<Entry> top = source.children(rootId);
        Entry data = require(top, DATA, true, DATA + " folder");
        Entry exe = require(top, EXE, false, EXE);
        Entry ini = require(top, DEFAULT_INI, false, DEFAULT_INI);
        Entry high = find(top, "high.ini", false);
        List<Entry> contents = source.children(data.id);
        require(contents, MASTER, false, DATA + "/" + MASTER);

        Path oldGame = existingDirectory(root, GAME_DIR);
        SyncIndex index = new SyncIndex(oldGame, source.identity(), rootId);
        CopyPlan plan = new CopyPlan(source, stage, index);
        plan.add(exe, stage.resolve(EXE), oldGame);
        plan.add(ini, stage.resolve(DEFAULT_INI), oldGame);
        if (high != null) plan.add(high, stage.resolve("high.ini"), oldGame);
        Path dataTarget = stage.resolve(DATA);
        plan.add(data, dataTarget, oldGame);
        planDirectory(plan, contents, dataTarget, existingDirectory(oldGame, DATA), 0);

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
            // If rollback failed, some of the old game may still be in the staging tree.
            if (Files.exists(game, LinkOption.NOFOLLOW_LINKS) || Files.notExists(backup, LinkOption.NOFOLLOW_LINKS)) {
                deleteTree(stage);
                Files.deleteIfExists(journal);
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
                        copyFile(source, item.entry, item.target, plan.incoming, progress);
                        if (item.pluginTime != null) Files.setLastModifiedTime(item.target, item.pluginTime);
                    }
                    if (item.entry.hasSyncMetadata()) {
                        FileTime time = item.reusedTime != null ? item.reusedTime : Files.getLastModifiedTime(item.target);
                        index.record(relative, item.entry, time);
                    }
                }
                // Publish the index with the staged files so a failed sync leaves the old index intact.
                index.writeTo(stage);
                String label = displayPath == null ? "" : displayPath.trim();
                Files.write(stage.resolve(SOURCE_FILE), label.getBytes(StandardCharsets.UTF_8));
                if (!reuse.isEmpty()) writeReuseJournal(journal, reuse);
            } catch (IOException e) {
                // Provider sizes can be unavailable, and other apps may use space after the check.
                if (usableSpace.getAsLong() < SPACE_RESERVE) {
                    throw new IOException("Not enough free space to finish importing. Free up space and try again.", e);
                }
                throw e;
            }

            try (ProfileSession ignored = ProfileSession.open(files, false)) {
                if (Files.exists(game, LinkOption.NOFOLLOW_LINKS)) {
                    Files.move(game, backup, StandardCopyOption.ATOMIC_MOVE);
                }
                try {
                    // Android may forbid hard links; journaled renames let rollback reclaim reused files.
                    for (Path path : reuse) {
                        Files.move(backup.resolve(path), stage.resolve(path), StandardCopyOption.ATOMIC_MOVE);
                    }
                    // Providers may omit the size of required files.
                    requireNonempty(stage.resolve(EXE));
                    requireNonempty(stage.resolve(DEFAULT_INI));
                    requireNonempty(dataTarget.resolve(MASTER));
                    Files.move(stage, game, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException e) {
                    try {
                        restoreGameLocked(root);
                    } catch (IOException restoreError) {
                        e.addSuppressed(restoreError);
                    }
                    throw e;
                }
            }
            deleteTree(backup);
        }
    }

    private static void writeReuseJournal(Path journal, List<Path> reuse) throws IOException {
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(
                Files.newOutputStream(journal, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)))) {
            out.writeInt(reuse.size());
            for (Path path : reuse) out.writeUTF(path.toString());
        }
    }

    private static void restoreGameLocked(Path root) throws IOException {
        if (!hasInterruptedSwap(root)) return;
        Path backup = root.resolve(BACKUP_DIR);
        Path stage = root.resolve(STAGE_DIR);
        Path journal = root.resolve(REUSE_JOURNAL);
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
        Files.move(backup, root.resolve(GAME_DIR), StandardCopyOption.ATOMIC_MOVE);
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

    private static void requireNonempty(Path file) throws IOException {
        if (Files.size(file) == 0) throw new IOException("The selected " + file.getFileName() + " is empty.");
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

    private static void deleteTree(Path root) throws IOException {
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
