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
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A persisted grant to the actual profile, plus one-time migration of older private files. */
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
        try { return Selection.load(context).location; }
        catch (IOException | RuntimeException e) {
            Log.w(TAG, "Could not read the player data location", e);
            return Location.UNSET;
        }
    }

    static boolean isDirect(Context context) throws IOException {
        return Selection.load(context).direct;
    }

    static PlayerDataTree open(Context context) throws IOException {
        Uri tree = Selection.load(context).location.tree;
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
                Selection old = Selection.load(app);
                PlayerDataTree shared = new PlayerDataTree(app.getContentResolver(), tree);
                shared.checkWritable();
                Path legacy = ProfileSession.workingFolder(app.getFilesDir());
                if (!old.direct) {
                    Map<String, String> hashes = tree.equals(old.location.tree) ? old.hashes : new HashMap<>();
                    PlayerDataMigration.copyPending(legacy, shared, hashes);
                }
                shared.makeDirectory(PlayerDataMigration.SAVES);
                Selection.save(app, new Location(tree, shared.label()));
                cleanup(legacy);
                if (!tree.equals(old.location.tree)) release(app, old.location.tree);
            } finally {
                if (!tree.equals(location(app).tree)) release(app, tree);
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
        Selection selection = Selection.load(app);
        Uri tree = selection.location.tree;
        if (tree == null) throw new IOException("Choose a player data folder first.");
        PlayerDataTree shared = new PlayerDataTree(app.getContentResolver(), tree);
        shared.checkWritable();
        Path legacy = ProfileSession.workingFolder(app.getFilesDir());
        if (!selection.direct) {
            PlayerDataMigration.copyPending(legacy, shared, selection.hashes);
            Selection.save(app, selection.location);
        }
        shared.makeDirectory(PlayerDataMigration.SAVES);
        cleanup(legacy);
        return shared;
    }

    private static void cleanup(Path legacy) {
        // If interrupted, the new marker prevents recopying stale files on the next launch.
        try { PlayerDataMigration.removeLegacyCopies(legacy); }
        catch (IOException e) { Log.w(TAG, "Could not remove retired private copies", e); }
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
        try { context.getContentResolver().releasePersistableUriPermission(tree, ACCESS); }
        catch (RuntimeException e) { Log.w(TAG, "Could not release the old player data grant", e); }
    }

    private static Path config(Context app) { return app.getFilesDir().toPath().resolve(CONFIG); }

    private static final class Selection {
        final Location location;
        final boolean direct;
        final Map<String, String> hashes;
        Selection(Location location, boolean direct, Map<String, String> hashes) {
            this.location = location;
            this.direct = direct;
            this.hashes = hashes;
        }

        static Selection load(Context app) throws IOException {
            Properties data = new Properties();
            try (InputStream input = Files.newInputStream(config(app))) { data.load(input); }
            catch (NoSuchFileException ignored) { /* No folder selected yet. */ }
            Map<String, String> hashes = new HashMap<>();
            for (String prop : data.stringPropertyNames()) {
                if (prop.startsWith("file.")) {
                    String key = prop.substring(5);
                    if (PlayerDataMigration.managed(key)) hashes.put(key, data.getProperty(prop));
                }
            }
            String tree = data.getProperty("tree");
            Location location = tree == null ? Location.UNSET
                    : new Location(Uri.parse(tree), data.getProperty("label", "Selected folder"));
            return new Selection(location, Boolean.parseBoolean(data.getProperty("direct")), hashes);
        }

        static void save(Context app, Location location) throws IOException {
            Properties data = new Properties();
            data.setProperty("tree", location.tree.toString());
            data.setProperty("label", location.label);
            data.setProperty("direct", "true");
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
}
