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
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** SAF supplies bytes, not filesystem paths. Names are display metadata only. */
final class ModStore {
    private static volatile Listing lastListing;
    private static native String request(String files, String action, String argument, long room) throws IOException;

    static final class Listing {
        final Uri tree;
        final String rows;

        private Listing(Uri tree, String rows) {
            this.tree = tree;
            this.rows = rows;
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
                Listing listing = tree == null ? new Listing(null, "")
                        : new Listing(tree.treeUri(), tree.folderModsList());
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

    /** Called under Play's launcher slot and the profile lock, not as a second operation. */
    static String prepareForPlay(File files, PlayerDataTree tree, LauncherWork.Operation<String> op)
            throws IOException {
        GameImport.deleteTree(files.toPath().resolve(".mod-upload"));
        tree.syncMods(files);
        op.phase("Preparing game files…", null);
        System.loadLibrary("nv_android_settings");
        return request(files.toString(), "prepare", "", 0);
    }

    static LauncherWork.Operation<Void> start(Context context, String action, String key, Uri archive) {
        Context app = context.getApplicationContext();
        String status;
        switch (action) {
            case "install": status = "Copying mod archive…"; break;
            case "delete": status = "Deleting mod…"; break;
            case "reorder": status = "Saving mod order…"; break;
            default: status = "Saving mod settings…";
        }
        return LauncherWork.start(LauncherWork.Kind.MOD_CHANGE, status, op -> {
            File files = app.getFilesDir();
            try (ProfileSession ignored = ProfileSession.open(files, false)) {
                mutate(app, files, op, action, key, archive);
            } catch (SecurityException e) {
                throw lostAccess(e);
            }
            return null;
        });
    }

    private static void mutate(Context app, File files, LauncherWork.Operation<Void> op,
            String action, String key, Uri archive) throws IOException {
        switch (action) {
            case "install":
                if (archive == null) throw new IOException("The picker did not return an archive.");
                System.loadLibrary("nv_android_settings");
                install(app, files, archive, playerTree(app), op);
                break;
            case "enable":
            case "disable":
                playerTree(app).setFolderModEnabled(key, action.equals("enable"));
                break;
            case "reorder":
                playerTree(app).reorderFolderMods(key.isEmpty()
                        ? Collections.emptyList() : Arrays.asList(key.split("\n", -1)));
                break;
            case "delete":
                playerTree(app).deleteFolderMod(key);
                break;
            default:
                throw new IOException("Unknown mod action.");
        }
    }

    private static CompletionException lostAccess(SecurityException cause) {
        return new CompletionException(new IOException("Android lost access to Player data. Select the folder again.", cause));
    }

    private static PlayerDataTree playerTree(Context app) throws IOException {
        PlayerDataTree tree = PlayerData.open(app);
        if (tree == null) throw new IOException("Choose a Player data folder in Settings first.");
        return tree;
    }

    private static void install(Context app, File files, Uri uri, PlayerDataTree tree,
            LauncherWork.Operation<Void> op) throws IOException {
        Uri mods = tree.prepareModsFolder(); // Verify the destination and reclaim abandoned uploads first.
        String name = "Mod";
        try (Cursor cursor = app.getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) name = cursor.getString(0);
        }
        File stage = new File(files, ".mod-upload");
        GameImport.deleteTree(stage.toPath());
        Files.createDirectory(stage.toPath());
        File temp = new File(stage, ".mod-import.tmp");
        try {
            try (InputStream input = app.getContentResolver().openInputStream(uri);
                 OutputStream out = Files.newOutputStream(temp.toPath())) {
                if (input == null) throw new IOException("Could not open the selected archive.");
                long remaining = room(files);
                byte[] buffer = new byte[128 * 1024];
                for (int n; (n = input.read(buffer)) != -1;) {
                    if ((remaining -= n) < 0) throw new IOException("Not enough internal storage to import this archive.");
                    out.write(buffer, 0, n);
                }
            }
            op.phase("Extracting mod archive…", null);
            String displayName = request(stage.toString(), "install", name, room(files));
            Files.delete(temp.toPath()); // Free the archive's space before the SAF copy.
            op.phase("Saving mod to Player data…", null);
            tree.publishMod(mods, stage.toPath().resolve("extracted"), displayName);
        } finally { GameImport.deleteTree(stage.toPath()); }
    }

    private static long room(File files) { return Math.max(0, files.getUsableSpace() - (64L << 20)); }
}
