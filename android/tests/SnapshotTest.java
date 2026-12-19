package org.nvrs.android;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Host-only tests for the parts of the launcher's index that are pure Java: the payload the game
 * process decodes ({@link SnapshotCodec}, including a golden fixture `game_io`'s decoder also
 * reads), the folder walk ({@link SnapshotWalk}) and what a Play publishes ({@link GameVfs}).
 */
public final class SnapshotTest {
    /**
     * The golden payload, as hex text: {@code crates/engine-platform/tests/fixtures/snapshot-v1.hex}
     * ({@code xxd -p} of the bytes; the repository holds no binary files).
     */
    private static final String FIXTURE = "crates/engine-platform/tests/fixtures/snapshot-v1.hex";
    private static final String EXE_ID = "primary:nv/FalloutNV.exe";
    private static final String DATA_ID = "primary:nv/Data";
    private static final String ESM_ID = "primary:nv/Data/FalloutNV.esm";
    private static final String ESP_ID = "primary:nv/Data/Caf\u00e9.esp";
    private static final String TEXTURES_ID = "primary:nv/Data/Textures";

    public static void main(String[] args) throws IOException {
        encodedBytesAreTheCommittedFixture();
        docIdsNameTheFilesAndNotTheFolders();
        docIdsOfNothingAreEmpty();
        walkIsDeterministic();
        walkStopsAtTheEntryLimit();
        walkOfAModLeavesOutHiddenAndInstallerFiles();
        walkKeepsTheMastersCasing();
        installerUsesOnlyRequestedFilesAndItsOwnStage();
        warningsOnlyNameActualUnsupportedDlls();
        playPublishesOnlyWhatChanged();
        modChangesKeepTheInstallationIndex();
        rescanOfTheGameKeepsTheModsRows();
        System.out.println("Snapshot checks passed");
    }

    private static void installerUsesOnlyRequestedFilesAndItsOwnStage() throws IOException {
        Path files = Files.createTempDirectory("installer");
        try {
            ModStage first = ModStage.begin(files, "player");
            String backup = PlayerDataPaths.TEMP_PREFIX + "oldmod-" + first.token + "-";
            check("My-Mod".equals(ModStage.backupTarget(backup + "My-Mod")), "Recovery and delete match the same backup");
            check(ModStage.backupTarget(backup + ".private") == null && ModStage.backupTarget(backup) == null
                    && ModStage.backupTarget(backup.replace(first.token, "bad") + "My-Mod") == null,
                    "Ignore unrelated hidden folders");
            Files.writeString(first.archive, "archive");
            Files.writeString(first.dir.resolve("needed"), "deadmoney.esm\ntextures/pack.dds\nplugins.txt\n");
            FomodFiles facts = new FomodFiles(first.dir);
            facts.scan(id -> entries(entry("dlc", "DeadMoney.esm", false, 1),
                    entry("meshes", "Meshes", true, 0)), "game", false);
            Map<String, List<SnapshotCodec.Entry>> tree = new HashMap<>();
            tree.put("data", entries(entry("tex", "Textures", true, 0),
                    entry("list", "plugins.txt", false, 2), entry("other", "Unrelated", true, 0)));
            tree.put("tex", entries(entry("dds", "Pack.DDS", false, 1)));
            facts.scan(tree::get, "data", true);
            facts.save(first.dir);
            check(new HashSet<>(Files.readAllLines(first.dir.resolve("active"))).equals(
                    Set.of("deadmoney.esm", "textures/pack.dds")), "Only game-visible files count");
            Files.writeString(first.dir.resolve("needed"), "on.esp\noff.esp\noverride.esm\nabsent.esp\n");
            FomodFiles plugins = new FomodFiles(first.dir);
            check(plugins.needsPluginList(), "Base plugin conditions require the load order");
            plugins.basePlugins("ON.esp\r\nAbsent.esp\r\n");
            plugins.scan(id -> entries(entry("a", "On.esp", false, 1), entry("b", "Off.esp", false, 1),
                    entry("c", "Override.esm", false, 1)), "game", false);
            plugins.scan(id -> entries(entry("d", "Override.esm", false, 1)), "mod", true);
            plugins.save(first.dir);
            check(new HashSet<>(Files.readAllLines(first.dir.resolve("active"))).equals(Set.of("on.esp", "override.esm"))
                    && Files.readAllLines(first.dir.resolve("inactive")).equals(List.of("off.esp")),
                    "Distinguish inactive, missing and overridden base plugins");
            first.conflict("My Mod", "content://mods/123");
            Files.delete(first.archive);
            for (String invalid : new String[]{null, "", "../bad", "1-1-1-1-1"}) {
                try {
                    ModStage.open(files, invalid);
                    throw new AssertionError("Invalid installer ID accepted");
                } catch (IOException expected) { }
            }
            ModStage interrupted = ModStage.create(files, "player");
            interrupted.discard();
            ModStage restored = ModStage.open(files, first.token);
            check(restored.replacementName().equals("My Mod"), "Use the existing folder spelling");
            restored.checkReplacement("My Mod", "content://mods/123");
            try {
                restored.checkReplacement("My Mod", "content://mods/456");
                throw new AssertionError("Never overwrite a different folder with the same name");
            } catch (IOException expected) { }
            try {
                restored.checkReplacement("Other", "content://mods/123");
                throw new AssertionError("Never overwrite a renamed folder");
            } catch (IOException expected) { }
            restored.checkPlayer("player");
            try {
                restored.checkPlayer("other");
                throw new AssertionError("A wizard cannot switch Player data folders");
            } catch (IOException expected) { }
            ModStage next = ModStage.begin(files, "player");
            Files.writeString(next.archive, "new");
            check(!Files.exists(first.dir), "A new import reclaims abandoned installers");
            try {
                ModStage.open(files, first.token);
                throw new AssertionError("A stale wizard cannot resume a new archive");
            } catch (IOException expected) { }
            restored.discard();
            check(Files.exists(next.archive), "Old cleanup cannot remove a new archive");
            ModStage download = ModStage.create(files, "player");
            download.reclaimOthers();
            check(!Files.exists(next.dir) && Files.exists(download.dir), "Accepted download supersedes old installer");
            download.discard();
            check(!Files.exists(download.dir), "Cancel removes all wizard files");
        } finally { GameImport.deleteTree(files); }
    }

