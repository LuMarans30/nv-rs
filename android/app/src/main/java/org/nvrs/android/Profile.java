package org.nvrs.android;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.util.Arrays;
import java.util.Objects;

/** Read or edit the actual game profile on a single IO thread, never SharedPreferences. */
final class Profile {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    static final LauncherWork.Results<Values> SAVES = new LauncherWork.Results<>();
    private static volatile Values cached;

    // Matches DISPLAY and PREFS in nv-android-settings. -1 leaves a key alone.
    static final int FPS = 0, LIMIT = 1, AO = 2, STRENGTH = 3, SHADOWS = 4,
            SKY = 5, CHARACTERS = 6, STEREO = 7, DEPTH = 8, CONVERGENCE = 9,
            WIDTH = 10, HEIGHT = 11, FILTER = 12, COUNT = 13;

    static final long[] FILTER_LEVELS = {0, 2, 4, 8, 15};

    static long[] unchanged() {
        long[] fields = new long[COUNT];
        Arrays.fill(fields, -1);
        return fields;
    }

    static Values cached(Uri tree) {
        Values values = cached;
        return values != null && Objects.equals(values.tree, tree) ? values : null;
    }

    static void clearCache() { cached = null; }

    /** Fills fields with effective values and returns replacement bytes only for an edit. */
    private static native byte[] update(byte[] input, boolean prefs, long[] fields) throws IOException;

    private static Values updateValues(PlayerDataTree tree, GameDocumentTree game, long[] changes)
            throws IOException {
        byte[] ini = tree == null ? null : tree.readIni(PlayerDataPaths.INI);
        if (ini == null && game != null) ini = game.readPresetIni(GameImport.DEFAULT_INI);
        if (ini == null) throw new IOException(
                "Select the game folder (including Fallout_default.ini) to configure this profile");
        // Play seeds FalloutPrefs.ini from high.ini with the device's safe first-run settings.
        // Never create a partial preferences file that bypasses that initialization.
        byte[] prefs = tree == null ? null : tree.readIni(PlayerDataPaths.PREFS);
        if (prefs == null && (changes[WIDTH] != -1 || changes[HEIGHT] != -1 || changes[FILTER] != -1))
            throw new IOException("Play once before changing resolution or texture filtering.");
        long[] fields = changes.clone();
        byte[] edited = update(ini, false, fields);
        byte[] editedPrefs = prefs == null ? null : update(prefs, true, fields);
        if (edited != null) tree.writeFile(PlayerDataPaths.INI, edited);
        if (editedPrefs != null) {
            try {
                tree.writeFile(PlayerDataPaths.PREFS, editedPrefs);
            } catch (IOException | RuntimeException e) {
                if (edited == null) throw e;
                throw new IOException("Fallout.ini was saved, but FalloutPrefs.ini could not be saved: "
                        + LauncherWork.message(e), e);
            }
        }
        return new Values(tree == null ? null : tree.treeUri(), fields);
    }

    interface Result { void done(Values values, String error); }
    static final class Values {
        final Uri tree;
        final long[] fields;
        Values(Uri tree, long[] fields) {
            this.tree = tree;
            this.fields = fields;
        }
    }

    static void load(Activity activity, Result result) {
        Context app = activity.getApplicationContext();
        LauncherWork.reader().execute(() -> {
            Values values = null;
            String error = null;
            try {
                System.loadLibrary("nv_android_settings");
                values = updateValues(PlayerData.open(app), GameFolder.open(app), unchanged());
                cached = values;
            } catch (IOException | RuntimeException | UnsatisfiedLinkError e) {
                error = LauncherWork.message(e);
            }
            Values answer = values;
            String message = error;
            MAIN.post(() -> {
                if (!activity.isFinishing() && !activity.isDestroyed()) result.done(answer, message);
            });
        });
    }

    static LauncherWork.Operation<Values> reset(Context context, Values current, int width, int height) {
        return write(context, current.tree, game -> {
            // Ask the normal INI reader for its defaults rather than duplicating them here.
            long[] defaults = unchanged();
            update(new byte[0], false, defaults);
            if (current.fields[WIDTH] != -1) {
                byte[] high = game == null ? null : game.readPresetIni("high.ini");
                if (high != null) update(high, true, defaults);
                defaults[WIDTH] = width;
                defaults[HEIGHT] = height;
                if (Arrays.binarySearch(FILTER_LEVELS, defaults[FILTER]) < 0) defaults[FILTER] = 0;
            }
            return defaults;
        });
    }

    static LauncherWork.Operation<Values> save(Context context, Uri expectedTree, long[] changes) {
        return write(context, expectedTree, game -> changes);
    }

    private interface Edits { long[] make(GameDocumentTree game) throws IOException; }

    private static LauncherWork.Operation<Values> write(Context context, Uri expectedTree, Edits edits) {
        Context app = context.getApplicationContext();
        return SAVES.keep(LauncherWork.start(LauncherWork.Kind.DISPLAY_SAVE, "Saving display settings…", op -> {
            System.loadLibrary("nv_android_settings");
            Values values;
            try (ProfileSession ignored = ProfileSession.open(app.getFilesDir(), false)) {
                PlayerDataTree tree = PlayerData.open(app);
                if (tree == null || !tree.treeUri().equals(expectedTree)) {
                    throw new IOException("The Player data folder changed. Reload the display settings and try again.");
                }
                GameDocumentTree game = GameFolder.open(app);
                long[] changes = edits.make(game);
                if (Arrays.stream(changes).anyMatch(value -> value != -1)) {
                    clearCache();
                    // Recover interrupted replacements before reading either INI as the edit baseline.
                    tree.checkWritable();
                    tree.ensureProfileDirectories();
                }
                values = updateValues(tree, game, changes);
            }
            cached = values;
            return values;
        }));
    }
}
