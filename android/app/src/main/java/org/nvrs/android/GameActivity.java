package org.nvrs.android;

import android.app.Dialog;
import android.app.NativeActivity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;

/** Runs in :game, not the launcher. Keep the driver and its files valid until the process exits. */
public final class GameActivity extends NativeActivity {
    static final String MODDED = "org.nvrs.android.MODDED";
    private static boolean prepared, gyroWanted;
    private static DriverStore.Guard driverInUse;
    private static ProfileSession profileInUse;
    private static PlayerDataTree playerData;
    private static GameDocumentTree gameFiles;
    private Dialog consoleDialog;
    private Dialog textDialog;
    private EditText gameText;
    private long textSession;
    private long textRevision;
    private boolean textMultiline;
    private boolean resumed;
    private SensorManager sensors;
    private Sensor gyro;
    private HandlerThread gyroThread;
    private GyroListener gyroListener;

    private static native void nativeGyroSample(long timestampNs, float x, float y, float z,
            float gx, float gy, float gz, int rotation);
    private static native void nativeGyroReset();
    private static native boolean nativeSubmitConsoleLine(String line);
    private static native void nativeCloseConsoleEditor();
    private static native String nativeSubmitGameText(long session, long revision, String text);

    /** Read by the native profile bridge once, before the game starts. */
    public PlayerDataTree playerData() { return playerData; }

    /** Read by the native game VFS bridge once, before the game starts. */
    public GameDocumentTree gameFiles() { return gameFiles; }

    @Override public void onCreate(Bundle state) {
        boolean modded = getIntent().getBooleanExtra(MODDED, false);
        if (!prepared) {
            try {
                android.system.Os.setenv("NV_RS_LAUNCH_LOG", LaunchLog.nativePath(this), true);
                LaunchLog.beginGame(this);
                LaunchLog.stage("opening profile");
                android.system.Os.setenv("NV_RS_PROFILE", modded ? "mods" : "game", true);
                TouchSettings touch = TouchStore.snapshot(getIntent());
                android.system.Os.setenv("NV_ANDROID_TOUCH_LAYOUT", touch.layout, true);
                android.system.Os.setenv("NV_ANDROID_TOUCH_OPACITY", Integer.toString(touch.opacity), true);
                String tuning = touch.horizontal + "," + touch.vertical + "," + touch.deadZone;
                android.system.Os.setenv("NV_ANDROID_TOUCH_TUNING", tuning, true);
                android.system.Os.setenv("NV_ANDROID_MENU_TAPS", touch.menuTaps ? "1" : "0", true);
                gyroWanted = touch.gyro.enabled;
                android.system.Os.setenv("NV_ANDROID_GYRO_TUNING", touch.gyro.tuning(), true);
                profileInUse = ProfileSession.open(getFilesDir(), true);
                LaunchLog.stage("opening game folder");
                gameFiles = GameFolder.open(this);
                if (gameFiles == null) throw new IOException("No game folder selected");
                LaunchLog.stage("opening player data");
                playerData = PlayerData.open(this);
                if (playerData == null) throw new IOException("No player data folder selected");
                // The launcher indexed both trees; take only the document IDs from its payload,
                // so an open stays restricted to the files the game was given.
                LaunchLog.stage("adopting the launcher's index");
                gameFiles.adoptSnapshot(GameVfs.readPacked(getFilesDir(), false));
                if (modded) playerData.adoptSnapshot(GameVfs.readPacked(getFilesDir(), true));
                LaunchLog.stage("launcher's index adopted");
                Context app = getApplicationContext();
                Handler main = new Handler(getMainLooper());
                playerData.gameWrites(() -> main.post(() -> Toast.makeText(app,
                        "Couldn't save player data. Check the Player data folder and free storage.",
                        Toast.LENGTH_LONG).show()));
            } catch (IOException | android.system.ErrnoException e) {
                LaunchLog.line("could not open the game's profile: " + e);
                throw new IllegalStateException("Could not open the game's profile", e);
            }
            LaunchLog.stage("preparing GPU driver");
            driverInUse = new DriverStore(this).prepareGame();
            LaunchLog.line("gpu driver: " + LaunchLog.driverSummary(this));
            prepared = true;
        }
        // NativeActivity opens the library for ANativeActivity_onCreate; register it with ART
        // as well so the dialog's Java native methods resolve in this activity's class loader.
        LaunchLog.stage("loading native library");
        System.loadLibrary("nv_android");
        LaunchLog.stage("creating native activity");
        super.onCreate(state);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        if (gyroWanted) {
            sensors = getSystemService(SensorManager.class);
            if (sensors != null) gyro = sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
            LaunchLog.line(gyro == null ? "gyro: no gyroscope" : "gyro: " + gyro.getName());
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (gyro != null) startGyro();
        LaunchLog.line("game resumed");
        showGameTextEditor();
        LaunchLog.line("audio: " + MediaOutput.describe(getSystemService(AudioManager.class)).replace('\n', ';'));
    }

    @Override protected void onPause() {
        resumed = false;
        stopGyro();
        LaunchLog.line("game paused");
        nativeCloseConsoleEditor();
        dismissConsoleEditor();
        if (textDialog != null) textDialog.hide(); // Keep the draft for this same prompt on resume.
        super.onPause();
    }

    @Override protected void onDestroy() {
        stopGyro();
        LaunchLog.line("game activity destroyed");
        dismissGameTextEditor();
        super.onDestroy();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        // The notification shade and editor dialogs can take focus without pausing us.
        if (gyroListener != null) gyroListener.setActive(focused && resumed);
    }

    private void startGyro() {
        gyroThread = new HandlerThread("Gyro aiming");
        gyroThread.start();
        gyroListener = new GyroListener(getWindowManager().getDefaultDisplay().getRotation());
        gyroListener.setActive(hasWindowFocus());
        Handler handler = new Handler(gyroThread.getLooper());
        if (!sensors.registerListener(gyroListener, gyro, SensorManager.SENSOR_DELAY_GAME, handler)) {
            stopGyro();
            LaunchLog.line("gyro: could not register listener");
            return;
        }
        // Optional: if unavailable the native code uses the original screen axes.
        Sensor gravity = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY);
        if (gravity != null) sensors.registerListener(gyroListener, gravity, SensorManager.SENSOR_DELAY_GAME, handler);
    }

