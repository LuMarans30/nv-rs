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
    private String recoveryError;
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
        playHint.setText("Opening player data folder…");
        playHint.setVisibility(View.VISIBLE);
    }

    private void play() {
        if (preparingPlay || recoveringGame || GameImportService.activeJob() != null) return;
        if (PlayerData.location(this).tree == null) {
            startActivity(new Intent(this, SettingsActivity.class).putExtra(SettingsActivity.CHOOSE_PLAYER_DATA, true));
        } else {
            beginPreparingPlay();
            PlayerData.prepare(this, this::finishPreparingPlay);
        }
    }

    private void finishPreparingPlay(String error) {
        preparingPlay = false;
        refreshLaunchState();
        if (!resumed) return;
        if (error == null) {
            launchGame();
        } else {
            showDialog(this, dialogBuilder(this, "Could not open player data")
                    .setMessage(error)
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Choose folder", (dialog, which) -> startActivity(
                            new Intent(this, SettingsActivity.class).putExtra(SettingsActivity.CHOOSE_PLAYER_DATA, true))));
        }
    }

    private void launchGame() {
        if (!recoveringGame && GameImportService.activeJob() == null && GameImport.isInstalled(getFilesDir()))
            startActivity(new Intent(this, GameActivity.class));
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
            play.setEnabled(false);
            String status = GameImport.syncStatus(sync.progress.totalBytes);
            if (!status.contentEquals(playHint.getText())) playHint.setText(status);
            playHint.setVisibility(View.VISIBLE);
            profileError.setVisibility(View.GONE);
            if (resumed) syncUpdates.postDelayed(updateSync, 200);
            return;
        }
        if (wasSyncing) {
            wasSyncing = false;
            recoveryError = null;
        }

        File files = getFilesDir();
        if (recoveringGame || (recoveryError == null && GameImport.hasInterruptedSwap(files))) {
            recoverGame(files);
            return;
        }
        if (!GameImport.isInstalled(files)) {
            profileReady = false;
            play.setEnabled(false);
            playHint.setText("In Settings, choose a game folder and tap Sync folder.");
            playHint.setVisibility(recoveryError == null ? View.VISIBLE : View.GONE);
            profileError.setText(recoveryError);
            profileError.setVisibility(recoveryError == null ? View.GONE : View.VISIBLE);
            return;
        }

        boolean needsFolder = PlayerData.location(this).tree == null;
        playHint.setText(preparingPlay ? "Opening player data folder…"
                : needsFolder ? "Please choose a player data folder in Settings" : "");
        playHint.setVisibility(preparingPlay || needsFolder ? View.VISIBLE : View.GONE);
        play.setEnabled(profileReady && !preparingPlay && !needsFolder);
        Profile.request(this, -1, -1, (values, error) -> {
            profileError.setText(error);
            profileError.setVisibility(error == null ? View.GONE : View.VISIBLE);
            profileReady = true;
            play.setEnabled(!preparingPlay && !needsFolder && !recoveringGame
                    && GameImportService.activeJob() == null && GameImport.isInstalled(getFilesDir()));
        });
    }
}
