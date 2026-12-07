package org.nvrs.android;

import android.content.Intent;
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
    private boolean profileReady, preparingPlay, resumed, recoveringGame;
    private boolean checkPlayerDataOnResume, checkingPlayerData;
    private String recoveryError, preparingHint, folderError;
    private boolean wasSyncing;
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
        profileError = label("");
        profileError.setTextColor(ERROR_INK);
        profileError.setPadding(0, dp(6), 0, 0);
        profileError.setVisibility(View.GONE);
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
        syncUpdates.removeCallbacks(updateSync);
        super.onPause();
    }

    private void beginPreparingPlay() {
        preparingPlay = true;
        play.setEnabled(false);
        preparingHint = "Opening player data folder…";
        playHint.setText(preparingHint);
        playHint.setVisibility(View.VISIBLE);
    }

    private void play() {
        if (preparingPlay || recoveringGame || checkPlayerDataOnResume || checkingPlayerData) return;
        if (GameImportService.activeJob() != null || ModStore.activeOperation() != null) {
            refreshLaunchState();
            return;
        }
        if (PlayerData.location(this).tree == null) {
            startActivity(new Intent(this, SettingsActivity.class).putExtra(SettingsActivity.CHOOSE_PLAYER_DATA, true));
        } else {
            beginPreparingPlay();
            PlayerData.prepare(this, this::finishPreparingPlay);
        }
    }

    private void finishPreparingPlay(String error) {
        if (!resumed || isFinishing() || isDestroyed()) {
            preparingPlay = false;
            return;
        }
        if (error == null) {
            ModStore.Operation op = GameImportService.activeJob() == null
                    ? ModStore.start(this, "prepare", "", null) : null;
            if (op == null) {
                preparingPlay = false;
                refreshLaunchState();
                return;
            }
            preparingHint = "Preparing game files…";
            refreshLaunchState();
            op.future.whenComplete((profile, failure) -> syncUpdates.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                preparingPlay = false;
                if (!resumed) return;
                refreshLaunchState();
                if (failure == null) launchGame("mods".equals(profile));
                else showDialog(this, dialogBuilder(this, "Could not prepare game files")
                        .setMessage(ModManagerActivity.message(failure)).setPositiveButton("OK", null));
            }));
        } else {
            preparingPlay = false;
            refreshLaunchState();
            showDialog(this, dialogBuilder(this, "Could not open player data")
                    .setMessage(error)
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Choose folder", (dialog, which) -> startActivity(
                            new Intent(this, SettingsActivity.class).putExtra(SettingsActivity.CHOOSE_PLAYER_DATA, true))));
        }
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
            refreshLaunchState();
        }));
    }

    private void refreshLaunchState() {
        syncUpdates.removeCallbacks(updateSync);
        GameImportService.Job sync = GameImportService.activeJob();
        if (sync != null) {
            wasSyncing = true;
            showBusy(GameImport.syncStatus(sync.progress.totalBytes));
            return;
        }
        if (wasSyncing) {
            wasSyncing = false;
            recoveryError = null;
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
        if (!GameImport.isInstalled(files)) {
            profileReady = false;
            play.setEnabled(false);
            playHint.setText("Import your game folder in Settings to play.");
            playHint.setVisibility(recoveryError == null ? View.VISIBLE : View.GONE);
            showProfileError(recoveryError != null ? recoveryError : folderError);
            return;
        }

        boolean needsFolder = PlayerData.location(this).tree == null;
        playHint.setText(preparingPlay ? preparingHint
                : needsFolder ? "Choose a Player data folder in Settings." : "");
        playHint.setVisibility(preparingPlay || needsFolder ? View.VISIBLE : View.GONE);
        play.setEnabled(profileReady && !preparingPlay && !needsFolder);
        if (folderError != null) showProfileError(folderError);
        Profile.request(this, -1, -1, (values, error) -> {
            if (!resumed || isFinishing() || isDestroyed() || checkingPlayerData || checkPlayerDataOnResume) return;
            if (GameImportService.activeJob() != null || ModStore.activeOperation() != null) {
                refreshLaunchState();
                return;
            }
            showProfileError(folderError != null ? folderError : error);
            profileReady = true;
            play.setEnabled(!preparingPlay && !needsFolder && !recoveringGame && GameImport.isInstalled(getFilesDir()));
        });
    }

    private void showProfileError(String error) {
        profileError.setText(error);
        profileError.setVisibility(error == null ? View.GONE : View.VISIBLE);
    }

    private void showBusy(String message) {
        play.setEnabled(false);
        if (!message.contentEquals(playHint.getText())) playHint.setText(message);
        playHint.setVisibility(View.VISIBLE);
        profileError.setVisibility(View.GONE);
        if (resumed) syncUpdates.postDelayed(updateSync, 200);
    }
}
