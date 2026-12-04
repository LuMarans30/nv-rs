package org.nvrs.android;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;

/** Host-only tests for import progress, space checks, and all-or-nothing copy. */
public final class GameImportTest {
    private static final class Tree implements GameImport.Source {
        final Map<String, List<GameImport.Entry>> tree = new HashMap<>();
        final Map<String, byte[]> files = new HashMap<>();
        int opened;
        Runnable beforeRead = () -> {};

        Tree() {
            add("root", "data-id", "data", null);
            add("root", "exe-id", "falloutnv.exe", new byte[] {1});
            add("root", "ini-id", "fallout_default.ini", new byte[] {2});
            add("data-id", "master-id", "falloutnv.esm", new byte[] {3});
        }

        Tree(byte marker) {
            this();
            files.put("exe-id", new byte[] {marker});
        }

        void add(String parent, String id, String name, byte[] bytes) {
            tree.computeIfAbsent(parent, key -> new ArrayList<>())
                    .add(new GameImport.Entry(id, name, bytes == null, bytes == null ? -1 : bytes.length));
            if (bytes != null) files.put(id, bytes);
        }

        void setSize(String parent, String id, long size) {
            List<GameImport.Entry> entries = tree.get(parent);
            for (int i = 0; i < entries.size(); i++) {
                GameImport.Entry entry = entries.get(i);
                if (entry.id.equals(id)) {
                    entries.set(i, new GameImport.Entry(id, entry.name, entry.directory, size));
                    return;
                }
            }
            throw new AssertionError("Missing test entry " + id);
        }

        @Override public List<GameImport.Entry> children(String id) {
            return tree.getOrDefault(id, Collections.emptyList());
        }

        @Override public InputStream open(String id) throws IOException {
            opened++;
            byte[] bytes = files.get(id);
            if (bytes == null) throw new IOException("Unreadable " + id);
            return new ByteArrayInputStream(bytes) {
                @Override public synchronized int read(byte[] buffer, int offset, int length) {
                    beforeRead.run();
                    return super.read(buffer, offset, length);
                }
            };
        }
    }

