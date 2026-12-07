package org.nvrs.android;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

public final class MainActivity extends Page {
    private Button play;
    private TextView playHint, profileError;
    private ImportProgress importProgress;
    private boolean preparingPlay, launchRequested, resumed, recoveringGame;
    private boolean checkPlayerDataOnResume, checkingPlayerData;
    private String recoveryError, folderError;
    private int launchState;
    private final Handler syncUpdates = new Handler(Looper.getMainLooper());
    private final Runnable updateSync = this::refreshLaunchState;

    @Override
    Tab activeTab() {
        return Tab.HOME;
    }

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        page("nv-rs", true);
        play = primaryButton("PLAY", this::play);
        play.setEnabled(false);
        playHint = label("");
        playHint.setPadding(0, dp(8), 0, 0);
        playHint.setVisibility(View.GONE);
        importProgress = new ImportProgress();
        profileError = statusLabel();
        profileError.setTextColor(ERROR_INK);
        profileError.setPadding(0, dp(6), 0, 0);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        checkPlayerDataOnResume = !preparingPlay; // Play preparation already ensures the folders.
        recoveryError = null;
        refreshLaunchState();
    }

    @Override protected void onPause() {
        resumed = false;
        launchRequested = false; // Let a running sync finish, but require a new tap to launch.
        syncUpdates.removeCallbacks(updateSync);
        super.onPause();
    }

    private void play() {
        if (!resumed || !play.isEnabled() || preparingPlay || recoveringGame
                || checkPlayerDataOnResume || checkingPlayerData) return;
        if (GameImportService.activeJob() != null || ModStore.activeOperation() != null) {
            refreshLaunchState();
            return;
        }
        if (PlayerData.location(this).tree == null) {
            startActivity(new Intent(this, SettingsActivity.class).putExtra(SettingsActivity.CHOOSE_PLAYER_DATA, true));
        } else {
            preparingPlay = launchRequested = true;
            refreshLaunchState();
            PlayerData.prepare(this, this::afterPlayerDataPrepared);
        }
    }

    private boolean canContinuePlay() {
        return launchRequested && resumed && !isFinishing() && !isDestroyed();
    }

    private void endPlayPreparation() {
        preparingPlay = launchRequested = false;
        if (resumed && !isFinishing() && !isDestroyed()) refreshLaunchState();
    }

    private void afterPlayerDataPrepared(String error) {
        if (!canContinuePlay()) {
            endPlayPreparation();
            return;
        }
        if (error != null) {
            endPlayPreparation();
            showDialog(this, dialogBuilder(this, "Could not open player data")
                    .setMessage(error)
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Choose folder", (dialog, which) -> startActivity(
                            new Intent(this, SettingsActivity.class).putExtra(SettingsActivity.CHOOSE_PLAYER_DATA, true))));
            return;
        }

        folderError = null;
        Uri source = GameFolder.selected(this);
        if (!GameFolder.canRead(this, source)) {
            prepareMods(); // An existing installation can still be played without its source.
            return;
        }
        GameImportService.Job job = GameImportService.start(this, source);
        if (job == null) {
            endPlayPreparation();
            return;
        }
        refreshLaunchState();
        job.future.whenComplete((synced, failure) -> syncUpdates.post(() -> {
            if (failure == null && canContinuePlay()) prepareMods();
            else endPlayPreparation(); // refreshLaunchState surfaces the retained import error.
        }));
    }

    private void prepareMods() {
        ModStore.Operation op = GameImport.isInstalled(getFilesDir()) && GameImportService.activeJob() == null
                ? ModStore.start(this, "prepare", "", null) : null;
        if (op == null) {
            endPlayPreparation();
            return;
        }
        refreshLaunchState();
        op.future.whenComplete((profile, failure) -> syncUpdates.post(() -> {
            boolean continuePlay = canContinuePlay();
            endPlayPreparation();
            if (!continuePlay) return;
            if (failure == null) launchGame("mods".equals(profile));
            else showDialog(this, dialogBuilder(this, "Could not prepare game files")
                    .setMessage(ModManagerActivity.message(failure)).setPositiveButton("OK", null));
        }));
    }

    private void launchGame(boolean modded) {
        if (!recoveringGame && GameImportService.activeJob() == null && ModStore.activeOperation() == null
                && GameImport.isInstalled(getFilesDir()))
            startActivity(new Intent(this, GameActivity.class).putExtra(GameActivity.MODDED, modded));
    }

    private void recoverGame(File files) {
        play.setEnabled(false);
        playHint.setText("Restoring previous game files…");
        playHint.setVisibility(View.VISIBLE);
        profileError.setVisibility(View.GONE);
        if (recoveringGame) return;

        recoveringGame = true;
        CompletableFuture.runAsync(() -> {
            try {
                GameImport.recoverInterruptedSwap(files);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        }).whenComplete((unused, failure) -> runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            recoveringGame = false;
            if (failure != null) {
                Throwable cause = failure.getCause() == null ? failure : failure.getCause();
                recoveryError = "Could not restore the previous game files: " + cause.getMessage();
            }
            if (resumed) refreshLaunchState();
        }));
    }

    private void refreshLaunchState() {
        int state = ++launchState;
        syncUpdates.removeCallbacks(updateSync);
        GameImportService.Job sync = GameImportService.activeJob();
        importProgress.show(sync == null ? null : sync.progress);
        if (sync != null) {
            showBusy(GameImport.syncStatus(sync.progress.totalBytes));
            return;
        }

        ModStore.Operation modOp = ModStore.activeOperation();
        if (modOp != null) {
            showBusy(modOp.status);
            return;
        }

        File files = getFilesDir();
        if (recoveringGame || (recoveryError == null && GameImport.hasInterruptedSwap(files))) {
            recoverGame(files);
            return;
        }
        if (checkPlayerDataOnResume && !checkingPlayerData && !preparingPlay) {
            checkPlayerDataOnResume = false;
            checkingPlayerData = true;
            PlayerData.ensureSelectedDirectories(this, error -> {
                checkingPlayerData = false;
                folderError = error;
                if (resumed) refreshLaunchState();
            });
        }
        if (checkingPlayerData) {
            play.setEnabled(false);
            playHint.setText("Checking Player data folders…");
            playHint.setVisibility(View.VISIBLE);
            showProfileError(null);
            return;
        }
        Uri source = GameFolder.selected(this);
        boolean installed = GameImport.isInstalled(files);
        boolean readable = GameFolder.canRead(this, source);
        boolean hasGame = installed || readable;
        boolean hasPlayerData = PlayerData.location(this).tree != null;
        showStatus(playHint, preparingPlay ? "Opening player data folder…"
                : !hasGame ? "Choose a game folder in Settings to play."
                : !hasPlayerData ? "Choose a Player data folder in Settings." : "");
        play.setEnabled(!preparingPlay && recoveryError == null && hasGame && hasPlayerData);
        String importError = preparingPlay || (installed && !readable) ? null : gameSyncError(source);
        String problem = recoveryError != null ? recoveryError : importError != null ? importError : folderError;
        showProfileError(problem);
        if (problem == null && installed && hasPlayerData && !preparingPlay) {
            Profile.request(this, -1, -1, (values, error) -> {
                if (resumed && state == launchState) showProfileError(error);
            });
        }
    }

    private static String gameSyncError(Uri source) {
        GameImportService.Job last = GameImportService.lastJob();
        if (last == null || !last.tree.equals(source) || !last.future.isCompletedExceptionally()) return null;
        try {
            last.future.join();
            return null;
        } catch (CompletionException failure) {
            return "Could not sync game files: " + ModManagerActivity.message(failure);
        }
    }

    private void showProfileError(String error) {
        showStatus(profileError, error == null ? "" : error);
    }

    private void showBusy(String message) {
        play.setEnabled(false);
        if (!message.contentEquals(playHint.getText())) playHint.setText(message);
        playHint.setVisibility(View.VISIBLE);
        profileError.setVisibility(View.GONE);
        if (resumed) syncUpdates.postDelayed(updateSync, 200);
    }
}
