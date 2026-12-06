package org.nvrs.android;

import java.io.ByteArrayInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;

/** Host-only tests for incremental sync, import progress, space checks, and rollback. */
public final class GameImportTest {
    private static final class Tree implements GameImport.Source {
        final Map<String, List<GameImport.Entry>> tree = new HashMap<>();
        final Map<String, byte[]> files = new HashMap<>();
        final List<String> opened = new ArrayList<>();
        String identity = "test source";
        int maxRead = Integer.MAX_VALUE;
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
            add(parent, id, name, bytes, null);
        }

        void add(String parent, String id, String name, byte[] bytes, FileTime modified) {
            tree.computeIfAbsent(parent, key -> new ArrayList<>())
                    .add(new GameImport.Entry(id, name, bytes == null, bytes == null ? -1 : bytes.length, modified));
            if (bytes != null) files.put(id, bytes);
        }

        void setSize(String parent, String id, long size) {
            List<GameImport.Entry> entries = tree.get(parent);
            for (int i = 0; i < entries.size(); i++) {
                GameImport.Entry entry = entries.get(i);
                if (entry.id.equals(id)) {
                    entries.set(i, new GameImport.Entry(id, entry.name, entry.directory, size, entry.modified));
                    return;
                }
            }
            throw new AssertionError("Missing test entry " + id);
        }

        @Override public String identity() {
            return identity;
        }

        @Override public List<GameImport.Entry> children(String id) {
            return tree.getOrDefault(id, Collections.emptyList());
        }