    public static void main(String[] args) throws IOException {
        Path temp = Files.createTempDirectory("nvrs-game-test-");
        try {
            copiesInstallation(Files.createDirectory(temp.resolve("success")));
            replacesInstallation(Files.createDirectory(temp.resolve("replace")));
            keepsInstallationOnFailure(Files.createDirectory(temp.resolve("keep")));
            rejectsIncompleteCopy(Files.createDirectory(temp.resolve("failure")));
            rejectsUnsafeNames(Files.createDirectory(temp.resolve("unsafe")));
            rejectsLowSpace(Files.createDirectory(temp.resolve("low-space")));
            copiesWithUnknownSize(Files.createDirectory(temp.resolve("unknown-size")));
            reportsSpaceLostDuringCopy(Files.createDirectory(temp.resolve("space-lost")));
            System.out.println("Game import checks passed");
        } finally {
            try (Stream<Path> paths = Files.walk(temp)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
                    Files.delete(path);
                }
            }
        }
    }

    private static void copiesInstallation(Path files) throws IOException {
        Path game = Files.createDirectory(files.resolve("game"));
        Files.write(game.resolve("stale"), new byte[] {5});
        Path oldStage = Files.createDirectory(files.resolve(".game-import"));
        Files.write(oldStage.resolve("old"), new byte[] {9});
        Files.write(files.resolve("profile"), new byte[] {8});
        byte[] archive = new byte[300_000];
        new Random(12).nextBytes(archive);
        Tree source = new Tree();
        source.add("root", "readme-id", "README.txt", new byte[] {7});
        source.add("root", "high-id", "High.ini", new byte[] {6});
        source.add("data-id", "sounds-id", "Sound", null);
        source.add("sounds-id", "empty-id", "Empty", null);
        source.add("data-id", "archive-id", "Fallout - Voices.bsa", archive);

        check(!GameImport.isInstalled(files.toFile()), "Empty destination should not be installed");
        check(GameImport.currentFolder(files.toFile()) == null, "No folder should be reported before import");
        GameImport.Progress progress = new GameImport.Progress();
        List<Long> observed = new ArrayList<>();
        source.beforeRead = () -> {
            check(progress.totalBytes == archive.length + 4, "Copy total should include only imported files");
            observed.add(progress.copiedBytes);
        };
        GameImport.install(files.toFile(), source, "root", "Internal storage/Games/FNV", progress);
        check(observed.stream().anyMatch(bytes -> bytes > 4 && bytes < archive.length),
                "Progress didn't update within a large file");
        check(progress.copiedBytes == progress.totalBytes, "Progress did not reach the full size");
        check(GameImport.isInstalled(files.toFile()), "Imported game should be detected");
        check(Arrays.equals(Files.readAllBytes(game.resolve("FalloutNV.exe")), new byte[] {1}), "Executable not copied");
        check(Files.isRegularFile(game.resolve("Fallout_default.ini")), "Default INI not copied");
        check(Files.isRegularFile(game.resolve("high.ini")), "Optional INI not copied");
        check(Files.isRegularFile(game.resolve("Data/FalloutNV.esm")), "Master not copied with canonical name");
        check(Files.isDirectory(game.resolve("Data/Sound/Empty")), "Empty nested directory not copied");
        check(Arrays.equals(Files.readAllBytes(game.resolve("Data/Fallout - Voices.bsa")), archive), "Archive damaged");
        check(!Files.exists(game.resolve("README.txt")), "Unexpected root file copied");
        check(!Files.exists(game.resolve("stale")), "Previous game content not replaced");
        check(!Files.exists(oldStage), "Staging directory remains after import");
        check(!Files.exists(files.resolve(".game-old")), "Backup directory remains after import");
        check(!Files.exists(files.resolve(".game-source.tmp")), "Marker temp file remains after import");
        check(Arrays.equals(Files.readAllBytes(files.resolve("profile")), new byte[] {8}), "Profile changed");
        check("Internal storage/Games/FNV".equals(GameImport.currentFolder(files.toFile())),
                "Source folder marker not stored");
        Files.delete(files.resolve(".game-source"));
        check("Previously imported".equals(GameImport.currentFolder(files.toFile())),
                "Missing marker should report a previous import");
    }

    private static void replacesInstallation(Path files) throws IOException {
        install(files, new Tree(), "root", "Old folder");
        Path game = files.resolve("game");
        check(Arrays.equals(Files.readAllBytes(game.resolve("FalloutNV.exe")), new byte[] {1}), "First install damaged");
        install(files, new Tree((byte) 4), "root", "New folder");
        check(Arrays.equals(Files.readAllBytes(game.resolve("FalloutNV.exe")), new byte[] {4}),
                "Existing game folder was not replaced");
        check("New folder".equals(GameImport.currentFolder(files.toFile())), "Source marker not replaced");
        check(!Files.exists(files.resolve(".game-old")), "Backup directory remains after replace");
    }

    private static void keepsInstallationOnFailure(Path files) throws IOException {
        install(files, new Tree(), "root", "Good folder");
        Path game = files.resolve("game");
        Tree broken = new Tree((byte) 4);
        broken.add("data-id", "archive-id", "Fallout - Voices.bsa", new byte[] {1, 2, 3});
        broken.files.put("archive-id", new byte[] {1});
        rejects(files, broken, "root", "not fully readable");
        check(Arrays.equals(Files.readAllBytes(game.resolve("FalloutNV.exe")), new byte[] {1}),
                "Failed import damaged the existing game");
        check("Good folder".equals(GameImport.currentFolder(files.toFile())), "Failed import changed the source marker");
        check(!Files.exists(files.resolve(".game-import")), "Failed copy was not cleaned up");
        check(!Files.exists(files.resolve(".game-old")), "Backup remains after failed replace");
    }

    private static void rejectsIncompleteCopy(Path files) throws IOException {
        Tree source = new Tree();
        rejects(files, source, "data-id", "Data folder");
        source.children("data-id").clear();
        rejects(files, source, "root", "Data/FalloutNV.esm");
        source = new Tree();
        source.add("data-id", "archive-id", "Fallout - Voices.bsa", new byte[] {1, 2, 3});
        source.files.put("archive-id", new byte[] {1});
        rejects(files, source, "root", "not fully readable");
        check(Files.notExists(files.resolve("game")), "Partial game was published");
        check(Files.notExists(files.resolve(".game-import")), "Failed copy was not cleaned up");
        check(Files.notExists(files.resolve(".game-source")), "Failed import stored a source folder");
        install(files, new Tree(), "root", null); // A retry can succeed.
        check(GameImport.isInstalled(files.toFile()), "Retry did not publish the game");
    }

    private static void rejectsUnsafeNames(Path files) throws IOException {
        Tree source = new Tree();
        source.add("data-id", "unsafe-id", "../escape", new byte[] {6});
        rejects(files, source, "root", "invalid file or folder name");
        check(Files.notExists(files.resolve(".game-import")), "Unsafe copy was not cleaned up");
        check(Files.notExists(files.resolve("escape")), "Unsafe path escaped the staging directory");
    }

    private static void rejectsLowSpace(Path files) throws IOException {
        install(files, new Tree(), "root", "Old folder");
        Tree source = new Tree();
        source.add("data-id", "archive-id", "Fallout - Voices.bsa", new byte[] {1});
        source.setSize("data-id", "archive-id", 5_000_000_000L);
        GameImport.Progress progress = new GameImport.Progress();
        try {
            GameImport.install(files.toFile(), source, "root", "New folder", progress, () -> 4_000_000_000L);
            throw new AssertionError("Expected rejection for insufficient space");
        } catch (IOException e) {
            check(e.getMessage().contains("Not enough free space"), "Unexpected error: " + e);
            check(e.getMessage().contains(GameImport.formatMb(4_000_000_000L)), "Available space not reported");
        }
        check(source.opened == 0 && progress.copiedBytes == 0, "Copy began before the space check passed");
        check(Files.notExists(files.resolve(".game-import")), "Low space created a staging directory");
        check("Old folder".equals(GameImport.currentFolder(files.toFile())), "Low space replaced the game");
    }

    private static void copiesWithUnknownSize(Path files) throws IOException {
        Tree source = new Tree();
        source.setSize("data-id", "master-id", -1);
        GameImport.Progress progress = new GameImport.Progress();
        GameImport.install(files.toFile(), source, "root", null, progress, () -> 100_000_000L);
        check(progress.totalBytes == GameImport.Progress.UNKNOWN_TOTAL, "Unknown total showed as determinate");
        check(progress.copiedBytes == 3, "Unknown-size file was not counted in copied bytes");
        check(GameImport.isInstalled(files.toFile()), "Unknown-size file prevented a successful import");
    }

    private static void reportsSpaceLostDuringCopy(Path files) throws IOException {
        Tree source = new Tree();
        source.setSize("data-id", "master-id", -1);
        source.files.remove("master-id"); // Simulate an I/O failure once the available space has dropped.
        try {
            GameImport.install(files.toFile(), source, "root", null, new GameImport.Progress(),
                    () -> source.opened == 0 ? 100_000_000L : 0L);
            throw new AssertionError("Expected a failure during copy");
        } catch (IOException e) {
            check(e.getMessage().contains("Not enough free space to finish"), "Unexpected error: " + e);
        }
        check(Files.notExists(files.resolve(".game-import")), "Failed copy left staging files");
        check(!GameImport.isInstalled(files.toFile()), "Failed copy published an incomplete game");
    }

    private static void install(Path files, Tree source, String root, String displayPath) throws IOException {
        GameImport.install(files.toFile(), source, root, displayPath, new GameImport.Progress());
    }

    private static void rejects(Path files, Tree source, String root, String reason) throws IOException {
        try {
            install(files, source, root, null);
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().contains(reason)) return;
            throw e;
        }
        throw new AssertionError("Expected rejection: " + reason);
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
