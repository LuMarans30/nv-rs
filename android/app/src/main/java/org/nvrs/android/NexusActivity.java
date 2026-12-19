package org.nvrs.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.Toast;

import java.io.IOException;

/** Browsable entry point. Never forward the browser's intent, extras or URI grants. */
public final class NexusActivity extends Activity {
    private AlertDialog dialog;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent intent = getIntent();
        if (!Intent.ACTION_VIEW.equals(intent.getAction())) { finish(); return; }
        NexusLink link;
        try {
            link = NexusLink.parse(intent.getDataString(), System.currentTimeMillis() / 1000);
        } catch (IOException e) {
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        if (PlayerData.location(this).tree == null) {
            Toast.makeText(this, "Choose a Player data folder first, then reopen the Nexus link.", Toast.LENGTH_LONG).show();
            openManager();
            return;
        }
        confirm(link);
    }

    private void confirm(NexusLink link) {
        String saved = NexusKey.saved(this);
        NexusKey form = saved.isEmpty() ? new NexusKey(this) : null;
        String message = "Download and install Nexus mod " + link.mod + " (file " + link.file + ")?";
        AlertDialog.Builder builder = Page.dialogBuilder(this, "Nexus Mods")
                .setPositiveButton(form == null ? "Install" : "Save & install", null)
                .setNegativeButton("Cancel", (d, w) -> finish())
                .setOnCancelListener(d -> finish());
        if (form != null) {
            message += "\n\nUse the Nexus account that created the link. The key stays on this device.";
            int pad = Page.dp(this, 20);
            form.setPadding(pad, 0, pad, 0);
            builder.setView(form);
        }
        dialog = Page.showDialog(this, builder.setMessage(message));
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        Button install = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        install.setFilterTouchesWhenObscured(true);
        install.setOnClickListener(v -> {
            String value = form == null ? saved : form.validatedInput();
            if (value == null) return;
            if (!ModManagerActivity.installNexus(this, new NexusDownload(link, value))) {
                Toast.makeText(this, "Another operation is in progress. Try again when it finishes.", Toast.LENGTH_LONG).show();
                return;
            }
            if (form != null && form.save() == null) {
                Toast.makeText(this, "Download started, but the API key could not be saved.", Toast.LENGTH_LONG).show();
            }
            dialog.dismiss();
            openManager();
        });
    }

    private void openManager() {
        startActivity(new Intent(this, ModManagerActivity.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        finish();
    }

    @Override protected void onDestroy() {
        if (dialog != null) dialog.dismiss();
        super.onDestroy();
    }
}
