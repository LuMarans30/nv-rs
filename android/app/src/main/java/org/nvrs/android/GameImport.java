package org.nvrs.android;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.LongSupplier;

/** Copies an installation into the layout used by the native Android launcher. */
final class GameImport {
    private static final String DATA = "Data";
    private static final String MASTER = "FalloutNV.esm";
    private static final String EXE = "FalloutNV.exe";
    private static final String DEFAULT_INI = "Fallout_default.ini";
    private static final String SOURCE_FILE = ".game-source";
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

        CopyItem(Entry entry, Path target) {
            this.entry = entry;
            this.target = target;
        }
    }

    private static final class CopyPlan {
        final List<CopyItem> items = new ArrayList<>();
        long knownBytes;
        boolean hasUnknownSize;

        void add(Entry entry, Path target) throws IOException {
            if (!entry.directory) {
                if (entry.size < 0) {
                    hasUnknownSize = true;
                } else {
                    if (entry.size > Long.MAX_VALUE - SPACE_RESERVE - knownBytes) {
                        throw new IOException("The selected game files are too large to import.");
                    }
                    knownBytes += entry.size;
                }
            }
            items.add(new CopyItem(entry, target));
        }
    }

    interface Source {
        List<Entry> children(String id) throws IOException;
        InputStream open(String id) throws IOException;
    }

    static final class Entry {
        final String id, name;
        final boolean directory;
        final long size;

        Entry(String id, String name, boolean directory, long size) {
            this.id = id;
            this.name = name;
            this.directory = directory;
            this.size = size;
        }
    }

    static boolean isInstalled(File files) {
        File game = new File(files, "game");
        return new File(game, EXE).isFile()
                && new File(new File(game, DATA), MASTER).isFile();
    }

    static String currentFolder(File files) {
        if (!isInstalled(files)) return null;
        Path marker = files.toPath().resolve(SOURCE_FILE);
        try {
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

    /** "42% · 2.1 GB / 5.0 GB" for a known total; copied bytes only while the total is unknown. */
    static String transfer(long total, long copied) {
        if (total < 0)
            return formatMb(copied) + " copied";
        int percent = (int) Math.min(100, copied * 100 / Math.max(1, total));
        return percent + "% · " + size(copied) + " / " + size(total);
    }

    /** Gigabytes once the numbers are large enough that MB would just add digits. */
    private static String size(long bytes) {
        return bytes >= 1_000_000_000L
                ? String.format(Locale.getDefault(), "%.1f GB", bytes / 1_000_000_000.0)
                : formatMb(bytes);
    }

    static void install(File files, Source source, String rootId, String displayPath, Progress progress)
            throws IOException {
        install(files, source, rootId, displayPath, progress, files::getUsableSpace);
    }

    static void install(File files, Source source, String rootId, String displayPath, Progress progress,
            LongSupplier usableSpace) throws IOException {
        // Fail fast if the game is currently running, without blocking settings/INI edits during the copy.
        try (ProfileSession ignored = ProfileSession.open(files, false)) {
        }

        Path root = files.toPath();
        Path stage = root.resolve(".game-import");
        Path backup = root.resolve(".game-old");
        Path game = root.resolve("game");
        Path markerTemp = root.resolve(".game-source.tmp");
        deleteTree(stage); // Discard an unfinished copy if Android killed the previous import.
        deleteTree(backup);
        Files.deleteIfExists(markerTemp);

        List<Entry> top = source.children(rootId);
        Entry data = require(top, DATA, true, DATA + " folder");
        Entry exe = require(top, EXE, false, EXE);
        Entry ini = require(top, DEFAULT_INI, false, DEFAULT_INI);
        Entry high = find(top, "high.ini", false);
        List<Entry> contents = source.children(data.id);
        require(contents, MASTER, false, DATA + "/" + MASTER);

        CopyPlan plan = new CopyPlan();
        plan.add(exe, stage.resolve(EXE));
        plan.add(ini, stage.resolve(DEFAULT_INI));
        if (high != null) plan.add(high, stage.resolve("high.ini"));
        Path dataTarget = stage.resolve(DATA);
        plan.add(data, dataTarget);
        planDirectory(plan, source, contents, dataTarget, 0);

        long available = usableSpace.getAsLong();
        long required = plan.knownBytes + SPACE_RESERVE;
        if (available < required) {
            throw new IOException("Not enough free space. The import needs "
                    + (plan.hasUnknownSize ? "at least " : "") + formatMb(required)
                    + " free, but only " + formatMb(available) + " is available. Free up space and try again.");
        }
        progress.totalBytes = plan.hasUnknownSize ? Progress.UNKNOWN_TOTAL : plan.knownBytes;

        Files.createDirectory(stage);
        try (Closeable cleanup = () -> {
            deleteTree(stage);
            Files.deleteIfExists(markerTemp);
        }) {
            try {
                byte[] buffer = new byte[128 * 1024];
                for (CopyItem item : plan.items) {
                    if (item.entry.directory) Files.createDirectory(item.target);
                    else copyFile(source, item.entry, item.target, buffer, progress);
                }
                if (displayPath != null && !displayPath.trim().isEmpty()) {
                    Files.write(markerTemp, displayPath.trim().getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                // Provider sizes can be unavailable, and other apps may use space after the check.
                if (usableSpace.getAsLong() < SPACE_RESERVE) {
                    throw new IOException("Not enough free space to finish importing. Free up space and try again.", e);
                }
                throw e;
            }

            try (ProfileSession ignored = ProfileSession.open(files, false)) {
                boolean hadGame = Files.exists(game, LinkOption.NOFOLLOW_LINKS);
                if (hadGame) {
                    if (Files.isDirectory(game, LinkOption.NOFOLLOW_LINKS)) {
                        Files.move(game, backup, StandardCopyOption.ATOMIC_MOVE);
                    } else {
                        Files.delete(game);
                        hadGame = false;
                    }
                }
                try {
                    Files.move(stage, game, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException e) {
                    if (hadGame && Files.exists(backup, LinkOption.NOFOLLOW_LINKS)
                            && Files.notExists(game, LinkOption.NOFOLLOW_LINKS)) {
                        Files.move(backup, game, StandardCopyOption.ATOMIC_MOVE);
                    }
                    throw e;
                }
                Path marker = root.resolve(SOURCE_FILE);
                if (Files.exists(markerTemp)) {
                    Files.move(markerTemp, marker,
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Files.deleteIfExists(marker);
                }
            }
        } finally {
            deleteTree(backup);
        }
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

    private static void planDirectory(CopyPlan plan, Source source, List<Entry> entries, Path target, int depth)
            throws IOException {
        if (depth > 64) throw new IOException("The Data folder is nested too deeply.");
        for (Entry entry : entries) {
            String name = checkedName(entry.name);
            // Android's native entry checks this filename with exact casing.
            if (depth == 0 && MASTER.equalsIgnoreCase(name)) name = MASTER;
            Path child = target.resolve(name);
            plan.add(entry, child);
            if (entry.directory) planDirectory(plan, source, source.children(entry.id), child, depth + 1);
        }
    }

    private static String checkedName(String name) throws IOException {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
            throw new IOException("The Data folder contains an invalid file or folder name.");
        }
        return name;
    }

    private static void copyFile(Source source, Entry entry, Path target, byte[] buffer, Progress progress)
            throws IOException {
        long copied = 0;
        try (InputStream input = source.open(entry.id)) {
            if (input == null) throw new IOException("Could not open " + entry.name + ".");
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
