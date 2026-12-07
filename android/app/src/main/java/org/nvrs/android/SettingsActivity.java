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
import java.util.Objects;
import java.util.concurrent.CompletionException;

public final class SettingsActivity extends Page {
    @Override
    Tab activeTab() {
        return Tab.SETTINGS;
    }

    private Switch fps;
    private EditText limit;
    private Button save;
    private TextView status, workStatus;
    private Profile.Values loaded;
    private Uri displayTree;
    private boolean fpsEdited, limitEdited, syncingDisplay;
    private boolean resumed, refreshingDisplay, displayNeedsReload = true;
    private int displayRead;
    private static final int PICK_DRIVER = 8;
    private static final int PICK_GAME = 10;
    private static final int PICK_PLAYER_DATA = 11;
    private static final int BROWSE_PLAYER_DATA = 12;
    private static final int BROWSE_GAME = 13;
    static final String CHOOSE_PLAYER_DATA = "choosePlayerData";
    private final Handler importUpdates = new Handler(Looper.getMainLooper());
    private final Runnable updateImport = this::updateGameImport;
    private final Runnable workListener = this::refreshUi;
    private GameImportService.Job shownImportResult;
    private DriverStore drivers;
    private TextView currentGameFolder, gameFolderHint, importStatus, driverSummary, driverStatus;
    private ImportProgress importProgress;
    private Button chooseGame, openGame, importDriver, selectDriver, debugDriver, removeDriver;
    private TextView playerLocation, playerStatus;
    private Button choosePlayer, openPlayer;
    private boolean rejectedGamePicker;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        page("Settings");
        workStatus = statusLabel();
        gameSection();
        playerDataSection();
        displaySection(state);
        driverSection();
        if (state == null && getIntent().getBooleanExtra(CHOOSE_PLAYER_DATA, false)) pickPlayerData();
    }

    private void gameSection() {
        section("Game files");
        label("Choose your Fallout: New Vegas folder. Play imports it and applies changes automatically.");
        currentGameFolder = label("");
        currentGameFolder.setTextColor(AMBER);
        currentGameFolder.setPadding(0, dp(8), 0, dp(2));
        gameFolderHint = statusLabel();
        LinearLayout gameActions = buttonRow();
        chooseGame = rowButton(gameActions, "Choose folder", this::pickGame);
        chooseGame.setContentDescription("Choose game folder");
        openGame = rowButton(gameActions, "Open in Files", this::openGameFolder);
        openGame.setContentDescription("Open game folder in Files");
        importStatus = statusLabel();
        importStatus.setPadding(0, dp(8), 0, 0);
        importProgress = new ImportProgress();
    }

    private void playerDataSection() {
        section("Player data");
        label("Stores your saves, INIs, and mods. Changing folders does not move existing files.");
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
    }

    private void refreshPlayerData(PlayerData.Location location, boolean busy) {
        playerLocation.setText("Current location: " + location.label);
        choosePlayer.setEnabled(!busy);
        openPlayer.setVisibility(location.tree == null ? View.GONE : View.VISIBLE);
        openPlayer.setEnabled(!busy);
    }

    private void playerMessage(String message, boolean error) {
        playerStatus.setTextColor(error ? ERROR_INK : AMBER_DIM);
        showStatus(playerStatus, message);
    }

    private void driverMessage(String message, boolean error) {
        driverStatus.setTextColor(error ? ERROR_INK : AMBER_DIM);
        showStatus(driverStatus, message);
    }

    private static final String BUSY = "Another operation is in progress. Try again when it finishes.";

    private void pickPlayerData() {
        if (LauncherWork.active() != null) return;
        try {
            startActivityForResult(PlayerData.picker(PlayerData.location(this).tree), PICK_PLAYER_DATA);
        } catch (ActivityNotFoundException e) {
            playerMessage("No system folder picker available.", true);
        }
    }

    private void openPlayerData() {
        if (LauncherWork.active() != null) return;
        Uri tree = PlayerData.location(this).tree;
        if (tree != null && !FolderPicker.openInFiles(this, FolderPicker.rootDocument(tree), BROWSE_PLAYER_DATA))
            playerMessage("Open this location with your file manager.", true);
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

        displayTree = PlayerData.location(this).tree;
        loaded = Profile.cached(displayTree);
        fpsEdited = state != null && state.containsKey("fps");
        limitEdited = state != null && state.containsKey("limit");
        boolean initialFps = loaded != null && loaded.fps;
        String initialLimit = loaded == null ? "" : Long.toString(loaded.limit);
        syncDisplay(fpsEdited ? state.getBoolean("fps") : initialFps,
                limitEdited ? state.getString("limit", "") : initialLimit);
        updateDisplayControls();
    }

    private static void onTextChanged(EditText input, Runnable changed) {
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { changed.run(); }
            @Override public void afterTextChanged(Editable s) {}
        });
    }

    private void pickGame() {
        if (LauncherWork.active() != null) return;
        try {
            startActivityForResult(GameFolder.picker(this), PICK_GAME);
        } catch (ActivityNotFoundException e) {
            setGameStatus("No system folder picker available.", true);
        }
    }

    private void openGameFolder() {
        if (LauncherWork.active() != null) return;
        Uri tree = GameFolder.selected(this);
        if (!GameFolder.canRead(this, tree)) {
            refreshGameImport();
        } else if (!FolderPicker.openInFiles(this, FolderPicker.rootDocument(tree), BROWSE_GAME)) {
            setGameStatus("Open this location with your file manager.", true);
        }
    }

    private void refreshGameImport() {
        Uri selected = GameFolder.selected(this);
        boolean readable = GameFolder.canRead(this, selected);
        String installed = GameImport.currentFolder(getFilesDir());
        boolean synced = installed != null && selected != null && GameFolder.wasSynced(this, selected);
        String folder = selected == null || synced ? installed : GameFolder.label(this);
        currentGameFolder.setText("Current game folder: " + (folder == null ? "None" : folder));
        boolean idle = LauncherWork.active() == null;
        chooseGame.setEnabled(idle);
        openGame.setVisibility(readable ? View.VISIBLE : View.GONE);
        openGame.setEnabled(idle && readable);
        String hint = "";
        if (idle && selected != null) {
            if (!readable) {
                hint = installed == null ? "Folder access was lost. Use Choose folder to restore it."
                        : "Play uses the imported copy. Choose a folder again to apply updates.";
            } else if (!synced) {
                hint = "Ready to import when you tap Play.";
            }
        } else if (idle && installed != null) {
            hint = "Play uses the imported copy. Choose a folder to apply updates.";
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
        if (job == null || shownImportResult == job || job.future.isDone()) importProgress.show(null);
        if (job == null || shownImportResult == job) return;
        if (job.future.isDone()) {
            shownImportResult = job;
            if (!job.tree.equals(GameFolder.selected(this))) return;
            try {
                setGameStatus(job.future.join() ? "Game files are up to date."
                        : "Source folder unavailable. Play uses the imported copy.", false);
            } catch (CompletionException failure) {
                Throwable cause = failure.getCause() == null ? failure : failure.getCause();
                Log.w("nv-rs", "Game folder import failed", cause);
                setGameStatus("Import failed: "
                        + (cause.getMessage() == null ? cause.toString() : cause.getMessage()), true);
            }
            return;
        }
        chooseGame.setEnabled(false);
        openGame.setEnabled(false);
        showStatus(gameFolderHint, "");
        importProgress.show(job.progress);
        setGameStatus(GameImport.syncStatus(job.progress.totalBytes), false);
        importUpdates.postDelayed(updateImport, 200);
    }

    private void loadDisplay() {
        int read = ++displayRead;
        refreshingDisplay = true;
        updateDisplayControls();
        displayError(null);
        Profile.load(this, (values, error) -> {
            if (!resumed || read != displayRead) return;
            refreshingDisplay = false;
            if (LauncherWork.active() != null || (values != null && !Objects.equals(values.tree, displayTree))) {
                displayNeedsReload = true;
                refreshUi();
                return;
            }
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
            if (LauncherWork.active() != null) return;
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
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        displayNeedsReload = true;
        LauncherWork.addListener(workListener);
        refreshUi();
    }

    @Override
    protected void onPause() {
        resumed = false;
        LauncherWork.removeListener(workListener);
        importUpdates.removeCallbacks(updateImport);
        displayRead++;
        displayNeedsReload |= refreshingDisplay;
        refreshingDisplay = false;
        super.onPause();
    }

    private void refreshUi() {
        if (!resumed || isFinishing() || isDestroyed()) return;
        LauncherWork.Operation<?> active = LauncherWork.active();
        boolean busy = active != null;
        showStatus(workStatus, busy ? active.status : "");
        PlayerData.Location location = PlayerData.location(this);
        refreshPlayerData(location, busy);
        refreshGameImport();
        updateGameImport();

        LauncherWork.Operation<Void> player = PlayerData.CHOICES.take();
        if (player != null) player.future.whenComplete((unused, failure) -> {
            playerMessage(failure == null ? "Player data folder is ready." : LauncherWork.message(failure), failure != null);
            if (failure == null) displayNeedsReload = true;
        });
        LauncherWork.Operation<Void> game = GameFolder.CHOICES.take();
        if (game != null) game.future.whenComplete((unused, failure) ->
                setGameStatus(failure == null ? "" : LauncherWork.message(failure), failure != null));
        if (!busy && rejectedGamePicker) {
            rejectedGamePicker = false;
            setGameStatus(BUSY, true);
        }

        if (!Objects.equals(displayTree, location.tree)) {
            displayTree = location.tree;
            loaded = null;
            displayNeedsReload = true;
        }
        LauncherWork.Operation<Profile.Values> saved = Profile.SAVES.take();
        if (saved != null) saved.future.whenComplete((values, failure) -> {
            if (failure != null) displayError(LauncherWork.message(failure));
            else if (Objects.equals(displayTree, values.tree)) {
                fpsEdited = limitEdited = false;
                show(values);
                displayNeedsReload = false;
                Toast.makeText(this, "Display settings saved", Toast.LENGTH_SHORT).show();
            }
        });
        if (!busy && displayNeedsReload && !refreshingDisplay) {
            displayNeedsReload = false;
            loadDisplay();
        }
        updateDisplayControls();

        if (driverSummary != null) {
            refreshDrivers(busy);
            LauncherWork.Operation<String> driver = DriverStore.CHANGES.take();
            if (driver != null) driver.future.whenComplete((message, failure) ->
                    driverMessage(failure == null ? message : LauncherWork.message(failure), failure != null));
        }
    }

    private void refreshDrivers(boolean busy) {
        boolean hasSelection = false;
        if (!busy) {
            driverSummary.setText(drivers.summary());
            try {
                hasSelection = drivers.selected() != null;
            } catch (IOException ignored) {
                // Choose Stock to replace an unreadable selection.
            }
        }
        importDriver.setEnabled(!busy);
        selectDriver.setEnabled(!busy);
        debugDriver.setEnabled(!busy && hasSelection);
        removeDriver.setEnabled(!busy && hasSelection);
    }

    private void chooseDriver() {
        if (LauncherWork.active() != null) return;
        List<DriverStore.Package> packages = drivers.installed();
        String[] names = new String[packages.size() + 1];
        names[0] = "Stock (system Vulkan)";
        for (int i = 0; i < packages.size(); i++)
            names[i + 1] = packages.get(i).title();
        showChoices(this, "GPU driver for the next launch", names, (dialog, index) -> {
            if (drivers.selectAsync(index == 0 ? null : packages.get(index - 1)) == null) driverMessage(BUSY, true);
            refreshUi();
        });
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK) return;
        Uri uri = data == null ? null : data.getData();
        int flags = data == null ? 0 : data.getFlags();
        if (request == PICK_PLAYER_DATA) {
            if (PlayerData.choose(this, uri, flags) == null) playerMessage(BUSY, true);
        } else if (request == PICK_GAME) {
            rejectedGamePicker = GameFolder.chooseAsync(this, uri, flags) == null;
        } else if (request == PICK_DRIVER && driverSummary != null) {
            if (drivers.installAsync(uri) == null) driverMessage(BUSY, true);
        } else {
            return;
        }
        refreshUi();
    }

    private void editDebug() {
        if (LauncherWork.active() != null) return;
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
                    .setMessage("Comma-separated Turnip flags for this driver (blank = default).")
                    .setView(wrap).setNegativeButton("Cancel", null).setPositiveButton("Save", null));
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String value = flags.getText().toString().trim();
                if (!DriverStore.validDebug(value)) {
                    showStatus(dialogError, "Use comma-separated TU_DEBUG flags (or leave it blank)");
                } else if (drivers.debugAsync(driver, value) == null) {
                    showStatus(dialogError, BUSY);
                } else {
                    dialog.dismiss();
                    refreshUi();
                }
            });
        } catch (IOException e) {
            driverMessage(LauncherWork.message(e), true);
        }
    }

    private void removeDriver() {
        if (LauncherWork.active() != null) return;
        try {
            DriverStore.Package driver = drivers.selected();
            if (driver == null)
                return;
            showDialog(this, dialogBuilder(this, "Remove " + driver.name + "?")
                    .setMessage("The next launch uses stock Vulkan.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Remove", (dialog, which) -> {
                        if (drivers.removeAsync(driver) == null) driverMessage(BUSY, true);
                        refreshUi();
                    }));
        } catch (IOException e) {
            driverMessage(LauncherWork.message(e), true);
        }
    }

    private void save() {
        if (!save.isEnabled() || loaded == null || LauncherWork.active() != null) return;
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
        displayError(null);
        if (Profile.save(this, loaded.tree, changeFps, n == loaded.limit ? -1 : n) == null) displayError(BUSY);
        refreshUi();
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
        boolean editable = loaded != null && loaded.tree != null && LauncherWork.active() == null;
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
