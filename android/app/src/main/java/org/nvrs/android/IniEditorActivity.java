package org.nvrs.android;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class IniEditorActivity extends Activity {
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final int ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private IniFiles.Kind kind;
    private IniFiles.Snapshot opened;
    private EditText editor;
    private Button save, external;
    private TextView status;
    private boolean busy;

    private static final class Draft {
        final IniFiles.Snapshot snapshot;
        final String text;

        Draft(IniFiles.Snapshot snapshot, String text) {
            this.snapshot = snapshot;
            this.text = text;
        }
    }

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        kind = IniFiles.Kind.valueOf(getIntent().getStringExtra("ini"));
        setTitle(kind.filename);
        Page.styleWindow(this);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        int pad = Page.dp(this, 16);
        page.setPadding(pad, pad, pad, pad);
        page.setFocusableInTouchMode(true);
        setContentView(Page.wrapPipBoyScreen(this, page));

        TextView title = new TextView(this);
        title.setText(kind.filename);
        title.setTextSize(22);
        title.setTextColor(Page.AMBER);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        Page.phosphorGlow(title, true);
        page.addView(title);
        status = new TextView(this);
        status.setText("Reading file...");
        status.setTextColor(Page.AMBER_DIM);
        status.setTextSize(13);
        status.setPadding(0, Page.dp(this, 2), 0, Page.dp(this, 8));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        Page.phosphorGlow(status, false);
        page.addView(status);
        editor = new EditText(this);
        editor.setContentDescription(kind.filename + " contents");
        editor.setGravity(android.view.Gravity.TOP | android.view.Gravity.START);
        editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        Page.styleInput(this, editor);
        editor.setTextSize(13);
        editor.setFilters(new InputFilter[] { new InputFilter.LengthFilter(IniFiles.MAX_BYTES) });
        page.addView(editor, new LinearLayout.LayoutParams(-1, 0, 1));
        external = new Button(this);
        external.setText("Open in external editor...");
        Page.styleButton(this, external, false);
        external.setOnClickListener(v -> openExternal());
        LinearLayout.LayoutParams extParams = new LinearLayout.LayoutParams(-1, -2);
        extParams.topMargin = Page.dp(this, 8);
        page.addView(external, extParams);
        Button close = new Button(this);
        close.setText("Back");
        Page.styleButton(this, close, false);
        close.setOnClickListener(v -> onBackPressed());
        save = new Button(this);
        save.setText("Save INI");
        Page.styleButton(this, save, true);
        save.setOnClickListener(v -> save());
        LinearLayout footer = new LinearLayout(this);
        LinearLayout.LayoutParams closeParams = new LinearLayout.LayoutParams(0, -2, 1);
        closeParams.rightMargin = Page.dp(this, 8);
        footer.addView(close, closeParams);
        footer.addView(save, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams footerParams = new LinearLayout.LayoutParams(-1, -2);
        footerParams.topMargin = Page.dp(this, 8);
        page.addView(footer, footerParams);
        page.requestFocus();
        updateControls();

        Object previous = getLastNonConfigurationInstance();
        if (previous instanceof Draft) {
            Draft draft = (Draft) previous;
            show(draft.snapshot, draft.text, "Quit the game before saving.");
        } else {
            IO.execute(() -> {
                try {
                    IniFiles.Snapshot snapshot = IniFiles.read(getFilesDir(), kind);
                    ui(() -> show(snapshot, snapshot.text, "Quit the game before saving."));
                } catch (IOException e) {
                    ui(() -> status.setText(e.getMessage()));
                }
            });
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        IniFiles.Snapshot current = opened;
        if (current != null && !busy && current.text.contentEquals(editor.getText())) {
            IO.execute(() -> {
                try {
                    IniFiles.Snapshot fresh = IniFiles.read(getFilesDir(), kind);
                    ui(() -> {
                        if (opened == current && !busy && current.text.contentEquals(editor.getText())
                                && !fresh.sameContent(current)) {
                            show(fresh, fresh.text, "Quit the game before saving.");
                        }
                    });
                } catch (IOException ignored) {
                }
            });
        }
    }

    private void updateControls() {
        boolean ready = opened != null && !busy;
        editor.setEnabled(ready);
        save.setEnabled(ready);
        external.setEnabled(ready);
    }

    private void show(IniFiles.Snapshot snapshot, String text, String message) {
        opened = snapshot;
        editor.setText(text);
        status.setText(message);
        updateControls();
    }

    private void openExternal() {
        if (opened == null || busy)
            return;
        if (!opened.text.contentEquals(editor.getText())) {
            Page.showDialog(this, Page.dialogBuilder(this, "Discard unsaved edits?")
                    .setMessage("External editors open the saved file on disk.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Open external", (dialog, which) -> {
                        editor.setText(opened.text);
                        launchSession();
                    }));
            return;
        }
        launchSession();
    }

    private void launchSession() {
        busy = true;
        updateControls();
        status.setText("Opening external editor...");
        IO.execute(() -> {
            try {
                IniFiles.ExternalSession session = IniFiles.ExternalSession.open(
                        getFilesDir(), getCacheDir(), kind);
                ui(() -> {
                    busy = false;
                    updateControls();
                    launchExternal(session);
                });
            } catch (IOException e) {
                ui(() -> endOperation(e.getMessage()));
            }
        });
    }

    private void launchExternal(IniFiles.ExternalSession session) {
        Uri uri = IniEditProvider.uri(this, session);
        Intent intent = new Intent(Intent.ACTION_EDIT).setDataAndType(uri, "text/plain");
        if (!canOpen(intent)) {
            intent.setAction(Intent.ACTION_VIEW);
            if (!canOpen(intent)) {
                status.setText("No external text editor found.");
                return;
            }
        }
        intent.setClipData(ClipData.newRawUri(session.kind.filename, uri));
        intent.addFlags(ACCESS);
        try {
            startActivity(Intent.createChooser(intent, "Open " + session.kind.filename));
            status.setText("Quit the game before saving.");
        } catch (ActivityNotFoundException | SecurityException e) {
            status.setText("Android could not open this INI in another app.");
        }
    }

    private boolean canOpen(Intent intent) {
        return !getPackageManager().queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY).isEmpty();
    }

    private void save() {
        IniFiles.Snapshot snapshot = opened;
        String edited = editor.getText().toString();
        busy = true;
        updateControls();
        status.setText("Saving...");
        IO.execute(() -> {
            try {
                IniFiles.Snapshot updated = IniFiles.save(getFilesDir(), snapshot, edited);
                ui(() -> {
                    busy = false;
                    show(updated, updated.text, "Saved. Changes apply on the next launch.");
                });
            } catch (IOException e) {
                ui(() -> endOperation(e.getMessage()));
            }
        });
    }

    private void endOperation(String message) {
        busy = false;
        status.setText(message);
        updateControls();
    }

    private void ui(Runnable callback) {
        runOnUiThread(() -> {
            if (!isFinishing() && !isDestroyed())
                callback.run();
        });
    }

    @Override
    public Object onRetainNonConfigurationInstance() {
        return opened == null || busy ? null : new Draft(opened, editor.getText().toString());
    }

    @Override
    public void onBackPressed() {
        if (busy)
            return;
        if (opened != null && !opened.text.contentEquals(editor.getText())) {
            Page.showDialog(this, Page.dialogBuilder(this, "Discard unsaved INI edits?")
                    .setNegativeButton("Keep editing", null)
                    .setPositiveButton("Discard", (dialog, which) -> finish()));
        } else
            finish();
    }
}
