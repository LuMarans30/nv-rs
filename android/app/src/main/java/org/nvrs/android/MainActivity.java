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
import java.util.concurrent.CompletionException;

public final class MainActivity extends Page {
    private Button play;
    private TextView playHint, profileError;
    private ImportProgress importProgress;
    private boolean resumed, launching, checkPlayerDataOnResume;
    private LauncherWork.Operation<String> requestedPlay;
    private String recoveryError;
    private int launchState;
    private final Handler syncUpdates = new Handler(Looper.getMainLooper());
    private final Runnable updateSync = this::refreshLaunchState;

    @Override Tab activeTab() { return Tab.HOME; }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        // Only a configuration replacement receives this in-process request, never a cold start.
        @SuppressWarnings("unchecked")
        LauncherWork.Operation<String> retained = (LauncherWork.Operation<String>) getLastNonConfigurationInstance();
        requestedPlay = retained;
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

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        launching = false;
        LauncherWork.Operation<?> active = LauncherWork.active();
        if (requestedPlay != null && active == requestedPlay) attachLaunchDecision();
        checkPlayerDataOnResume = active == null || (active.kind != LauncherWork.Kind.PLAY
                && active.kind != LauncherWork.Kind.PLAYER_CHECK);
        recoveryError = null;
        LauncherWork.addListener(updateSync);
        refreshLaunchState();
    }

    @Override protected void onPause() {
        resumed = false;
        // The old Activity must not launch, even when its replacement will take over the request.
        if (requestedPlay != null) requestedPlay.onReady = null;
        if (!isChangingConfigurations()) requestedPlay = null;
        LauncherWork.removeListener(updateSync);
        syncUpdates.removeCallbacks(updateSync);
        super.onPause();
    }

    @Override public Object onRetainNonConfigurationInstance() {
        return requestedPlay;
    }

    private void play() {
        if (!resumed || !play.isEnabled() || LauncherWork.active() != null || launching) return;
        requestedPlay = PlayOperation.start(this);
        if (requestedPlay != null) attachLaunchDecision();
        refreshLaunchState();
    }

    private void attachLaunchDecision() {
        requestedPlay.onReady = profile -> {
            requestedPlay = null;
            launchGame(profile);
        };
    }

    private void launchGame(String profile) {
        if (!resumed || isFinishing() || isDestroyed()) return;
        startActivity(new Intent(this, GameActivity.class).putExtra(GameActivity.MODDED, "mods".equals(profile)));
        launching = true;
    }

    private void showPlayFailure(Throwable error) {
        if (error instanceof PlayOperation.PlayerDataFailure) {
            showDialog(this, dialogBuilder(this, "Could not open player data")
                    .setMessage(LauncherWork.message(error))
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Choose folder", (dialog, which) -> {
                        if (LauncherWork.active() == null) startActivity(new Intent(this, SettingsActivity.class)
                                .putExtra(SettingsActivity.CHOOSE_PLAYER_DATA, true));
                    }));
        } else {
            showDialog(this, dialogBuilder(this, "Could not prepare game files")
                    .setMessage(LauncherWork.message(error)).setPositiveButton("OK", null));
        }
    }

    private void refreshLaunchState() {
        if (!resumed || isFinishing() || isDestroyed()) return;
        int state = ++launchState;
        syncUpdates.removeCallbacks(updateSync);
        if (launching) return;

        LauncherWork.Operation<?> active = LauncherWork.active();
        GameImport.Progress progress = active == null ? null : active.progress;
        importProgress.show(progress);
        if (active != null) {
            showBusy(progress == null ? active.status : GameImport.syncStatus(progress.totalBytes));
            if (progress != null) syncUpdates.postDelayed(updateSync, 200);
            return;
        }

        LauncherWork.Operation<String> finished = PlayOperation.RESULTS.take();
        if (finished != null) {
            // Play can finish between the old Home pausing and the replacement resuming.
            boolean shouldLaunch = finished == requestedPlay && finished.isLatest();
            if (finished == requestedPlay) requestedPlay = null;
            try {
                String profile = finished.future.join();
                if (shouldLaunch) launchGame(profile);
            } catch (RuntimeException failure) {
                Throwable cause = LauncherWork.cause(failure);
                if (!(cause instanceof PlayOperation.ImportFailure)) showPlayFailure(cause);
            }
            if (launching) return;
        }
        LauncherWork.Operation<Void> recovery = PlayOperation.RECOVERY.take();
        if (recovery != null) recovery.future.whenComplete((unused, failure) -> {
            if (failure != null) recoveryError = "Could not restore the previous game files: " + LauncherWork.message(failure);
        });

        File files = getFilesDir();
        if (recoveryError == null && GameImport.hasInterruptedSwap(files) && PlayOperation.recover(files) != null) {
            showBusy("Restoring previous game files…");
            return;
        }
        PlayerData.Location location = PlayerData.location(this);
        boolean hasPlayerData = location.tree != null;
        if (checkPlayerDataOnResume) {
            checkPlayerDataOnResume = false;
            if (hasPlayerData && PlayerData.ensureSelectedDirectories(this) != null) {
                showBusy("Checking Player data folders…");
                return;
            }
        }
        Uri source = GameFolder.selected(this);
        boolean installed = GameImport.isInstalled(files);
        boolean readable = GameFolder.canRead(this, source);
        boolean hasGame = installed || readable;
        showStatus(playHint, !hasGame ? "Choose a game folder in Settings to play."
                : !hasPlayerData ? "Choose a Player data folder in Settings." : "");
        play.setEnabled(recoveryError == null && hasGame && hasPlayerData);
        String importError = installed && !readable ? null : gameSyncError(source);
        String problem = recoveryError != null ? recoveryError
                : importError != null ? importError : PlayerData.checkError();
        showProfileError(problem);
        if (problem == null && installed && hasPlayerData) {
            Profile.load(this, (values, error) -> {
                if (resumed && state == launchState && LauncherWork.active() == null) showProfileError(error);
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
            return "Could not sync game files: " + LauncherWork.message(failure);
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
    }
}
