package org.nvrs.android;

import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.*;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

public final class SettingsActivity extends Page {
    @Override
    Tab activeTab() {
        return Tab.SETTINGS;
    }

    private Switch fps;
    private EditText limit;
    private Button save;
    private TextView status;
    private Profile.Values loaded;
    private static final int PICK_DRIVER = 8;
    private static final int EDIT_INI = 9;
    private static CompletableFuture<DriverStore.Package> importing;
    private DriverStore drivers;
    private TextView driverSummary, driverStatus;
    private Button importDriver, selectDriver, debugDriver, removeDriver;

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
        driverSection();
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

    private void driverSection() {
        section("GPU driver");
        drivers = new DriverStore(this);
        String unavailable = drivers.unavailable();
        if (unavailable != null) {
            label("Stock (system Vulkan). " + unavailable);
            return;
        }
        driverSummary = label("");
        driverSummary.setTextColor(AMBER);
        driverSummary.setPadding(0, 0, 0, dp(4));
        selectDriver = button("Choose driver", this::chooseDriver);
        importDriver = button("Import Turnip ZIP", () -> {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES,
                            new String[] { "application/zip", "application/x-zip-compressed",
                                    "application/octet-stream" });
            try {
                startActivityForResult(pick, PICK_DRIVER);
            } catch (android.content.ActivityNotFoundException e) {
                driverStatus.setText("No system document picker available.");
            }
        });
        debugDriver = button("Set Turnip TU_DEBUG", this::editDebug);
        removeDriver = button("Remove selected package", this::removeDriver);
        driverStatus = label("");
        driverStatus.setTextColor(AMBER);
        driverStatus.setPadding(0, dp(8), 0, 0);
        driverStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        refreshDrivers();
        if (importing != null)
            watchImport(importing);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (driverSummary != null)
            refreshDrivers();
    }

    private void refreshDrivers() {
        driverSummary.setText(drivers.summary());
        boolean idle = importing == null;
        boolean hasSelection = false;
        try {
            hasSelection = drivers.selected() != null;
        } catch (IOException ignored) {
            /* Choose Stock to replace an unreadable selection. */ }
        importDriver.setEnabled(idle);
        selectDriver.setEnabled(idle);
        debugDriver.setEnabled(idle && hasSelection);
        removeDriver.setEnabled(idle && hasSelection);
    }

    private void chooseDriver() {
        List<DriverStore.Package> packages = drivers.installed();
        String[] names = new String[packages.size() + 1];
        names[0] = "Stock (system Vulkan)";
        for (int i = 0; i < packages.size(); i++)
            names[i + 1] = packages.get(i).title();
        showChoices(this, "GPU driver for the next launch", names, (dialog, index) -> {
            try {
                drivers.select(index == 0 ? null : packages.get(index - 1));
                driverStatus.setText("Driver selection saved.");
            } catch (IOException e) {
                driverStatus.setText(e.getMessage());
            }
            refreshDrivers();
        });
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == EDIT_INI) {
            loadDisplay(null);
            return;
        }
        if (request != PICK_DRIVER || result != RESULT_OK || data == null || data.getData() == null
                || driverSummary == null || importing != null)
            return;
        android.net.Uri uri = data.getData();
        DriverStore store = drivers;
        importing = CompletableFuture.supplyAsync(() -> {
            try {
                return store.install(uri);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        });
        watchImport(importing);
    }

    private void watchImport(CompletableFuture<DriverStore.Package> job) {
        driverStatus.setText("Checking driver package...");
        refreshDrivers();
        job.whenComplete((driver, error) -> runOnUiThread(() -> {
            if (isFinishing() || isDestroyed())
                return;
            if (importing == job)
                importing = null;
            if (importing != null)
                return;
            driverStatus.setText(error == null ? "Imported " + driver.title() + ". Use Choose driver to enable it."
                    : "Import failed: "
                            + (error.getCause() == null ? error.getMessage() : error.getCause().getMessage()));
            refreshDrivers();
        }));
    }

    private void editDebug() {
        try {
            DriverStore.Package driver = drivers.selected();
            if (driver == null)
                return;
            EditText flags = new EditText(this);
            flags.setSingleLine(true);
            flags.setHint("e.g. nolrz");
            styleInput(this, flags);
            flags.setText(drivers.debug(driver));
            LinearLayout wrap = new LinearLayout(this);
            wrap.setPadding(dp(20), dp(8), dp(20), dp(8));
            wrap.addView(flags, new LinearLayout.LayoutParams(-1, -2));
            AlertDialog dialog = showDialog(this, dialogBuilder(this, "TU_DEBUG for " + driver.name)
                    .setMessage("Comma-separated Turnip flags for this package only. Leave blank for defaults.")
                    .setView(wrap).setNegativeButton("Cancel", null).setPositiveButton("Save", null));
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                try {
                    drivers.debug(driver, flags.getText().toString().trim());
                    driverStatus.setText("Turnip flags saved for the next launch.");
                    dialog.dismiss();
                } catch (IOException e) {
                    flags.setError(e.getMessage());
                }
            });
        } catch (IOException e) {
            driverStatus.setText(e.getMessage());
        }
    }

    private void removeDriver() {
        try {
            DriverStore.Package driver = drivers.selected();
            if (driver == null)
                return;
            showDialog(this, dialogBuilder(this, "Remove " + driver.name + "?")
                    .setMessage("The next launch uses stock Vulkan.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Remove", (dialog, which) -> {
                        try {
                            drivers.remove(driver);
                            driverStatus.setText("Driver package removed.");
                        } catch (IOException e) {
                            driverStatus.setText(e.getMessage());
                        }
                        refreshDrivers();
                    }));
        } catch (IOException e) {
            driverStatus.setText(e.getMessage());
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
