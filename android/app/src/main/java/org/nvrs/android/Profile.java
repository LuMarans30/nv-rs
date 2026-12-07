package org.nvrs.android;

import android.app.Activity;
import android.net.Uri;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Read or edit the actual game profile on a single IO thread, never SharedPreferences. */
final class Profile {
    private static final ExecutorService io = Executors.newSingleThreadExecutor();
    // Main-thread snapshot for the first frame; Fallout.ini is still the source of truth.
    private static Values cached;

    static Values cached(Uri tree) {
        return cached != null && Objects.equals(cached.tree, tree) ? cached : null;
    }

    private static native String update(String files, PlayerDataTree tree, int showFps, long limit) throws IOException;

    private static Values update(Activity activity, int fps, long limit) throws IOException {
        String path = activity.getFilesDir().getAbsolutePath();
        if (fps == -1 && limit == -1) return updateValues(path, PlayerData.open(activity), fps, limit);
        try (ProfileSession ignored = ProfileSession.open(activity.getFilesDir(), false)) {
            return updateValues(path, PlayerData.prepareLocked(activity), fps, limit);
        }
    }

    private static Values updateValues(String path, PlayerDataTree tree, int fps, long limit) throws IOException {
        return new Values(tree == null ? null : tree.treeUri(), update(path, tree, fps, limit));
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

    // -1 means leave that key alone. With both -1, the profile is read-only.
    static void request(Activity activity, int fps, long limit, Result result) {
        io.execute(() -> {
            Values values = null;
            String error = null;
            try {
                System.loadLibrary("nv_android_settings");
                values = update(activity, fps, limit);
            } catch (IOException | RuntimeException | UnsatisfiedLinkError e) {
                error = e.toString();
            }
            final Values answer = values;
            final String message = error;
            activity.runOnUiThread(() -> {
                if (answer != null) cached = answer;
                if (!activity.isFinishing() && !activity.isDestroyed()) result.done(answer, message);
            });
        });
    }
}
