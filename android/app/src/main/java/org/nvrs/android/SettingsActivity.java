package org.nvrs.android;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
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
    private boolean fpsEdited, limitEdited, syncingDisplay;
    private boolean refreshingDisplay, savingDisplay;
    private int displayRead;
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
    private TextView currentGameFolder, gameFolderHint, importStatus, importAmount, driverSummary, driverStatus;
    private ProgressBar importProgress;
    private Button chooseGame, syncGame, importDriver, selectDriver, debugDriver, removeDriver;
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
        label("Choose your Fallout: New Vegas installation folder once. "
                + "Use Sync folder to import it and apply later changes.");
        currentGameFolder = label("");
        currentGameFolder.setTextColor(AMBER);
        currentGameFolder.setPadding(0, dp(8), 0, dp(2));
        gameFolderHint = statusLabel();
        LinearLayout gameActions = buttonRow();
        chooseGame = rowButton(gameActions, "Choose folder", this::pickGame);
        chooseGame.setContentDescription("Choose game folder");
        syncGame = rowButton(gameActions, "Sync folder", this::syncGame);
        syncGame.setContentDescription("Sync game folder");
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
    }

    private void playerDataSection() {
        section("Player data");
        label("Saves, INIs, and mod files are stored here. If you change folders, your files stay in the old folder unless you move them.");
        playerLocation = label("");
        playerLocation.setTextColor(AMBER);
        playerLocation.setPadding(0, dp(8), 0, dp(2));
        LinearLayout playerActions = buttonRow();
        choosePlayer = rowButton(playerActions, "Choose folder", this::pickPlayerData);
        choosePlayer.setContentDescription("Choose player data folder");
        openPlayer = rowButton(playerActions, "Open in Files", this::openPlayerData);
        openPlayer.setContentDescription("Open player data folder");
        playerStatus = statusLabel();
        playerStatus.setPadding(0, dp(8), 0, 0);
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

    private void driverMessage(String message, boolean error) {
        driverStatus.setTextColor(error ? ERROR_INK : AMBER_DIM);
        showStatus(driverStatus, message);
    }

    private static String errorMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isEmpty() ? error.toString() : message;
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
        updateDisplayControls();
        playerMessage(message, false);
    }

    private void playerFinished(String success, String error) {
        playerBusy = false;
        refreshPlayerData();
        playerMessage(error == null ? success : error, error != null);
        if (error == null) loaded = null;
        loadDisplay();
    }

    private void displaySection(Bundle state) {
        section("Display");
        fps = new Switch(this);
        fps.setText("Show frame rate");
        fps.setMinHeight(dp(48));
        fps.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        styleSwitch(this, fps);
        fps.setOnCheckedChangeListener((view, checked) -> {
            if (!syncingDisplay) fpsEdited = true;
        });
        body.addView(fps);

        LinearLayout limitRow = new LinearLayout(this);
        limitRow.setOrientation(LinearLayout.HORIZONTAL);
        limitRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(-1, -2);
        rowParams.topMargin = dp(4);
        rowParams.bottomMargin = dp(4);
        body.addView(limitRow, rowParams);

        LinearLayout captions = new LinearLayout(this);
        captions.setOrientation(LinearLayout.VERTICAL);
        captions.setPaddingRelative(0, 0, dp(12), 0);
        limitRow.addView(captions, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView caption = new TextView(this);
        caption.setText("Gameplay frame limit");
        caption.setTextColor(AMBER);
        caption.setTypeface(Typeface.MONOSPACE);
        caption.setTextSize(14);
        captions.addView(caption);

        TextView hint = new TextView(this);
        hint.setText("0 = uncapped");
        hint.setTextColor(AMBER_DIM);
        hint.setTextSize(12);
        hint.setPadding(0, dp(2), 0, 0);
        captions.addView(hint);

        limit = new EditText(this);
        limit.setSingleLine(true);
        limit.setInputType(InputType.TYPE_CLASS_NUMBER);
        limit.setImeOptions(EditorInfo.IME_ACTION_DONE);
        limit.setGravity(Gravity.CENTER);
        limit.setMinHeight(dp(48));
        limit.setTextSize(14);
        styleInput(this, limit);
        limit.setPadding(dp(6), dp(10), dp(6), dp(10));
        limit.setId(View.generateViewId());
        caption.setLabelFor(limit.getId());
        limit.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            InputMethodManager keyboard = getSystemService(InputMethodManager.class);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(view.getWindowToken(), 0);
            view.clearFocus();
            return true;
        });
        limitRow.addView(limit, new LinearLayout.LayoutParams(dp(96), -2));

        save = primaryButton("Apply display", this::save);
        status = statusLabel();
        status.setTextColor(ERROR_INK);
        status.setPadding(0, dp(8), 0, 0);
        onTextChanged(limit, () -> {
            if (!syncingDisplay) {
                limitEdited = true;
                displayError(null);
            }
        });

        loaded = Profile.cached(PlayerData.location(this).tree);
        fpsEdited = state != null && state.containsKey("fps");
        limitEdited = state != null && state.containsKey("limit");
        boolean initialFps = loaded != null && loaded.fps;
        String initialLimit = loaded == null ? "" : Long.toString(loaded.limit);
        syncDisplay(fpsEdited ? state.getBoolean("fps") : initialFps,
                limitEdited ? state.getString("limit", "") : initialLimit);
        loadDisplay();
    }

    private static void onTextChanged(EditText input, Runnable changed) {
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { changed.run(); }
            @Override public void afterTextChanged(Editable s) {}
        });
    }

    private void pickGame() {
        try {
            startActivityForResult(GameFolder.picker(this), PICK_GAME);
        } catch (ActivityNotFoundException e) {
            setGameStatus("No system folder picker available.", true);
        }
    }

    private void syncGame() {
        Uri tree = GameFolder.selected(this);
        if (!GameFolder.canRead(this, tree)) {
            setGameStatus("Use Choose folder to give nv-rs access to the game folder.", true);
            refreshGameImport();
            return;
        }
        GameImportService.start(this, tree);
        updateGameImport();
    }

    private void refreshGameImport() {
        Uri selected = GameFolder.selected(this);
        boolean readable = GameFolder.canRead(this, selected);
        String installed = GameImport.currentFolder(getFilesDir());
        boolean synced = installed != null && selected != null && GameFolder.wasSynced(this, selected);
        String folder = selected == null || synced ? installed : GameFolder.label(this);
        currentGameFolder.setText("Current game folder: " + (folder == null ? "None" : folder));
        boolean idle = GameImportService.activeJob() == null;
        chooseGame.setEnabled(idle);
        syncGame.setEnabled(idle && readable);
        String hint = "";
        if (idle && selected != null) {
            if (!readable) {
                hint = "Folder access was lost. Use Choose folder to restore it.";
            } else if (!synced) {
                hint = "Folder not synced yet. Tap Sync folder to apply it.";
            }
        } else if (idle && installed != null) {
            hint = "Use Choose folder once to enable syncing.";
        }
        showStatus(gameFolderHint, hint);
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
            refreshGameImport();
            if (!job.tree.equals(GameFolder.selected(this))) return;
            try {
                job.future.join();
                setGameStatus("Game files are up to date.", false);
            } catch (CompletionException failure) {
                Throwable cause = failure.getCause() == null ? failure : failure.getCause();
                Log.w("nv-rs", "Game folder import failed", cause);
                setGameStatus("Import failed: "
                        + (cause.getMessage() == null ? cause.toString() : cause.getMessage()), true);
            }
            return;
        }
        chooseGame.setEnabled(false);
        syncGame.setEnabled(false);
        showStatus(gameFolderHint, "");
        long total = job.progress.totalBytes;
        boolean checking = total == GameImport.Progress.CHECKING;
        importProgress.setIndeterminate(total <= 0);
        importProgress.setVisibility(View.VISIBLE);
        importAmount.setVisibility(checking || total == 0 ? View.GONE : View.VISIBLE);
        setGameStatus(GameImport.syncStatus(total), false);
        if (!checking && total != 0) {
            long copied = job.progress.copiedBytes;
            if (total > 0)
                importProgress.setProgress((int) Math.min(1000, copied * 1000.0 / total));
            String amount = GameImport.transfer(total, copied);
            if (!amount.contentEquals(importAmount.getText()))
                importAmount.setText(amount);
        }
        importUpdates.postDelayed(updateImport, 200);
    }

    private void loadDisplay() {
        int read = ++displayRead;
        refreshingDisplay = true;
        updateDisplayControls();
        displayError(null);
        Profile.request(this, -1, -1, (values, error) -> {
            if (read != displayRead || playerBusy) return;
            refreshingDisplay = false;
            if (error == null) {
                show(values);
            } else {
                loaded = null;
                displayError(error);
            }
            updateDisplayControls();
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
        LinearLayout driverPrimary = buttonRow();
        selectDriver = rowButton(driverPrimary, "Choose driver", this::chooseDriver);
        importDriver = rowButton(driverPrimary, "Import ZIP", () -> {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES,
                            new String[] { "application/zip", "application/x-zip-compressed",
                                    "application/octet-stream" });
            try {
                startActivityForResult(pick, PICK_DRIVER);
            } catch (ActivityNotFoundException e) {
                driverMessage("No system document picker available.", true);
            }
        });
        importDriver.setContentDescription("Import Turnip ZIP");
        LinearLayout driverActions = buttonRow();
        debugDriver = rowButton(driverActions, "TU_DEBUG", this::editDebug);
        debugDriver.setContentDescription("Set Turnip TU_DEBUG");
        removeDriver = rowButton(driverActions, "Remove", this::removeDriver);
        removeDriver.setContentDescription("Remove selected driver package");
        driverStatus = statusLabel();
        driverStatus.setPadding(0, dp(8), 0, 0);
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
                driverMessage("Driver selection saved.", false);
            } catch (IOException e) {
                driverMessage(errorMessage(e), true);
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
            try {
                GameFolder.choose(this, uri, data.getFlags());
                setGameStatus("", false);
            } catch (IOException e) {
                setGameStatus(errorMessage(e), true);
            }
            refreshGameImport();
            return;
        }
        if (request != PICK_DRIVER || result != RESULT_OK || data == null || data.getData() == null
                || driverSummary == null || importing != null)
            return;
        Uri uri = data.getData();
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
        driverMessage("Checking driver package...", false);
        refreshDrivers();
        job.whenComplete((driver, error) -> runOnUiThread(() -> {
            if (isFinishing() || isDestroyed())
                return;
            if (importing == job)
                importing = null;
            if (importing != null)
                return;
            if (error == null) {
                driverMessage("Imported " + driver.title() + ". Use Choose driver to enable it.", false);
            } else {
                Throwable cause = error.getCause() == null ? error : error.getCause();
                driverMessage("Import failed: " + errorMessage(cause), true);
            }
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
            TextView dialogError = new TextView(this);
            dialogError.setTextColor(ERROR_INK);
            dialogError.setTextSize(12);
            dialogError.setPadding(0, dp(6), 0, 0);
            dialogError.setVisibility(View.GONE);
            dialogError.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            onTextChanged(flags, () -> showStatus(dialogError, ""));
            LinearLayout wrap = new LinearLayout(this);
            wrap.setOrientation(LinearLayout.VERTICAL);
            wrap.setPadding(dp(20), dp(8), dp(20), dp(8));
            wrap.addView(flags, new LinearLayout.LayoutParams(-1, -2));
            wrap.addView(dialogError, new LinearLayout.LayoutParams(-1, -2));
            AlertDialog dialog = showDialog(this, dialogBuilder(this, "TU_DEBUG for " + driver.name)
                    .setMessage("Comma-separated Turnip flags for this package only. Leave blank for defaults.")
                    .setView(wrap).setNegativeButton("Cancel", null).setPositiveButton("Save", null));
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                try {
                    drivers.debug(driver, flags.getText().toString().trim());
                    driverMessage("Turnip flags saved for the next launch.", false);
                    dialog.dismiss();
                } catch (IOException e) {
                    showStatus(dialogError, errorMessage(e));
                }
            });
        } catch (IOException e) {
            driverMessage(errorMessage(e), true);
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
                            driverMessage("Driver package removed.", false);
                        } catch (IOException e) {
                            driverMessage(errorMessage(e), true);
                        }
                        refreshDrivers();
                    }));
        } catch (IOException e) {
            driverMessage(errorMessage(e), true);
        }
    }

    private void save() {
        if (!save.isEnabled() || loaded == null) return;
        long n;
        try {
            n = Long.parseLong(limit.getText().toString().trim());
        } catch (NumberFormatException ignored) {
            n = -1;
        }
        if (n < 0 || n > 0xffffffffL) {
            displayError("Enter a whole number from 0 to 4294967295.");
            limit.requestFocus();
            return;
        }
        int changeFps = fps.isChecked() == loaded.fps ? -1 : (fps.isChecked() ? 1 : 0);
        savingDisplay = true;
        updateDisplayControls();
        displayError(null);
        Profile.request(this, changeFps, n == loaded.limit ? -1 : n, (values, error) -> {
            savingDisplay = false;
            if (error != null) {
                displayError(error);
            } else {
                fpsEdited = limitEdited = false;
                show(values);
                Toast.makeText(this, "Display settings saved", Toast.LENGTH_SHORT).show();
            }
            updateDisplayControls();
        });
    }

    private void displayError(String error) {
        showStatus(status, error == null ? "" : error);
    }

    private void show(Profile.Values values) {
        loaded = values;
        syncDisplay(fpsEdited ? fps.isChecked() : values.fps,
                limitEdited ? limit.getText().toString() : Long.toString(values.limit));
    }

    private void syncDisplay(boolean checked, String limitText) {
        syncingDisplay = true;
        if (fps.isChecked() != checked) {
            fps.setChecked(checked);
            fps.jumpDrawablesToCurrentState();
        }
        if (!limitText.contentEquals(limit.getText())) limit.setText(limitText);
        syncingDisplay = false;
    }

    private void updateDisplayControls() {
        boolean editable = loaded != null && !playerBusy && !savingDisplay;
        fps.setEnabled(editable);
        limit.setEnabled(editable);
        // Cached settings are safe to show immediately, but don't save against a stale baseline.
        save.setEnabled(editable && !refreshingDisplay);
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (fpsEdited) state.putBoolean("fps", fps.isChecked());
        if (limitEdited) state.putString("limit", limit.getText().toString());
    }
}
