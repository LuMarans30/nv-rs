package org.nvrs.android;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

/** A persisted grant to the selected Player data tree. */
final class PlayerData {
    private static final String CONFIG = "player-data.properties";
    private static final int ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final String TAG = "nv-rs";
    static final LauncherWork.Results<Void> CHOICES = new LauncherWork.Results<>();
    private static volatile String checkError;

    static String checkError() { return checkError; }
    static void clearCheckError() { checkError = null; }

    static Intent picker(Uri tree) {
        Uri initial = tree == null ? DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",
                "primary:Documents") : FolderPicker.rootDocument(tree);
        return FolderPicker.pick(initial, ACCESS | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
    }

    static final class Location {
        static final Location UNSET = new Location(null, "No folder selected");
        final Uri tree;
        final String label;
        Location(Uri tree, String label) { this.tree = tree; this.label = label; }
    }

    static Location location(Context context) {
        try { return load(context); }
        catch (IOException | RuntimeException e) {
            Log.w(TAG, "Could not read the player data location", e);
            return Location.UNSET;
        }
    }

    static PlayerDataTree open(Context context) throws IOException {
        Uri tree = load(context).tree;
        return tree == null ? null : new PlayerDataTree(context.getContentResolver(), tree);
    }

    static LauncherWork.Operation<Void> choose(Context context, Uri tree, int flags) {
        Context app = context.getApplicationContext();
        return CHOICES.keep(LauncherWork.start(LauncherWork.Kind.PLAYER_CHOOSE, "Checking the selected folder…", op -> {
            if (tree == null) throw new IOException("The picker did not return a folder.");
            if ((flags & ACCESS) != ACCESS) {
                throw new IOException("The picker did not grant read and write access. Choose a writable folder.");
            }
            try (ProfileSession ignored = ProfileSession.open(app.getFilesDir(), false)) {
                Uri old = load(app).tree;
                try {
                    app.getContentResolver().takePersistableUriPermission(tree, ACCESS);
                } catch (RuntimeException e) {
                    throw new IOException("Android could not keep access to this folder. Choose another writable folder.", e);
                }
                try {
                    PlayerDataTree shared = new PlayerDataTree(app.getContentResolver(), tree);
                    shared.checkWritable();
                    shared.ensureProfileDirectories();
                    save(app, new Location(tree, shared.label()));
                    if (!tree.equals(old)) release(app, old);
                } catch (SecurityException e) {
                    throw new IOException("Android lost access to the folder. Select it again.", e);
                } finally {
                    if (!tree.equals(location(app).tree)) release(app, tree);
                }
            }
            clearCheckError();
            Profile.clearCache();
            return null;
        }));
    }

    /** Check the saved tree on launcher startup independently of game preparation. */
    static LauncherWork.Operation<Void> ensureSelectedDirectories(Context context) {
        Context app = context.getApplicationContext();
        return LauncherWork.start(LauncherWork.Kind.PLAYER_CHECK, "Checking Player data folders…", op -> {
            clearCheckError();
            try {
                PlayerDataTree shared = open(app);
                if (shared != null) {
                    try (ProfileSession ignored = ProfileSession.open(app.getFilesDir(), false)) {
                        shared.ensureProfileDirectories();
                    }
                }
                return null;
            } catch (IOException | RuntimeException e) {
                checkError = e instanceof SecurityException ? "Android lost access to the folder. Select it again."
                        : LauncherWork.message(e);
                Log.w(TAG, "Player data check failed", e);
                throw e;
            }
        });
    }

    static PlayerDataTree prepareLocked(Context app) throws IOException {
        PlayerDataTree shared = open(app);
        if (shared == null) throw new IOException("Choose a player data folder first.");
        shared.checkWritable();
        shared.ensureProfileDirectories();
        return shared;
    }

    private static void release(Context context, Uri tree) {
        if (tree == null) return;
        try { GameFolder.releasePlayerGrant(context, tree); }
        catch (RuntimeException e) { Log.w(TAG, "Could not release the old player data grant", e); }
    }

    private static Path config(Context app) { return app.getFilesDir().toPath().resolve(CONFIG); }

    private static Location load(Context app) throws IOException {
        Properties data = new Properties();
        try (InputStream input = Files.newInputStream(config(app))) { data.load(input); }
        catch (NoSuchFileException ignored) { return Location.UNSET; }
        String tree = data.getProperty("tree");
        return tree == null ? Location.UNSET
                : new Location(Uri.parse(tree), data.getProperty("label", "Selected folder"));
    }

    private static void save(Context app, Location location) throws IOException {
        Properties data = new Properties();
        data.setProperty("tree", location.tree.toString());
        data.setProperty("label", location.label);
        Path path = config(app);
        Path temp = Files.createTempFile(path.getParent(), ".player-data-", ".tmp");
        try {
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(temp.toFile())) {
                data.store(out, "nv-rs player data folder");
                out.getFD().sync();
            }
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
    }
}