    private static void warningsOnlyNameActualUnsupportedDlls() throws IOException {
        File files = Files.createTempDirectory("dll-warnings").toFile();
        try {
            DllWarnings.Report report = new DllWarnings.Report();
            for (String name : Arrays.asList("MCM.ini", "NeedsMCM.esp", "scripts/Script.txt", "x.dll.bak",
                    "JIP_NVSE.dll", "ui_organizer.DLL", "nvse_1_4.dll", "nvse_1_4ng.dll", "nvse_steam_loader.dll")) {
                DllWarnings.checkInstall(name);
                report.file("Data/NVSE/Plugins/" + name);
            }
            check(report.empty(), "No dependency guesses, disabled DLLs or built-in equivalents");
            report.file("Data/NVSE/Plugins/nvse_stewie_tweaks.DlL");
            report.file("Data/Other.dll");
            report.file("Data/NVSE/Plugins/JohnnyGuitarNVSE.dll");
            report.file("Data/NVSE/Plugins/NVTF.dll. ");
            for (String name : Arrays.asList("nvse_stewie_tweaks.DlL", "NVTF.dll", "Other.dll. ", "JohnnyGuitarNVSE.dll")) {
                try {
                    DllWarnings.checkInstall(name);
                    throw new AssertionError("Should reject " + name);
                } catch (IOException expected) {
                    check(expected.getMessage().contains(name), "The refusal names the unsupported DLL");
                }
            }
            check(report.details().contains("editor IDs") && report.details().contains("timing fixes"),
                    "Partial and redundant DLLs explain built-in features");
            DllWarnings warnings = new DllWarnings();
            warnings.replace("Pack (2)", report);
            warnings.save(files, "one");
            check(DllWarnings.read(files, "two") == null, "Never show another player's mod warnings");
            DllWarnings cached = DllWarnings.read(files, "one");
            check(cached.get("Pack") == null && cached.get("Pack (2)").details().equals(report.details()),
                    "Warnings use the published folder name");
            List<String> lines = new ArrayList<>();
            cached.log(lines::add);
            check(lines.size() == 4 && lines.get(1).contains("Pack (2): Data/Other.dll"),
                    "Cached Play logs actual paths, not dependencies");
            cached.replace("Pack (2)", new DllWarnings.Report());
            cached.save(files, "one");
            check(DllWarnings.read(files, "one").get("Pack (2)") == null, "Removing a mod clears its warnings");
            DllWarnings.clear(files);
            check(DllWarnings.read(files, "one") == null, "A forced rescan drops cached warnings");
        } finally { GameImport.deleteTree(files.toPath()); }
    }

    private static List<SnapshotCodec.SnapshotRow> fixtureRows() {
        return Arrays.asList(
                new SnapshotCodec.SnapshotRow(false, 1_234_567, 1_700_000_000_123L,
                        "FalloutNV.exe", EXE_ID),
                new SnapshotCodec.SnapshotRow(true, 0, 1_700_000_000_456L, "Data", DATA_ID),
                new SnapshotCodec.SnapshotRow(false, 42, 1_700_000_000_789L,
                        "Data/FalloutNV.esm", ESM_ID),
                new SnapshotCodec.SnapshotRow(false, 7, 0, "Data/Caf\u00e9.esp", ESP_ID),
                new SnapshotCodec.SnapshotRow(true, 0, 0, "Data/Textures", TEXTURES_ID));
    }