        @Override public InputStream open(String id) throws IOException {
            opened.add(id);
            byte[] bytes = files.get(id);
            if (bytes == null) throw new IOException("Unreadable " + id);
            return new ByteArrayInputStream(bytes) {
                @Override public synchronized int read(byte[] buffer, int offset, int length) {
                    beforeRead.run();
                    return super.read(buffer, offset, Math.min(length, maxRead));
                }
            };
        }
    }

    public static void main(String[] args) throws IOException {
        Path temp = Files.createTempDirectory("nvrs-game-test-");
        try {
            copiesInstallation(Files.createDirectory(temp.resolve("success")));
            replacesInstallation(Files.createDirectory(temp.resolve("replace")));
            syncsOnlyNewAndChangedFiles(Files.createDirectory(temp.resolve("sync")));
            skipsFilesWithMatchingMetadata(Files.createDirectory(temp.resolve("cached")));
            invalidatesChangedMetadata(Files.createDirectory(temp.resolve("invalidate")));
            syncsPluginLoadOrder(Files.createDirectory(temp.resolve("plugin-times")));
            syncsRemovalsWithoutCopying(Files.createDirectory(temp.resolve("remove")));
            keepsInstallationOnFailure(Files.createDirectory(temp.resolve("keep")));
            rollsBackReusedFiles(Files.createDirectory(temp.resolve("rollback")));
            recoversLegacySwapWithoutSource(Files.createDirectory(temp.resolve("recover-legacy")));
            recoversInterruptedSwap(Files.createDirectory(temp.resolve("recover")), true);
            recoversInterruptedSwap(Files.createDirectory(temp.resolve("recover-on-import")), false);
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
        Files.delete(game.resolve(".game-source"));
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

    private static void syncsOnlyNewAndChangedFiles(Path files) throws IOException {
        byte[] archive = new byte[300_000];
        new Random(12).nextBytes(archive);
        Tree source = new Tree();
        source.add("data-id", "archive-id", "Voices.bsa", archive);
        byte[] plugin = new byte[150_000];
        source.add("data-id", "plugin-id", "Quests.esp", plugin);
        install(files, source, "root", "Original folder");
        Path game = files.resolve("game");
        Path installedArchive = game.resolve("Data/Voices.bsa");
        Path oldArchive = Files.createLink(files.resolve("original-archive"), installedArchive);
        // Pre-sync versions stored the label next to the game folder, not inside it.
        Files.move(game.resolve(".game-source"), files.resolve(".game-source"));
        check("Original folder".equals(GameImport.currentFolder(files.toFile())), "Legacy marker not read");

        plugin[plugin.length - 1] = 9; // Same-size change past the first comparison buffer.
        source.setSize("data-id", "archive-id", -1); // The provider may not report a size.
        source.maxRead = 8_191; // Stream reads need not fill the comparison buffer.
        source.add("data-id", "texture-id", "Texture.dds", new byte[] {4, 5});
        GameImport.Progress progress = new GameImport.Progress();
        GameImport.install(files.toFile(), source, "root", "Synced folder", progress, () -> 16_200_000L);
        check(progress.totalBytes == plugin.length + 2 && progress.copiedBytes == progress.totalBytes,
                "Sync did not limit the space check and progress to changed files");
        check(Files.isSameFile(installedArchive, oldArchive), "Unchanged archive was not reused");
        check(Arrays.equals(Files.readAllBytes(game.resolve("Data/Quests.esp")), plugin), "Same-size edit missed");
        check(Arrays.equals(Files.readAllBytes(game.resolve("Data/Texture.dds")), new byte[] {4, 5}),
                "New file not copied");
        check("Synced folder".equals(GameImport.currentFolder(files.toFile())), "Sync did not update label");
    }

    private static Tree archive(byte[] bytes, FileTime time) {
        Tree source = new Tree();
        source.add("data-id", "archive-id", "Voices.bsa", bytes, time);
        return source;
    }

    private static void skipsFilesWithMatchingMetadata(Path files) throws IOException {
        FileTime time = FileTime.fromMillis(1_600_000_000_000L);
        Tree source = archive(new byte[] {1}, time);
        install(files, source, "root", "Mods");
        Files.delete(files.resolve("game/.game-sync.properties"));

        source.opened.clear();
        install(files, source, "root", "Mods");
        check(source.opened.contains("archive-id"), "An older installation must be compared once");

        source.opened.clear();
        GameImport.Progress progress = new GameImport.Progress();
        GameImport.install(files.toFile(), source, "root", "Mods", progress, () -> 1_000_000L);
        check(!source.opened.contains("archive-id"), "Matching metadata should skip reading the archive");
        check(source.opened.contains("master-id"), "Missing timestamps should still trigger byte comparisons");
        check(progress.totalBytes == 0 && progress.copiedBytes == 0, "No-op sync copied files");

        source.opened.clear();
        source.setSize("data-id", "archive-id", -1);
        install(files, source, "root", "Mods");
        check(source.opened.contains("archive-id"), "Missing size should still trigger a byte comparison");
    }

    private static void invalidatesChangedMetadata(Path files) throws IOException {
        FileTime before = FileTime.fromMillis(1_600_000_000_000L);
        FileTime after = FileTime.fromMillis(before.toMillis() + 60_000);
        Path installed = files.resolve("game/Data/Voices.bsa");
        install(files, archive(new byte[] {1}, before), "root", "Mods");
        install(files, archive(new byte[] {2}, after), "root", "Mods");
        check(Files.readAllBytes(installed)[0] == 2, "Same-size edit with a newer timestamp was missed");
        install(files, archive(new byte[] {3, 4}, after), "root", "Mods");
        check(Files.size(installed) == 2, "Size change with the same timestamp was missed");

        Files.write(installed, new byte[] {8, 8});
        Files.setLastModifiedTime(installed, before);
        install(files, archive(new byte[] {3, 4}, after), "root", "Mods");
        check(Arrays.equals(Files.readAllBytes(installed), new byte[] {3, 4}), "Installed edit was missed");

        Tree differentFolder = archive(new byte[] {5, 6}, after);
        differentFolder.identity = "other folder";
        install(files, differentFolder, "root", "Mods");
        check(Arrays.equals(Files.readAllBytes(installed), new byte[] {5, 6}), "Cache was reused for a different source");
    }

    private static Tree plugins(byte version, FileTime modTime, FileTime patchTime) {
        Tree source = new Tree();
        source.add("data-id", "mod", "Mod.ESP", new byte[] {version}, modTime);
        source.add("data-id", "patch", "Patch.esp", new byte[] {1}, patchTime);
        return source;
    }

    private static void syncsPluginLoadOrder(Path files) throws IOException {
        Path mod = files.resolve("game/Data/Mod.ESP");
        Path patch = files.resolve("game/Data/Patch.esp");
        FileTime early = FileTime.fromMillis(1_600_000_000_000L);
        FileTime late = FileTime.fromMillis(early.toMillis() + 60_000);
        install(files, plugins((byte) 1, early, late), "root", "Mods");
        check(Files.getLastModifiedTime(mod).equals(early) && Files.getLastModifiedTime(patch).equals(late),
                "First sync lost the source plugin order");

        FileTime edited = FileTime.fromMillis(early.toMillis() + 1_000);
        install(files, plugins((byte) 2, edited, late), "root", "Mods");
        check(Files.readAllBytes(mod)[0] == 2 && Files.getLastModifiedTime(mod).equals(edited)
                        && Files.getLastModifiedTime(patch).equals(late), "Edited mod moved after its patch");
        install(files, plugins((byte) 3, null, null), "root", "Mods");
        check(Files.readAllBytes(mod)[0] == 3 && Files.getLastModifiedTime(mod).equals(edited),
                "Missing provider timestamp changed the installed order");

        Tree reordered = plugins((byte) 3, late, early);
        reordered.setSize("data-id", "master-id", -1);
        reordered.files.put("master-id", new byte[0]);
        rejects(files, reordered, "root", "FalloutNV.esm is empty");
        check(Files.getLastModifiedTime(mod).equals(edited) && Files.getLastModifiedTime(patch).equals(late),
                "Failed sync changed the installed plugin order");
        install(files, plugins((byte) 3, late, early), "root", "Mods");
        check(Files.getLastModifiedTime(mod).equals(late) && Files.getLastModifiedTime(patch).equals(early),
                "Timestamp-only reorder was ignored");
    }

    private static void syncsRemovalsWithoutCopying(Path files) throws IOException {
        Tree source = new Tree();
        source.add("root", "high-id", "High.ini", new byte[] {4});
        source.add("data-id", "dir-id", "Mod", null);
        source.add("dir-id", "file-id", "Texture.dds", new byte[] {5});
        install(files, source, "root", "Mods");
        GameImport.Progress progress = new GameImport.Progress();
        GameImport.install(files.toFile(), new Tree(), "root", "Mods", progress, () -> 1_000_000L);
        check(progress.totalBytes == 0 && progress.copiedBytes == 0, "Delete-only sync copied files");
        check(Files.notExists(files.resolve("game/Data/Mod")), "Removed mod folder still present");
        check(Files.notExists(files.resolve("game/high.ini")), "Removed optional INI still present");
        check(GameImport.isInstalled(files.toFile()), "Delete-only sync broke installation");
    }

    private static void keepsInstallationOnFailure(Path files) throws IOException {
        Tree original = new Tree();
        original.add("data-id", "mod-id", "KeepMe.esp", new byte[] {5});
        install(files, original, "root", "Good folder");
        Path game = files.resolve("game");
        Tree broken = new Tree((byte) 4);
        broken.add("data-id", "archive-id", "Fallout - Voices.bsa", new byte[] {1, 2, 3});
        broken.files.put("archive-id", new byte[] {1});
        rejects(files, broken, "root", "not fully readable");
        check(Arrays.equals(Files.readAllBytes(game.resolve("FalloutNV.exe")), new byte[] {1}),
                "Failed import damaged the existing game");
        check(Files.isRegularFile(game.resolve("Data/KeepMe.esp")), "Failed import removed an old file");
        check("Good folder".equals(GameImport.currentFolder(files.toFile())), "Failed import changed the source marker");
        check(!Files.exists(files.resolve(".game-import")), "Failed copy was not cleaned up");
        check(!Files.exists(files.resolve(".game-old")), "Backup remains after failed replace");
    }

    private static void rollsBackReusedFiles(Path files) throws IOException {
        install(files, new Tree(), "root", "Original folder");
        Tree broken = new Tree();
        broken.setSize("data-id", "master-id", -1);
        broken.files.put("master-id", new byte[0]);
        // Validation fails after unchanged files have moved into staging.
        rejects(files, broken, "root", "FalloutNV.esm is empty");
        Path game = files.resolve("game");
        check(GameImport.isInstalled(files.toFile()), "Rollback lost a reused file");
        check(Files.isRegularFile(game.resolve("Fallout_default.ini")), "Rollback lost the old INI");
        check(Files.size(game.resolve("Data/FalloutNV.esm")) == 1, "Rollback kept the staged empty file");
        check("Original folder".equals(GameImport.currentFolder(files.toFile())), "Rollback changed source marker");
        check(Files.notExists(files.resolve(".game-import-reuse")), "Rollback left a journal behind");
    }

    private static void recoversLegacySwapWithoutSource(Path files) throws IOException {
        install(files, new Tree(), "root", "Original folder");
        Path game = files.resolve("game");
        Path backup = files.resolve(".game-old");
        Files.move(game.resolve(".game-source"), files.resolve(".game-source"));
        Path stage = Files.createDirectory(files.resolve(".game-import"));
        Files.write(stage.resolve("FalloutNV.exe"), new byte[] {9});
        Files.move(game, backup);
        check(GameImport.hasInterruptedSwap(files.toFile()), "Launcher did not detect the interrupted swap");

        try (ProfileSession ignored = ProfileSession.open(files.toFile(), false)) {
            try {
                GameImport.recoverInterruptedSwap(files.toFile());
                throw new AssertionError("Recovery bypassed the profile lock");
            } catch (IOException expected) {
                check(Files.notExists(game) && Files.isDirectory(backup), "Failed recovery modified the game");
            }
        }

        GameImport.recoverInterruptedSwap(files.toFile());
        check(GameImport.isInstalled(files.toFile()), "Recovery without a source lost the prior installation");
        check(Arrays.equals(Files.readAllBytes(game.resolve("FalloutNV.exe")), new byte[] {1}),
                "Recovery published the staged executable");
        check("Original folder".equals(GameImport.currentFolder(files.toFile())), "Recovery lost the legacy marker");
        check(Files.notExists(backup) && !GameImport.hasInterruptedSwap(files.toFile()),
                "The launcher still sees an interrupted swap after recovery");
        GameImport.recoverInterruptedSwap(files.toFile()); // A later launch is a no-op.
    }

    private static void recoversInterruptedSwap(Path files, boolean standalone) throws IOException {
        install(files, new Tree(), "root", "Original folder");
        Path game = files.resolve("game");
        Path backup = files.resolve(".game-old");
        Path stage = Files.createDirectory(files.resolve(".game-import"));
        Path journal = files.resolve(".game-import-reuse");
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(journal))) {
            out.writeInt(2);
            out.writeUTF("FalloutNV.exe");
            out.writeUTF("Data/FalloutNV.esm");
        }
        Files.move(game, backup);
        Files.move(backup.resolve("FalloutNV.exe"), stage.resolve("FalloutNV.exe"));
        // The second reused file hasn't moved yet; a staged edit isn't part of rollback.
        Files.write(stage.resolve("Fallout_default.ini"), new byte[] {9});

        if (standalone) GameImport.recoverInterruptedSwap(files.toFile());
        else rejects(files, new Tree(), "data-id", "Data folder");
        check(GameImport.isInstalled(files.toFile()), "Interrupted swap lost the prior installation");
        check("Original folder".equals(GameImport.currentFolder(files.toFile())), "Recovery lost the source marker");
        check(Arrays.equals(Files.readAllBytes(game.resolve("Fallout_default.ini")), new byte[] {2}),
                "Recovery published a staged edit");
        check(Files.notExists(stage) && Files.notExists(backup) && Files.notExists(journal),
                "Interrupted swap was not cleaned up");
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
        source = new Tree();
        source.setSize("data-id", "master-id", -1);
        source.files.put("master-id", new byte[0]);
        rejects(files, source, "root", "FalloutNV.esm is empty");
        check(Files.notExists(files.resolve("game")), "Empty master was published");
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
        check(source.opened.size() == 3 && progress.copiedBytes == 0, "Space check did more than compare existing files");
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
                    () -> source.opened.isEmpty() ? 100_000_000L : 0L);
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