    private void stopGyro() {
        if (gyroListener == null) return;
        gyroListener.setActive(false);
        sensors.unregisterListener(gyroListener);
        gyroThread.quit();
        gyroListener = null;
        gyroThread = null;
    }

    // One instance per resume. Serialize the reset with delivery so an in-flight
    // callback from an old registration cannot add motion after pause or focus loss.
    private static final class GyroListener implements SensorEventListener {
        private final int rotation;
        private boolean active;
        private float gx, gy, gz;
        private long gravityNs;

        GyroListener(int rotation) { this.rotation = rotation; }

        synchronized void setActive(boolean active) {
            this.active = active;
            gravityNs = 0;
            nativeGyroReset();
        }

        @Override public synchronized void onSensorChanged(SensorEvent event) {
            if (!active) return;
            float[] values = event.values;
            if (event.sensor.getType() == Sensor.TYPE_GRAVITY) {
                gx = values[0];
                gy = values[1];
                gz = values[2];
                gravityNs = event.timestamp;
                return;
            }
            boolean fresh = gravityNs != 0 && Math.abs(event.timestamp - gravityNs) < 250_000_000L;
            nativeGyroSample(event.timestamp, values[0], values[1], values[2],
                    fresh ? gx : 0, fresh ? gy : 0, fresh ? gz : 0, rotation);
        }

        @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    }

    // A separate window keeps the IME from resizing the NativeActivity surface.
    public void setConsoleEditor(boolean open, int maxLength) {
        if (!open) {
            dismissConsoleEditor();
            return;
        }
        if (!resumed || isFinishing() || isDestroyed() || textDialog != null) {
            nativeCloseConsoleEditor();
            return;
        }
        if (consoleDialog != null) return;

        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(Page.box(this, Color.argb(244, 16, 12, 5), Page.AMBER_DIM, 2));
        int padding = Page.dp(this, 10);
        row.setPadding(padding, padding, padding, padding);

        EditText command = new EditText(this);
        command.setSingleLine(true);
        command.setHint("Console command");
        command.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        command.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        Page.styleInput(this, command);
        row.addView(command, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        Button run = new Button(this);
        run.setText("Run");
        Page.styleButton(this, run, true);
        run.setMinimumHeight(Page.dp(this, 44));
        LinearLayout.LayoutParams runLp = new LinearLayout.LayoutParams(-2, -2);
        runLp.setMarginStart(Page.dp(this, 6));
        row.addView(run, runLp);

        Button close = new Button(this);
        close.setText("Close");
        Page.styleButton(this, close, false);
        close.setMinimumHeight(Page.dp(this, 44));
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(-2, -2);
        closeLp.setMarginStart(Page.dp(this, 6));
        row.addView(close, closeLp);

        dialog.setContentView(row);
        dialog.setCanceledOnTouchOutside(false);

        configureEditorWindow(dialog);
        run.setOnClickListener(v -> submitConsoleLine(command, maxLength));
        close.setOnClickListener(v -> dialog.dismiss());
        command.setOnEditorActionListener(submitOn(EditorInfo.IME_ACTION_GO,
                () -> submitConsoleLine(command, maxLength)));
        dialog.setOnDismissListener(ignored -> {
            if (consoleDialog == dialog) {
                consoleDialog = null;
                nativeCloseConsoleEditor();
            }
        });
        consoleDialog = dialog;
        showEditor(dialog, command);
    }

    /** Session zero closes the prompt; a new revision replaces the draft. */
    public void setGameTextEditor(long session, long revision, String title, String text,
            boolean multiline, String error) {
        if (session != textSession) dismissGameTextEditor();
        if (session == 0 || isFinishing() || isDestroyed()) return;
        boolean opening = textDialog == null;
        if (opening) {
            if (consoleDialog != null) {
                nativeCloseConsoleEditor();
                dismissConsoleEditor();
            }
            Dialog dialog = new Dialog(this);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setCancelable(false); // Back can hide the IME without abandoning the prompt.

            LinearLayout content = new LinearLayout(this);
            content.setOrientation(LinearLayout.VERTICAL);
            content.setBackground(Page.box(this, Color.argb(244, 16, 12, 5), Page.AMBER_DIM, 2));
            int padding = Page.dp(this, 10);
            content.setPadding(padding, padding, padding, padding);

            TextView label = new TextView(this);
            label.setText(title.isEmpty() ? "Enter text" : title);
            label.setTextColor(Page.AMBER_BRIGHT);
            label.setTypeface(Page.condensedTypeface(true));
            label.setTextSize(14f);
            label.setPadding(0, 0, 0, Page.dp(this, 6));
            label.setMaxLines(2);
            content.addView(label);

            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            content.addView(row);

            EditText field = new EditText(this);
            Page.styleInput(this, field);
            label.setLabelFor(View.generateViewId());
            field.setId(label.getLabelFor());
            row.addView(field, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1));

            Button done = new Button(this);
            done.setText(android.R.string.ok);
            Page.styleButton(this, done, true);
            done.setMinimumHeight(Page.dp(this, 44));
            LinearLayout.LayoutParams doneLp = new LinearLayout.LayoutParams(-2, -2);
            doneLp.setMarginStart(Page.dp(this, 8));
            done.setOnClickListener(v -> submitGameText(session, field));
            row.addView(done, doneLp);

            dialog.setContentView(content);
            configureEditorWindow(dialog);
            textSession = session;
            textDialog = dialog;
            gameText = field;
        }
        boolean modeChanged = opening || textMultiline != multiline;
        if (modeChanged) configureGameTextInput(session, gameText, multiline);
        if (textRevision != revision) {
            textRevision = revision;
            gameText.setText(text);
            if (multiline) gameText.setSelection(gameText.length());
            else gameText.selectAll();
            gameText.setError(null);
        }
        if (!error.isEmpty()) gameText.setError(error);
        if (opening) showGameTextEditor();
        else if (modeChanged && resumed) {
            getSystemService(InputMethodManager.class).restartInput(gameText);
        }
    }