    /** The golden payload's bytes, from the hex text. */
    private static byte[] fixturePayload() throws IOException {
        String hex = Files.readString(Path.of(FIXTURE)).replaceAll("\\s+", "");
        return HexFormat.of().parseHex(hex);
    }

    private static void encodedBytesAreTheCommittedFixture() throws IOException {
        byte[] expected = fixturePayload();
        check(Arrays.equals(SnapshotCodec.encode(fixtureRows()), expected),
                "The encoder writes the bytes the committed fixture holds, and game_io decodes those");
    }

    private static void docIdsNameTheFilesAndNotTheFolders() throws IOException {
        byte[] payload = fixturePayload();
        check(SnapshotCodec.docIds(payload).equals(
                        new HashSet<>(Arrays.asList(EXE_ID, ESM_ID, ESP_ID))),
                "Only files are openable, so a folder's document ID is not named");
    }

    private static void docIdsOfNothingAreEmpty() throws IOException {
        check(SnapshotCodec.docIds(null).isEmpty(), "No payload names nothing");
        check(SnapshotCodec.docIds(SnapshotCodec.encode(Collections.emptyList())).isEmpty(),
                "An empty payload names nothing");
    }

    private static void walkIsDeterministic() throws IOException {
        Map<String, List<SnapshotCodec.Entry>> tree = new HashMap<>();
        tree.put("root", entries(
                entry("b", "b.esp", false, 1),
                entry("a", "a.esp", false, 2),
                entry("sub", "Sub", true, 0)));
        tree.put("sub", entries(
                entry("deep", "deep.dds", false, 3),
                entry("empty", "Empty", true, 0)));
        tree.put("empty", Collections.emptyList());

        List<String> first = pathsOf(SnapshotWalk.walk(
                tree::get, "root", "Data", false, 100, new HashSet<>()));
        List<String> second = pathsOf(SnapshotWalk.walk(
                tree::get, "root", "Data", false, 100, new HashSet<>()));
        check(first.equals(second), "Two walks of one tree give the same order");
        check(first.equals(Arrays.asList("Data/Sub", "Data/Sub/Empty", "Data/Sub/deep.dds",
                        "Data/a.esp", "Data/b.esp")),
                "Rows come sorted by path, so a folder precedes everything below it");
    }

    private static void walkStopsAtTheEntryLimit() {
        Map<String, List<SnapshotCodec.Entry>> tree = new HashMap<>();
        tree.put("root", entries(
                entry("a", "a.esp", false, 1),
                entry("b", "b.esp", false, 2)));
        boolean failed = false;
        try {
            SnapshotWalk.walk(tree::get, "root", "Data", false, 1, new HashSet<>());
        } catch (IOException e) {
            failed = "The Data folder has too many files.".equals(e.getMessage());
        }
        check(failed, "More entries than the cap stops the walk with the folder's message");
    }

    private static void walkOfAModLeavesOutHiddenAndInstallerFiles() throws IOException {
        Map<String, List<SnapshotCodec.Entry>> tree = new HashMap<>();
        tree.put("root", entries(
                entry("hidden", ".hidden", false, 1),
                entry("zip", "archive.zip", false, 2),
                entry("pl", "plugins.txt", false, 3),
                entry("esp", "Mod.esp", false, 4),
                entry("dir", "installed archives", true, 0)));
        tree.put("dir", entries(entry("inside", "inside.txt", false, 5)));
        Set<String> allowed = new HashSet<>();
        List<String> paths = pathsOf(
                SnapshotWalk.walk(tree::get, "root", "Data", true, 100, allowed));
        check(paths.equals(Collections.singletonList("Data/Mod.esp")),
                "A mod's content root drops hidden names, archives and the installer's files");
        check(allowed.equals(Collections.singleton("esp")), "Only the packed file is openable");
    }

    private static void walkKeepsTheMastersCasing() throws IOException {
        Map<String, List<SnapshotCodec.Entry>> tree = new HashMap<>();
        tree.put("root", entries(entry("esm", "falloutnv.esm", false, 1)));
        List<String> paths = pathsOf(
                SnapshotWalk.walk(tree::get, "root", "Data", false, 100, new HashSet<>()));
        check(paths.equals(Collections.singletonList("Data/FalloutNV.esm")),
                "The native game checks the master's name with exact casing");
    }

