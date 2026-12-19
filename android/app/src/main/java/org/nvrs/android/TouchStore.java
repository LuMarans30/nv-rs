package org.nvrs.android;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.UnaryOperator;

/** Launcher-only access to the selected folder's touch INI, never on the UI thread. */
final class TouchStore {
    private static final String LAYOUT = "org.nvrs.android.touch.v1";
    private static final String OPACITY = "org.nvrs.android.touchOpacity";
    private static final String MENU_TAPS = "org.nvrs.android.menuTaps";
    private static final String GYRO = "org.nvrs.android.gyro", GYRO_X = "gyroX", GYRO_Y = "gyroY";
    private static final String GYRO_MODE = "gyroMode", INVERT_X = "gyroInvertX", INVERT_Y = "gyroInvertY";
    private static final String HORIZONTAL = "swipeX", VERTICAL = "swipeY", DEAD = "moveDeadZone";

    // Play holds the session already. The editor and the game receive snapshots, not SAF handles.
    static TouchSettings readLocked(Context app, PlayerDataTree tree) throws IOException {
        byte[] file = tree.readTouchLayout();
        SharedPreferences old = app.getSharedPreferences("touch", Context.MODE_PRIVATE);
        if (old.getAll().isEmpty()) return file == null ? TouchSettings.DEFAULT : TouchSettings.decode(file);

        // Import a previous installation's device settings only once. An existing file always wins.
        TouchSettings settings;
        if (file != null) {
            settings = TouchSettings.decode(file);
        } else {
            settings = new TouchSettings(old.getString(LAYOUT, ""),
                    old.getInt(HORIZONTAL, TouchSettings.DEFAULT_GAIN), old.getInt(VERTICAL, TouchSettings.DEFAULT_GAIN),
                    old.getInt(DEAD, TouchSettings.DEFAULT_DEAD), old.getBoolean(MENU_TAPS, true),
                    TouchSettings.DEFAULT_OPACITY, TouchSettings.Gyro.DEFAULT);
            tree.writeTouchLayout(settings.encode());
        }
        old.edit().clear().apply();
        return settings;
    }

    private static PlayerDataTree selected(Context app, Uri expected) throws IOException {
        PlayerDataTree tree = PlayerData.open(app);
        if (tree == null || !tree.treeUri().equals(expected))
            throw new IOException("The Player data folder changed. Reopen touch settings and try again.");
        return tree;
    }

    static CompletableFuture<TouchSettings> load(Context context, Uri expected) {
        Context app = context.getApplicationContext();
        return CompletableFuture.supplyAsync(() -> {
            try (ProfileSession ignored = ProfileSession.open(app.getFilesDir(), false)) {
                return readLocked(app, selected(app, expected));
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        }, LauncherWork.reader());
    }

    static LauncherWork.Operation<TouchSettings> save(Context context, Uri expected, UnaryOperator<TouchSettings> edit) {
        Context app = context.getApplicationContext();
        return LauncherWork.start(LauncherWork.Kind.TOUCH_SAVE, "Saving touch controls…", op -> {
            try (ProfileSession ignored = ProfileSession.open(app.getFilesDir(), false)) {
                PlayerDataTree tree = selected(app, expected);
                TouchSettings settings = edit.apply(readLocked(app, tree));
                tree.writeTouchLayout(settings.encode());
                return settings;
            }
        });
    }

    static Intent attach(Intent intent, TouchSettings settings) {
        return intent.putExtra(LAYOUT, settings.layout).putExtra(MENU_TAPS, settings.menuTaps)
                .putExtra(HORIZONTAL, settings.horizontal).putExtra(VERTICAL, settings.vertical)
                .putExtra(DEAD, settings.deadZone).putExtra(OPACITY, settings.opacity)
                .putExtra(GYRO, settings.gyro.enabled).putExtra(GYRO_MODE, settings.gyro.mode)
                .putExtra(GYRO_X, settings.gyro.horizontal).putExtra(GYRO_Y, settings.gyro.vertical)
                .putExtra(INVERT_X, settings.gyro.invertX).putExtra(INVERT_Y, settings.gyro.invertY);
    }

    static TouchSettings snapshot(Intent intent) {
        String layout = intent.getStringExtra(LAYOUT);
        TouchSettings.Gyro gyro = new TouchSettings.Gyro(intent.getBooleanExtra(GYRO, false),
                intent.getIntExtra(GYRO_X, TouchSettings.Gyro.DEFAULT_X),
                intent.getIntExtra(GYRO_Y, TouchSettings.Gyro.DEFAULT_Y),
                intent.getIntExtra(GYRO_MODE, TouchSettings.Gyro.AIM),
                intent.getBooleanExtra(INVERT_X, false), intent.getBooleanExtra(INVERT_Y, false));
        return new TouchSettings(layout == null ? "" : layout,
                intent.getIntExtra(HORIZONTAL, TouchSettings.DEFAULT_GAIN),
                intent.getIntExtra(VERTICAL, TouchSettings.DEFAULT_GAIN),
                intent.getIntExtra(DEAD, TouchSettings.DEFAULT_DEAD), intent.getBooleanExtra(MENU_TAPS, true),
                intent.getIntExtra(OPACITY, TouchSettings.DEFAULT_OPACITY), gyro);
    }
}