    private void configureGameTextInput(long session, EditText field, boolean multiline) {
        textMultiline = multiline;
        field.setInputType(InputType.TYPE_CLASS_TEXT | (multiline
                ? InputType.TYPE_TEXT_FLAG_MULTI_LINE : InputType.TYPE_TEXT_FLAG_CAP_SENTENCES));
        field.setMaxLines(multiline ? 3 : 1);
        field.setImeOptions((multiline ? EditorInfo.IME_ACTION_NONE : EditorInfo.IME_ACTION_DONE)
                | EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN
                | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        field.setOnEditorActionListener(multiline ? null : submitOn(EditorInfo.IME_ACTION_DONE,
                () -> submitGameText(session, field)));
    }

    private void submitGameText(long session, EditText field) {
        if (!resumed || textSession != session) return;
        field.setError(nativeSubmitGameText(session, textRevision, field.getText().toString()));
    }

    private void showGameTextEditor() {
        if (textDialog != null && resumed && !isFinishing() && !isDestroyed()) {
            showEditor(textDialog, gameText);
        }
    }

    private void dismissGameTextEditor() {
        Dialog dialog = textDialog;
        textDialog = null;
        gameText = null;
        textSession = 0;
        textRevision = 0;
        if (dialog != null) dialog.dismiss();
    }

    private static TextView.OnEditorActionListener submitOn(int imeAction, Runnable submit) {
        return (view, action, event) -> {
            if (event != null && (event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    || event.getKeyCode() == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    submit.run();
                }
                return true;
            }
            if (action != imeAction) return false;
            submit.run();
            return true;
        };
    }

    private static void configureEditorWindow(Dialog dialog) {
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setGravity(Gravity.BOTTOM);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
    }

    private void showEditor(Dialog dialog, EditText field) {
        field.requestFocus();
        dialog.show();
        dialog.getWindow().setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT);
        field.post(() -> {
            if (resumed && (consoleDialog == dialog || textDialog == dialog)) {
                getSystemService(InputMethodManager.class).showSoftInput(field,
                        InputMethodManager.SHOW_IMPLICIT);
            }
        });
    }

    private void submitConsoleLine(EditText command, int maxLength) {
        String line = command.getText().toString();
        if (line.trim().isEmpty()) return;
        if (line.length() > maxLength || !line.chars().allMatch(c -> c >= ' ' && c <= '~')) {
            command.setError("Use one line of printable ASCII (up to " + maxLength + " characters).");
            return;
        }
        if (!nativeSubmitConsoleLine(line)) {
            command.setError("Console is busy or closing. Try again.");
            return;
        }
        command.setText("");
        // Leave the field open for the next command, but uncover the game's output.
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(command.getWindowToken(), 0);
    }

    private void dismissConsoleEditor() {
        Dialog dialog = consoleDialog;
        consoleDialog = null;
        if (dialog != null) dialog.dismiss();
    }
}
