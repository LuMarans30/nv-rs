package org.nvrs.android;

import android.app.NativeActivity;
import android.media.AudioManager;
import android.os.Bundle;
import android.util.Log;

import java.io.IOException;

/** Runs in :game, not the launcher. */
public final class GameActivity extends NativeActivity {
    private static boolean prepared;
    private static ProfileSession profileInUse;

    @Override public void onCreate(Bundle state) {
        if (!prepared) {
            try {
                profileInUse = ProfileSession.open(getFilesDir(), true);
            } catch (IOException e) {
                throw new IllegalStateException("Could not protect the game's profile", e);
            }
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
