package org.nvrs.android;

import android.app.Dialog;
import android.app.NativeActivity;
import android.content.Context;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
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
    private static boolean prepared;
    private static DriverStore.Guard driverInUse;
    private static ProfileSession profileInUse;
    private static PlayerDataTree playerData;
    private Dialog consoleDialog;
    private boolean resumed;

    private static native boolean nativeSubmitConsoleLine(String line);
    private static native void nativeCloseConsoleEditor();

    /** Read by the native profile bridge once, before the game starts. */
    public PlayerDataTree playerData() { return playerData; }

    @Override public void onCreate(Bundle state) {
        if (!prepared) {
            try {
                profileInUse = ProfileSession.open(getFilesDir(), true);
                playerData = PlayerData.open(this);
                if (playerData == null) throw new IOException("No player data folder selected");
                Context app = getApplicationContext();
                Handler main = new Handler(getMainLooper());
                playerData.gameWrites(() -> main.post(() -> Toast.makeText(app,
                        "Couldn't write player data. Check your selected folder before quitting.",
                        Toast.LENGTH_LONG).show()));
            } catch (IOException e) {
                throw new IllegalStateException("Could not open the game's profile", e);
            }
            driverInUse = new DriverStore(this).prepareGame();
            prepared = true;
        }
        // NativeActivity opens the library for ANativeActivity_onCreate; register it with ART
        // as well so the dialog's Java native methods resolve in this activity's class loader.
        System.loadLibrary("nv_android");
        super.onCreate(state);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        Log.i("nv-rs", MediaOutput.describe(getSystemService(AudioManager.class)).replace('\n', ';'));
    }

    @Override protected void onPause() {
        resumed = false;
        nativeCloseConsoleEditor();
        dismissConsoleEditor();
        super.onPause();
    }

    // A separate window keeps the IME from resizing the NativeActivity surface.
    public void setConsoleEditor(boolean open, int maxLength) {
        if (!open) {
            dismissConsoleEditor();
            return;
        }
        if (!resumed || isFinishing() || isDestroyed()) {
            nativeCloseConsoleEditor();
            return;
        }
        if (consoleDialog != null) return;

        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int padding = Math.round(8 * getResources().getDisplayMetrics().density);
        row.setPadding(padding, 0, padding, 0);
        EditText command = new EditText(this);
        command.setSingleLine(true);
        command.setHint("Console command");
        command.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        command.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        row.addView(command, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        Button run = new Button(this);
        run.setText("Run");
        row.addView(run);
        Button close = new Button(this);
        close.setText("Close");
        row.addView(close);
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
            if (resumed && consoleDialog == dialog) {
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
