package org.nvrs.android;

import android.app.NativeActivity;
import android.media.AudioManager;
import android.os.Bundle;
import android.util.Log;

/** Runs in :game, not the launcher. */
public final class GameActivity extends NativeActivity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
    }

    @Override protected void onResume() {
        super.onResume();
        Log.i("nv-rs", MediaOutput.describe(getSystemService(AudioManager.class)).replace('\n', ';'));
    }
}
