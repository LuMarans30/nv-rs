package org.nvrs.android;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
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
    private static final int PICK_GAME = 10;
    private static final int PICK_PLAYER_DATA = 11;
    private static final int BROWSE_PLAYER_DATA = 12;
    static final String CHOOSE_PLAYER_DATA = "choosePlayerData";
    private static CompletableFuture<DriverStore.Package> importing;
    private final Handler importUpdates = new Handler(Looper.getMainLooper());
    private final Runnable updateImport = this::updateGameImport;
    private GameImportService.Job shownImportResult;
    private DriverStore drivers;
    private TextView currentGameFolder, importStatus, importAmount, driverSummary, driverStatus;
    private ProgressBar importProgress;
    private Button importGame, importDriver, selectDriver, debugDriver, removeDriver;

    private TextView playerLocation, playerStatus;
    private Button choosePlayer, openPlayer;
    private boolean playerBusy;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        page("Settings");
        gameSection();
        playerDataSection();
        displaySection(state);
        driverSection();
        if (state == null && getIntent().getBooleanExtra(CHOOSE_PLAYER_DATA, false)) pickPlayerData();
    }

    private void gameSection() {
        section("Game files");
        label("Select the Fallout: New Vegas installation folder. "
                + "nv-rs copies the game files into this app’s private storage.");
        currentGameFolder = label("");
        currentGameFolder.setTextColor(AMBER);
        currentGameFolder.setPadding(0, dp(8), 0, dp(2));
        importGame = button("Import game folder", this::pickGame);
        importStatus = statusLabel();
        importStatus.setPadding(0, dp(8), 0, 0);
        importProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        importProgress.setMax(1000);
        importProgress.setContentDescription("Game import progress");
        importProgress.setVisibility(View.GONE);
        styleTransferBar(this, importProgress);
        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(-1, dp(14));
        barParams.topMargin = dp(6);
        body.addView(importProgress, barParams);
        importAmount = transferText();
        importAmount.setVisibility(View.GONE);
        refreshGameImport();
        if (GameImportService.lastJob() == null && !GameImport.isInstalled(getFilesDir()))
            setGameStatus("No game folder imported yet.", false);
    }

    private void playerDataSection() {
        section("Player data");
        label("Saves, INIs, and mod files are stored here. If you change folders, your files stay in the old folder unless you move them.");
        playerLocation = label("");
        playerLocation.setTextColor(AMBER);
        choosePlayer = button("Choose player data folder", this::pickPlayerData);
        openPlayer = button("Open player data folder in Files", this::openPlayerData);
        playerStatus = statusLabel();
        refreshPlayerData();
    }

    private void refreshPlayerData() {
        PlayerData.Location location = PlayerData.location(this);
        playerLocation.setText("Current location: " + location.label);
        choosePlayer.setEnabled(!playerBusy);
        openPlayer.setVisibility(location.tree == null ? View.GONE : View.VISIBLE);
        openPlayer.setEnabled(!playerBusy);
    }

    private void playerMessage(String message, boolean error) {
        playerStatus.setTextColor(error ? ERROR_INK : AMBER_DIM);
        showStatus(playerStatus, message);
    }

    private void pickPlayerData() {
        try {
            startActivityForResult(PlayerData.picker(PlayerData.location(this).tree), PICK_PLAYER_DATA);
        } catch (ActivityNotFoundException e) {
            playerMessage("No system folder picker available.", true);
        }
    }

    private void openPlayerData() {
        Uri tree = PlayerData.location(this).tree;
        if (tree == null) return;
        Uri folder = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree,
                android.provider.DocumentsContract.getTreeDocumentId(tree));
        try {
            startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(folder,
                    android.provider.DocumentsContract.Document.MIME_TYPE_DIR)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (ActivityNotFoundException | SecurityException e) {
            // Some Android Files apps only expose the document picker, not a folder viewer.
            try {
                startActivityForResult(PlayerData.picker(tree), BROWSE_PLAYER_DATA);
            } catch (ActivityNotFoundException missing) {
                playerMessage("Open this location with your file manager.", true);
            }
        }
    }

    private void playerOperation(String message) {
        playerBusy = true;
        refreshPlayerData();
        playerMessage(message, false);
    }

    private void playerFinished(String success, String error) {
        playerBusy = false;
        refreshPlayerData();
        playerMessage(error == null ? success : error, error != null);
        if (error == null && (loaded == null || (fps.isChecked() == loaded.fps
                && limit.getText().toString().trim().equals(Long.toString(loaded.limit))))) {
            loadDisplay(null);
        }
    }

    private void displaySection(Bundle state) {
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
    }

    private void pickGame() {
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(pick, PICK_GAME);
        } catch (ActivityNotFoundException e) {
            setGameStatus("No system folder picker available.", true);
        }
    }

    private void refreshGameImport() {
        String folder = GameImport.currentFolder(getFilesDir());
        currentGameFolder.setText("Current game folder: " + (folder == null ? "None" : folder));
        importGame.setEnabled(GameImportService.activeJob() == null);
    }

    private void setGameStatus(String message, boolean error) {
        importStatus.setTextColor(error ? ERROR_INK : AMBER_DIM);
        showStatus(importStatus, message);
    }

    private void updateGameImport() {
        importUpdates.removeCallbacks(updateImport);
        GameImportService.Job job = GameImportService.lastJob();
        if (job == null || shownImportResult == job)
            return;
        if (job.future.isDone()) {
            shownImportResult = job;
            importProgress.setVisibility(View.GONE);
            importAmount.setVisibility(View.GONE);
            try {
                job.future.join();
                setGameStatus("Game files imported.", false);
            } catch (CompletionException failure) {
                Throwable cause = failure.getCause() == null ? failure : failure.getCause();
                Log.w("nv-rs", "Game folder import failed", cause);
                setGameStatus("Import failed: "
                        + (cause.getMessage() == null ? cause.toString() : cause.getMessage()), true);
            }
            refreshGameImport();
            return;
        }
        importGame.setEnabled(false);
        long total = job.progress.totalBytes;
        boolean checking = total == GameImport.Progress.CHECKING;
        importProgress.setIndeterminate(total < 0);
        importProgress.setVisibility(View.VISIBLE);
        importAmount.setVisibility(checking ? View.GONE : View.VISIBLE);
        if (checking) {
            setGameStatus("Checking game files and free space…", false);
        } else {
            setGameStatus("Copying game files… You can leave this screen.", false);
            long copied = job.progress.copiedBytes;
            if (total >= 0)
                importProgress.setProgress((int) Math.min(1000, copied * 1000.0 / total));
            String amount = GameImport.transfer(total, copied);
            if (!amount.contentEquals(importAmount.getText()))
                importAmount.setText(amount);
        }
        importUpdates.postDelayed(updateImport, 200);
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
        refreshPlayerData();
        refreshGameImport();
        updateGameImport();
        if (driverSummary != null)
            refreshDrivers();
    }

    @Override
    protected void onPause() {
        importUpdates.removeCallbacks(updateImport);
        super.onPause();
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
        if (request == PICK_PLAYER_DATA) {
            if (result == RESULT_OK && data != null && data.getData() != null) {
                playerOperation("Checking the selected folder…");
                PlayerData.choose(this, data.getData(), data.getFlags(),
                        error -> playerFinished("Player data folder is ready.", error));
            }
            return;
        }
        if (request == PICK_GAME) {
            if (result != RESULT_OK || GameImportService.activeJob() != null)
                return;
            Uri uri = data == null ? null : data.getData();
            if (uri == null) {
                setGameStatus("The picker did not return a folder.", true);
                return;
            }
            GameImportService.start(this, uri);
            updateGameImport();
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
