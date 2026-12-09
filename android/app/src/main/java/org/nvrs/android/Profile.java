package org.nvrs.android;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.util.Objects;

/** Read or edit the actual game profile on a single IO thread, never SharedPreferences. */
final class Profile {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    static final LauncherWork.Results<Values> SAVES = new LauncherWork.Results<>();
    // Snapshot for the first frame; Fallout.ini is still the source of truth.
    private static volatile Values cached;

    static Values cached(Uri tree) {
        Values values = cached;
        return values != null && Objects.equals(values.tree, tree) ? values : null;
    }

    static void clearCache() { cached = null; }

    private static native String update(String files, PlayerDataTree tree, GameDocumentTree game,
            int showFps, long limit) throws IOException;

    private static Values updateValues(String path, PlayerDataTree tree, GameDocumentTree game,
            int fps, long limit) throws IOException {
        return new Values(tree == null ? null : tree.treeUri(), update(path, tree, game, fps, limit));
    }

    interface Result { void done(Values values, String error); }
    static final class Values {
        final Uri tree;
        final boolean fps;
        final long limit;
        Values(Uri tree, String result) {
            this.tree = tree;
            String[] fields = result.split("\n", 2);
            fps = fields[0].equals("1");
            limit = Long.parseLong(fields[1]);
        }
    }

    static void load(Activity activity, Result result) {
        Context app = activity.getApplicationContext();
        LauncherWork.reader().execute(() -> {
            Values values = null;
            String error = null;
            try {
                System.loadLibrary("nv_android_settings");
                values = updateValues(app.getFilesDir().getAbsolutePath(),
                        PlayerData.open(app), GameFolder.open(app), -1, -1);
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

    // -1 leaves a key alone. Check the baseline's tree again under the profile lock.
    static LauncherWork.Operation<Values> save(Context context, Uri expectedTree, int fps, long limit) {
        Context app = context.getApplicationContext();
        return SAVES.keep(LauncherWork.start(LauncherWork.Kind.DISPLAY_SAVE, "Saving display settings…", op -> {
            System.loadLibrary("nv_android_settings");
            Values values;
            try (ProfileSession ignored = ProfileSession.open(app.getFilesDir(), false)) {
                PlayerDataTree tree = PlayerData.open(app);
                if (tree == null || !tree.treeUri().equals(expectedTree)) {
                    throw new IOException("The Player data folder changed. Reload the display settings and try again.");
                }
                if (fps != -1 || limit != -1) {
                    tree.checkWritable();
                    tree.ensureProfileDirectories();
                }
                values = updateValues(app.getFilesDir().getAbsolutePath(), tree,
                        GameFolder.open(app), fps, limit);
            }
            cached = values;
            return values;
        }));
    }
}
