package org.nvrs.android;

import android.app.NativeActivity;
import android.content.Context;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.util.Log;
import android.widget.Toast;

import java.io.IOException;

/** Runs in :game, not the launcher. Keep the driver and its files valid until the process exits. */
public final class GameActivity extends NativeActivity {
    private static boolean prepared;
    private static DriverStore.Guard driverInUse;
    private static ProfileSession profileInUse;
    private static PlayerDataTree playerData;

    /** Read by the native profile bridge once, before the game starts. */
    public PlayerDataTree playerData() { return playerData; }

    @Override public void onCreate(Bundle state) {
        if (!prepared) {
            try {
                profileInUse = ProfileSession.open(getFilesDir(), true);
                playerData = PlayerData.open(this);
                if (playerData == null) throw new IOException("No player data folder selected");
                Context app = getApplicationContext();
                Handler main = new Handler(getMainLooper());
                playerData.gameWrites(() -> main.post(() -> Toast.makeText(app,
                        "Couldn't write player data. Check your selected folder before quitting.",
                        Toast.LENGTH_LONG).show()));
            } catch (IOException e) {
                throw new IllegalStateException("Could not open the game's profile", e);
            }
            driverInUse = new DriverStore(this).prepareGame();
            prepared = true;
        }
        super.onCreate(state);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
    }

    @Override protected void onResume() {
        super.onResume();
        Log.i("nv-rs", MediaOutput.describe(getSystemService(AudioManager.class)).replace('\n', ';'));
    }
}
