package org.nvrs.android;

import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.*;

public final class SettingsActivity extends Page {
    private Switch fps;
    private EditText limit;
    private Button save;
    private TextView status;
    private Profile.Values loaded;
    private static final int EDIT_INI = 9;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        page("Settings");
        section("Display");
        fps = new Switch(this);
        fps.setText("Show frame rate");
        fps.setMinHeight(dp(48));
        styleSwitch(fps);
        fps.setPadding(0, dp(2), 0, dp(8));
        body.addView(fps);
        TextView caption = label("Gameplay frame limit (0 = uncapped)");
        caption.setPadding(0, dp(4), 0, dp(4));
        limit = new EditText(this);
        limit.setSingleLine(true);
        limit.setInputType(InputType.TYPE_CLASS_NUMBER);
        limit.setMinHeight(dp(48));
        styleInput(this, limit);
        limit.setId(android.view.View.generateViewId());
        caption.setLabelFor(limit.getId());
        body.addView(limit);
        save = primaryButton("Save settings", this::save);
        status = label("");
        status.setTextColor(ERROR_INK);
        status.setPadding(0, dp(6), 0, 0);
        status.setVisibility(View.GONE);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        loadDisplay(state);
        iniSection();
    }

    private void loadDisplay(Bundle state) {
        enable(false);
        displayError(null);
        Profile.request(this, -1, -1, (values, error) -> {
            if (error != null) {
                displayError(error);
                return;
            }
            show(values);
            if (state != null && state.containsKey("limit")) {
                fps.setChecked(state.getBoolean("fps"));
                limit.setText(state.getString("limit"));
            }
        });
    }

    private void iniSection() {
        section("Game INI files");
        for (IniFiles.Kind kind : IniFiles.Kind.values()) {
            Button file = button(kind.filename, () -> openIni(kind));
            file.setAllCaps(false);
        }
    }

    private void openIni(IniFiles.Kind kind) {
        Runnable open = () -> startActivityForResult(new Intent(this, IniEditorActivity.class)
                .putExtra("ini", kind.name()), EDIT_INI);
        if (loaded != null && (fps.isChecked() != loaded.fps
                || !limit.getText().toString().trim().equals(Long.toString(loaded.limit)))) {
            showDialog(this, dialogBuilder(this, "Discard unsaved display settings?")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Open INI", (dialog, which) -> open.run()));
        } else
            open.run();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == EDIT_INI) {
            loadDisplay(null);
        }
    }

    private void save() {
        long n;
        try {
            n = Long.parseLong(limit.getText().toString().trim());
        } catch (NumberFormatException ignored) {
            n = -1;
        }
        if (n < 0 || n > 0xffffffffL) {
            limit.setError("Enter a whole number from 0 to 4294967295");
            return;
        }
        int changeFps = fps.isChecked() == loaded.fps ? -1 : (fps.isChecked() ? 1 : 0);
        enable(false);
        displayError(null);
        Profile.request(this, changeFps, n == loaded.limit ? -1 : n, (values, error) -> {
            if (error != null) {
                displayError(error);
                enable(true);
                return;
            }
            show(values);
            Toast.makeText(this, "Display settings saved", Toast.LENGTH_SHORT).show();
        });
    }

    private void displayError(String error) {
        status.setText(error);
        status.setVisibility(error == null ? View.GONE : View.VISIBLE);
    }

    private void show(Profile.Values values) {
        loaded = values;
        fps.setChecked(values.fps);
        limit.setText(Long.toString(values.limit));
        enable(true);
    }

    private void enable(boolean on) {
        fps.setEnabled(on);
        limit.setEnabled(on);
        save.setEnabled(on);
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (loaded != null) {
            state.putBoolean("fps", fps.isChecked());
            state.putString("limit", limit.getText().toString());
        }
    }
}
