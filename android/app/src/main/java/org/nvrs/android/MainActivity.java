package org.nvrs.android;

import android.content.Intent;
import android.os.Bundle;

public final class MainActivity extends Page {
    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        page("nv-rs", true);
        primaryButton("PLAY", () -> startActivity(new Intent(this, GameActivity.class)));
    }
}
