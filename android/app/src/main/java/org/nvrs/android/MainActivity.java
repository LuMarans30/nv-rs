package org.nvrs.android;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

import java.util.concurrent.CompletableFuture;

public final class MainActivity extends Page {
    private Button play;
    private TextView playHint, profileError;
    private boolean profileReady;
    private CompletableFuture<Void> watchedImport;

    @Override
    Tab activeTab() {
        return Tab.HOME;
    }

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        page("nv-rs", true);
        play = primaryButton("PLAY", this::launchGame);
        playHint = label("");
        playHint.setPadding(0, dp(8), 0, 0);
        playHint.setVisibility(View.GONE);
        profileError = label("");
        profileError.setTextColor(ERROR_INK);
        profileError.setPadding(0, dp(6), 0, 0);
        profileError.setVisibility(View.GONE);
        refreshLaunchState();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshLaunchState();
    }

    private void launchGame() {
        if (GameImportService.activeJob() == null && GameImport.isInstalled(getFilesDir()))
            startActivity(new Intent(this, GameActivity.class));
    }

    private void refreshLaunchState() {
        CompletableFuture<Void> importing = GameImportService.activeJob();
        if (importing != null) {
            play.setEnabled(false);
            playHint.setText("Importing game files… View progress in Settings.");
            playHint.setVisibility(View.VISIBLE);
            profileError.setVisibility(View.GONE);
            if (watchedImport != importing) {
                watchedImport = importing;
                importing.whenComplete((unused, failure) -> runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        watchedImport = null;
                        refreshLaunchState();
                    }
                }));
            }
            return;
        }
        watchedImport = null;

        if (!GameImport.isInstalled(getFilesDir())) {
            profileReady = false;
            play.setEnabled(false);
            playHint.setText("Please select a game folder in Settings");
            playHint.setVisibility(View.VISIBLE);
            profileError.setVisibility(View.GONE);
            return;
        }

        playHint.setVisibility(View.GONE);
        play.setEnabled(profileReady);
        Profile.request(this, -1, -1, (values, error) -> {
            profileError.setText(error);
            profileError.setVisibility(error == null ? View.GONE : View.VISIBLE);
            profileReady = true;
            play.setEnabled(GameImportService.activeJob() == null && GameImport.isInstalled(getFilesDir()));
        });
    }
}