    private static void playPublishesOnlyWhatChanged() throws IOException {
        Path root = Files.createTempDirectory("nv-vfs");
        try {
            File files = root.toFile();
            String baseKey = "nv-rs vfs 1\nbase";
            String modsKey = "nv-rs vfs 1\nmods";
            check(!GameVfs.current(files, false, baseKey), "Nothing is published yet");

            // A null payload means "the file on disk is already these rows": nothing is written.
            GameVfs.writeBase(files, baseKey, null);
            GameVfs.writeMods(files, modsKey, null);
            check(!GameVfs.current(files, false, baseKey),
                    "Reusing a payload publishes nothing, so nothing appears");

            GameVfs.writeBase(files, baseKey, new byte[] {1, 2, 3});
            GameVfs.writeMods(files, modsKey, new byte[] {4, 5});
            check(GameVfs.current(files, false, baseKey) && GameVfs.current(files, true, modsKey),
                    "A written payload matches its fingerprint");
            check(!GameVfs.current(files, false, modsKey), "A fingerprint of another tree is a miss");
            check(Arrays.equals(GameVfs.readPacked(files, true), new byte[] {4, 5}),
                    "The game reads the rows the launcher published");

            Files.delete(GameVfs.directory(files).toPath().resolve("base.snapshot"));
            check(!GameVfs.current(files, false, baseKey),
                    "A fingerprint without its payload is a miss, so Play rebuilds it");
        } finally {
            GameImport.deleteTree(root);
        }
    }

    private static void modChangesKeepTheInstallationIndex() throws IOException {
        Path root = Files.createTempDirectory("nv-vfs");
        try {
            File files = root.toFile();
            String baseKey = "nv-rs vfs 1\nbase";
            String modsKey = "nv-rs vfs 1\nmods";
            GameVfs.writeBase(files, baseKey, new byte[] {1});
            GameVfs.writeMods(files, modsKey, new byte[] {2});
            GameVfs.writePlugins(files, "nv-rs plugins 1", "mods", "abcd");
            GameVfs.writePlugins(files, "nv-rs plugins 2", "mods", "");
            check(GameVfs.readPlugins(files, "nv-rs plugins 2") != null,
                    "An asset-only modpack's empty plugins.txt is still a cached answer");

            GameVfs.invalidateMods(files);
            check(GameVfs.current(files, false, baseKey),
                    "A mod change keeps the installation's rows: re-walking Data costs seconds");
            check(!GameVfs.current(files, true, modsKey), "A mod change drops the mods' rows");
            check(GameVfs.readPlugins(files, "nv-rs plugins 1") == null,
                    "A mod change drops the plugins.txt answer");

            GameVfs.writeMods(files, modsKey, new byte[] {2});
            GameVfs.removeMods(files);
            check(GameVfs.current(files, false, baseKey),
                    "Disabling the last mod keeps the installation's rows");
            check(!GameVfs.current(files, true, modsKey),
                    "Disabling the last mod removes the mods' rows");
        } finally {
            GameImport.deleteTree(root);
        }
    }

    private static void rescanOfTheGameKeepsTheModsRows() throws IOException {
        Path root = Files.createTempDirectory("nv-vfs");
        try {
            File files = root.toFile();
            GameVfs.writeBase(files, "nv-rs vfs 1\nbase", new byte[] {1});
            GameVfs.writeMods(files, "nv-rs vfs 1\nmods", new byte[] {2});
            GameVfs.writePlugins(files, "nv-rs plugins 1", "mods", "abcd");

            GameVfs.invalidateGame(files);
            check(!GameVfs.current(files, false, "nv-rs vfs 1\nbase"),
                    "A re-scan drops the installation's rows, so the next Play walks it again");
            check(GameVfs.current(files, true, "nv-rs vfs 1\nmods"),
                    "The mods are another tree: their rows stay, and so does their walk");
            check(GameVfs.readPlugins(files, "nv-rs plugins 1") == null,
                    "A re-scan drops the plugins.txt answer, which names the game's own masters");
        } finally {
            GameImport.deleteTree(root);
        }
    }

    private static SnapshotCodec.Entry entry(String id, String name, boolean directory, long size) {
        return new SnapshotCodec.Entry(id, name, directory, size, 1_700_000_000_000L);
    }

    private static List<SnapshotCodec.Entry> entries(SnapshotCodec.Entry... entries) {
        return new ArrayList<>(Arrays.asList(entries));
    }

    private static List<String> pathsOf(List<SnapshotCodec.SnapshotRow> rows) {
        List<String> paths = new ArrayList<>(rows.size());
        for (SnapshotCodec.SnapshotRow row : rows) paths.add(row.path);
        return paths;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
