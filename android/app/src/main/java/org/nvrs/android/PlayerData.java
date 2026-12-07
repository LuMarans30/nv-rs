package org.nvrs.android;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A persisted grant to the selected Player data tree. */
final class PlayerData {
    private static final String CONFIG = "player-data.properties";
    private static final int ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final String TAG = "nv-rs";
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    interface Result { void done(String error); }
    private interface Operation { void run(Context context) throws IOException; }

    static Intent picker(Uri initial) {
        if (initial == null) initial = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",
                "primary:Documents");
        else initial = DocumentsContract.buildDocumentUriUsingTree(initial, DocumentsContract.getTreeDocumentId(initial));
        return new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial)
                .addFlags(ACCESS | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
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

    static void choose(Activity activity, Uri tree, int flags, Result result) {
        if ((flags & ACCESS) != ACCESS) {
            result.done("The picker did not grant read and write access. Choose a writable folder.");
            return;
        }
        try {
            activity.getContentResolver().takePersistableUriPermission(tree, ACCESS);
        } catch (RuntimeException e) {
            result.done("Android could not keep access to this folder. Choose another writable folder.");
            return;
        }
        request(activity, app -> {
            try (ProfileSession ignored = ProfileSession.open(app.getFilesDir(), false)) {
                Uri old = load(app).tree;
                PlayerDataTree shared = new PlayerDataTree(app.getContentResolver(), tree);
                shared.checkWritable();
                shared.ensureProfileDirectories();
                save(app, new Location(tree, shared.label()));
                if (!tree.equals(old)) release(app, old);
            } finally {
                if (!tree.equals(location(app).tree)) release(app, tree);
            }
        }, result);
    }

    /** Check the saved tree on launcher startup independently of game preparation. */
    static void ensureSelectedDirectories(Activity activity, Result result) {
        request(activity, app -> {
            PlayerDataTree shared = open(app);
            if (shared == null) return;
            try (ProfileSession ignored = ProfileSession.open(app.getFilesDir(), false)) {
                shared.ensureProfileDirectories();
            }
        }, result);
    }

    static void prepare(Activity activity, Result result) {
        request(activity, app -> {
            try (ProfileSession ignored = ProfileSession.open(app.getFilesDir(), false)) {
                prepareLocked(app);
            }
        }, result);
    }

    static PlayerDataTree prepareLocked(Context app) throws IOException {
        PlayerDataTree shared = open(app);
        if (shared == null) throw new IOException("Choose a player data folder first.");
        shared.checkWritable();
        shared.ensureProfileDirectories();
        return shared;
    }

    private static void request(Activity activity, Operation operation, Result result) {
        Context app = activity.getApplicationContext();
        IO.execute(() -> {
            String error = null;
            try { operation.run(app); }
            catch (IOException | RuntimeException e) {
                error = e instanceof SecurityException ? "Android lost access to the folder. Select it again."
                        : e.getMessage() == null ? "The selected folder is unavailable." : e.getMessage();
                Log.w(TAG, "Player data operation failed", e);
            }
            String answer = error;
            MAIN.post(() -> {
                if (!activity.isFinishing() && !activity.isDestroyed()) result.done(answer);
            });
        });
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
