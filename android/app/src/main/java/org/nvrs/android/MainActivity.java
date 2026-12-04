package org.nvrs.android;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.*;

public final class MainActivity extends Page {
    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        page("nv-rs", true);
        Button play = primaryButton("PLAY", () -> startActivity(new Intent(this, GameActivity.class)));
        Button settings = button("SETTINGS", () -> startActivity(new Intent(this, SettingsActivity.class)));
        TextView errorText = label("");
        errorText.setTextColor(ERROR_INK);
        errorText.setVisibility(View.GONE);
        play.setEnabled(false);
        settings.setEnabled(false);
        // Complete any one-time import before entering the game process, even on a
        // direct Play.
        Profile.request(this, -1, -1, (values, error) -> {
            if (error != null) {
                errorText.setText(error);
                errorText.setVisibility(View.VISIBLE);
            }
            play.setEnabled(true); // No data: the existing first-light diagnostic still works.
            settings.setEnabled(true);
        });
    }
}
