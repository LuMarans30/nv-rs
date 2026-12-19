package org.nvrs.android;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** SAF supplies bytes, not filesystem paths. Names are display metadata only. */
final class ModStore {
    private static volatile Listing lastListing;
    private static native String request(String files, String action, String argument, long room) throws IOException;
    private static native String prepareOverlay(String files, boolean hasEnabledMods,
            String[] officialMasters, String[] pluginNames, byte[][] pluginHeaders) throws IOException;

    static final class Listing {
        final Uri tree;
        final String rows;
        final DllWarnings warnings;

        private Listing(Uri tree, String rows, DllWarnings warnings) {
            this.tree = tree;
            this.rows = rows;
            this.warnings = warnings == null ? new DllWarnings() : warnings;
        }
    }

    /** Read-only placeholder while the serialized worker is busy. Never use for editing. */
    static Listing cachedList(Uri tree) {
        Listing listing = lastListing;
        return listing != null && Objects.equals(listing.tree, tree) ? listing : null;
    }

    static CompletableFuture<Listing> list(Context context) {
        Context app = context.getApplicationContext();
        return CompletableFuture.supplyAsync(() -> {
            try {
                PlayerDataTree tree = PlayerData.open(app);
                Listing listing = tree == null ? new Listing(null, "", null)
                        : new Listing(tree.treeUri(), tree.folderModsList(),
                                DllWarnings.read(app.getFilesDir(), tree.treeUri().toString()));
                lastListing = listing;
                return listing;
            } catch (SecurityException e) {
                throw lostAccess(e);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        }, LauncherWork.reader());
    }

    static LauncherWork.Operation<Uri> modsFolder(Context context, Uri tree) {
        Context app = context.getApplicationContext();
        return LauncherWork.start(LauncherWork.Kind.MOD_FOLDER, "Opening mods folder…", op -> {
            // modsFolder can recreate the directory if it was removed in Files.
            try (ProfileSession ignored = ProfileSession.open(app.getFilesDir(), false)) {
                return new PlayerDataTree(app.getContentResolver(), tree).modsFolder();
            } catch (SecurityException e) {
                throw lostAccess(e);
            }
        });
    }

    /**
     * Called under Play's launcher slot and the profile lock, not as a second operation.
     *
     * <p>Reading every enabled mod's plugin headers for `plugins.txt` costs a SAF query per mod,
     * so the answer is cached against the same fingerprint as the packed mod rows, the game's own
     * `Data`, the base profile's list and the code page: a repeated Play that changed none of
     * them writes nothing and reads no mod folder.
     */
    static String prepareForPlay(File files, PlayerDataTree player, GameDocumentTree game,
            LauncherWork.Operation<?> op, String modsFingerprint, String baseFingerprint)
            throws IOException {
        GameImport.deleteTree(files.toPath().resolve(".mod-upload"));
        String key = pluginsKey(files, modsFingerprint, baseFingerprint);
        GameVfs.Plugins cached = GameVfs.readPlugins(files, key);
        if (cached != null && pluginsStillMatch(files, cached)) {
            op.phase("Preparing the game profile…");
            return cached.profile;
        }
        op.phase("Checking mods…");
        // Only plugin headers and names cross into Rust; no mod or game file is copied.
        List<String> officialMasters = GameDocumentTree.granted(game::officialMastersInData);
        PlayerDataTree.EnabledModsPlugins mods =
                player.collectEnabledModsPlugins(officialMasters);
        op.phase("Preparing the game profile…");
        System.loadLibrary("nv_android_settings");
        String profile = prepareOverlay(files.toString(), mods.hasEnabledMods,
                mods.officialMasters, mods.pluginNames, mods.pluginHeaders);
        GameVfs.writePlugins(files, key, profile,
                "mods".equals(profile) ? digestOf(pluginsFile(files, "mods")) : "-");
        return profile;
    }

    /** `plugins.txt` as the game reads it for a profile: its local AppData on internal storage. */
    private static java.nio.file.Path pluginsFile(File files, String profile) {
        return files.toPath().resolve(".local/share/nv-rs").resolve(profile)
                .resolve("AppData/Local/FalloutNV/plugins.txt");
    }

    private static boolean pluginsStillMatch(File files, GameVfs.Plugins cached) throws IOException {
        java.nio.file.Path mods = pluginsFile(files, "mods");
        if (!"mods".equals(cached.profile)) {
            // The last mod was disabled or removed: its list must not stay behind.
            Files.deleteIfExists(mods);
            return true;
        }
        return Files.exists(mods) && digestOf(mods).equals(cached.digest);
    }

    /** A file's bytes as hex: `plugins.txt` is a few hundred bytes, and a rewrite by anything
     *  else is then seen however little it changes. */
    private static String digestOf(java.nio.file.Path path) throws IOException {
        StringBuilder digest = new StringBuilder();
        appendHex(digest, Files.readAllBytes(path));
        return digest.toString();
    }

    private static String pluginsKey(File files, String modsFingerprint, String baseFingerprint)
            throws IOException {
        StringBuilder key = new StringBuilder("nv-rs plugins 2\n");
        String page = System.getenv("NV_CODE_PAGE");
        key.append(page == null ? "" : page).append('\n');
        key.append(modsFingerprint).append('\n').append(baseFingerprint).append('\n');
        // The player's base list is rewritten by the game, so its content, not its time, is what
        // matters: an identical rewrite keeps the cache.
        byte[] base;
        try {
            base = Files.readAllBytes(pluginsFile(files, "game"));
        } catch (java.nio.file.NoSuchFileException e) {
            base = null;
        }
        key.append(base == null ? "absent " : "present ");
        if (base != null) appendHex(key, base);
        return key.toString();
    }

    private static void appendHex(StringBuilder out, byte[] bytes) {
        for (byte b : bytes) {
            out.append(Character.forDigit((b >> 4) & 0xf, 16))
                    .append(Character.forDigit(b & 0xf, 16));
        }
    }

    static final class Change {
        final String installer, conflict;
        Change(String installer, String conflict) {
            this.installer = installer;
            this.conflict = conflict;
        }
    }

    interface Archive {
        String copy(Context app, OutputStream out, long room, LauncherWork.Operation<?> op) throws IOException;
    }

    static LauncherWork.Operation<Change> start(Context context, String action, String key, Archive archive) {
        Context app = context.getApplicationContext();
        String status;
        switch (action) {
            case "install": status = "Preparing mod import…"; break;
            case "finish": status = "Extracting selected files…"; break;
            case "overwrite": status = "Replacing installed mod…"; break;
            case "delete": status = "Deleting mod…"; break;
            case "reorder": status = "Saving mod order…"; break;
            default: status = "Saving mod settings…";
        }
        return LauncherWork.start(LauncherWork.Kind.MOD_CHANGE, status, op -> {
            File files = app.getFilesDir();
            try (ProfileSession ignored = ProfileSession.open(files, false)) {
                // Staged imports invalidate only at publication, not on download or inspection.
                if (!action.equals("install") && !action.equals("finish") && !action.equals("overwrite")) {
                    GameVfs.invalidateMods(files);
                }
                return mutate(app, files, op, action, key, archive);
            } catch (SecurityException e) {
                throw lostAccess(e);
            }
        });
    }

    private static Change mutate(Context app, File files, LauncherWork.Operation<?> op,
            String action, String key, Archive archive) throws IOException {
        switch (action) {
            case "install":
                if (archive == null) throw new IOException("No archive was selected.");
                System.loadLibrary("nv_android_settings");
                return install(app, files, archive, playerTree(app), op);
            case "finish":
            case "overwrite":
                boolean overwrite = action.equals("overwrite");
                ModStage stage = ModStage.open(files.toPath(), key);
                Change result = null;
                try {
                    PlayerDataTree tree = playerTree(app);
                    stage.checkPlayer(tree.treeUri().toString());
                    Uri mods = tree.prepareModsFolder();
                    String name;
                    if (overwrite) name = stage.replacementName();
                    else {
                        System.loadLibrary("nv_android_settings");
                        GameImport.deleteTree(stage.dir.resolve("previews"));
                        name = request(stage.dir.toString(), "finish", "", room(files));
                    }
                    result = publish(files, stage, tree, mods, name, overwrite, op);
                    return result;
                } finally { if (result == null || result.installer == null) stage.discard(); }
            case "enable":
            case "disable":
                playerTree(app).setFolderModEnabled(key, action.equals("enable"));
                break;
            case "reorder":
                playerTree(app).reorderFolderMods(key.isEmpty()
                        ? Collections.emptyList() : Arrays.asList(key.split("\n", -1)));
                break;
            case "delete":
                PlayerDataTree player = playerTree(app);
                player.deleteFolderMod(key);
                clearWarnings(files, player, key);
                break;
            default:
                throw new IOException("Unknown mod action.");
        }
        return null;
    }

    private static CompletionException lostAccess(SecurityException cause) {
        return new CompletionException(new IOException("Android lost access to Player data. Choose the folder again.", cause));
    }

    private static PlayerDataTree playerTree(Context app) throws IOException {
        PlayerDataTree tree = PlayerData.open(app);
        if (tree == null) throw new IOException("Choose a Player data folder in Settings first.");
        return tree;
    }

    static Archive localArchive(Uri uri) {
        if (uri == null) return null;
        return (app, out, room, op) -> {
            op.phase("Copying mod archive…");
            String name = "Mod";
            try (Cursor cursor = app.getContentResolver().query(uri,
                    new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) name = cursor.getString(0);
            }
            try (InputStream input = app.getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IOException("Could not open the selected archive.");
                copyArchive(input, out, room, null);
            }
            return name;
        };
    }

    static long copyArchive(InputStream input, OutputStream out, long room, LauncherWork.Operation<?> download)
            throws IOException {
        long copied = 0, nextUpdate = 1L << 20;
        byte[] buffer = new byte[128 * 1024];
        for (int n; (n = input.read(buffer)) != -1;) {
            copied += n;
            if (copied > room) throw new IOException("Not enough free storage to import this archive.");
            out.write(buffer, 0, n);
            if (download != null && copied >= nextUpdate) {
                download.phase("Downloading from Nexus Mods… " + (copied >> 20) + " MiB");
                nextUpdate = copied + (1L << 20);
            }
        }
        return copied;
    }

    private static Change install(Context app, File files, Archive archive, PlayerDataTree tree,
            LauncherWork.Operation<?> op) throws IOException {
        Uri mods = tree.prepareModsFolder(); // Verify the destination and reclaim abandoned uploads first.
        // External links can interrupt another installer. Keep it until this import succeeds.
        boolean external = archive instanceof NexusDownload;
        String player = tree.treeUri().toString();
        ModStage stage = external ? ModStage.create(files.toPath(), player) : ModStage.begin(files.toPath(), player);
        Change result = null;
        try {
            String name;
            try (OutputStream out = Files.newOutputStream(stage.archive)) {
                name = archive.copy(app, out, room(files), op);
            }
            op.phase("Reading mod archive…");
            String displayName = request(stage.dir.toString(), "install", name, room(files));
            if (!displayName.isEmpty()) {
                result = publish(files, stage, tree, mods, displayName, false, op);
                return result;
            }
            op.phase("Checking installer requirements…");
            FomodFiles dependencies = new FomodFiles(stage.dir);
            if (dependencies.needsPluginList()) {
                dependencies.basePlugins(request(files.toString(), "base-plugins", "", 0));
            }
            if (!dependencies.complete()) {
                GameDocumentTree.granted(() -> {
                    GameDocumentTree game = GameFolder.open(app);
                    if (game != null) game.checkInstallerFiles(dependencies);
                    return null;
                });
                if (!dependencies.complete()) tree.checkInstallerFiles(mods, dependencies);
            }
            dependencies.save(stage.dir);
            result = new Change(stage.token, null);
            return result;
        } finally {
            if (external && result != null) {
                try { stage.reclaimOthers(); }
                catch (IOException e) { android.util.Log.w("nv-rs", "Old installer cleanup deferred", e); }
            }
            if (result == null || result.installer == null) stage.discard();
        }
    }

    private static Change publish(File files, ModStage stage, PlayerDataTree tree, Uri mods,
            String name, boolean overwrite, LauncherWork.Operation<?> op) throws IOException {
        String dest = GameImport.installFolder(name);
        if (!overwrite) {
            Files.delete(stage.archive); // A conflict needs only the extracted files and target ID.
            String conflict = tree.checkModConflict(mods, dest, stage);
            if (conflict != null) return new Change(stage.token, conflict);
        }
        op.phase("Saving mod to Player data…");
        GameVfs.invalidateMods(files); // Also covers partial publication failures.
        tree.publishMod(mods, stage, dest, overwrite);
        clearWarnings(files, tree, dest);
        return new Change(null, null);
    }

    private static void clearWarnings(File files, PlayerDataTree player, String folder) {
        String tree = player.treeUri().toString();
        DllWarnings warnings = DllWarnings.read(files, tree);
        if (warnings == null || warnings.get(folder) == null) return;
        warnings.replace(folder, new DllWarnings.Report());
        warnings.save(files, tree);
    }

    /** Called on the serial reader. Choices are private to the stage, not a profile mutation. */
    static String installerStep(File files, String token, String answers) throws IOException {
        System.loadLibrary("nv_android_settings");
        ModStage stage = ModStage.open(files.toPath(), token);
        return request(stage.dir.toString(), "step", answers, room(files));
    }

    private static long room(File files) { return Math.max(0, files.getUsableSpace() - (64L << 20)); }
}
