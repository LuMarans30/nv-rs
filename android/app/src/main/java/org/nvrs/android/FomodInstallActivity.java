package org.nvrs.android;

import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.text.format.Formatter;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.view.Gravity;
import android.text.TextUtils;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashMap;

/** A page per visible XML step. Rust owns defaults, branching, validation and the file plan. */
public final class FomodInstallActivity extends Page {
    static final String TOKEN = "installer";
    private String token;
    // Only the compact index:bits answers go into saved state, never archive text or images.
    private ArrayList<String> answers = new ArrayList<>();
    private int cursor, step = -1;
    private final List<CompoundButton> choices = new ArrayList<>();
    private final List<RequiredGroup> needsSelection = new ArrayList<>();
    private final Map<Integer, List<ImageView>> thumbnails = new HashMap<>();
    private volatile int generation;

    private static final class RequiredGroup {
        final String name;
        final View panel;
        final List<CompoundButton> members;
        RequiredGroup(String name, View panel, List<CompoundButton> members) {
            this.name = name;
            this.panel = panel;
            this.members = members;
        }
    }
    private Button back, next;
    private TextView status;
    private boolean loading, review;
    private int headerCount;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        token = getIntent().getStringExtra(TOKEN);
        if (!ModStage.validToken(token)) { finish(); return; }
        if (state != null) {
            answers = state.getStringArrayList("answers");
            cursor = state.getInt("cursor");
        }
        page("Mod installer");
        headerCount = body.getChildCount();
        beginFooter();
        status = statusLabel();
        status.setMaxLines(2);
        status.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout row = buttonRow();
        rowButton(row, "Cancel", this::cancel);
        back = rowButton(row, "Back", this::onBackPressed);
        next = rowButton(row, "Next", this::advance);
        endFooter();
        load();
    }

    private void remember() {
        if (step < 0) return;
        StringBuilder bits = new StringBuilder().append(step).append(':');
        for (CompoundButton choice : choices) bits.append(choice.isChecked() ? '1' : '0');
        String answer = bits.toString();
        if (cursor < answers.size() && answer.equals(answers.get(cursor))) return;
        // A changed answer can hide later steps or change which options are usable.
        answers.subList(cursor, answers.size()).clear();
        answers.add(answer);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        remember();
        out.putStringArrayList("answers", new ArrayList<>(answers));
        out.putInt("cursor", cursor);
        super.onSaveInstanceState(out);
    }

    @Override public void onBackPressed() {
        if (cursor == 0) { cancel(); return; }
        if (loading) return;
        remember();
        cursor--;
        load();
    }

    private void cancel() {
        generation++; // Skip queued thumbnails before cleanup runs on the serial reader.
        File files = getFilesDir();
        String id = token;
        LauncherWork.reader().execute(() -> {
            try {
                ModStage.open(files.toPath(), id).discard();
            } catch (IOException e) {
                // Play or a new import may already have reclaimed it.
                Log.d("nv-rs", "Installer cleanup: " + e.getMessage());
            }
        });
        finish();
    }

    private void advance() {
        if (review) {
            // Return to the Mod Manager's normal mutation/refresh flow for publication.
            setResult(RESULT_OK, new Intent().putExtra(TOKEN, token));
            finish();
            return;
        }
        remember();
        cursor++;
        load();
    }

    private void load() {
        int request = ++generation;
        thumbnails.clear();
        status.setOnClickListener(null);
        status.setClickable(false);
        loading = true;
        step = -1;
        review = false;
        choices.clear();
        needsSelection.clear();
        body.removeViews(headerCount, body.getChildCount() - headerCount);
        back.setEnabled(false);
        next.setEnabled(false);
        next.setText("Next");
        status.setTextColor(AMBER_DIM);
        showStatus(status, "Reading installer…");
        String history = String.join("\n", answers.subList(0, cursor));
        File files = getFilesDir();
        LauncherWork.reader().execute(() -> {
            try {
                if (request != generation) return;
                JSONObject page = new JSONObject(ModStore.installerStep(files, token, history));
                runOnUiThread(() -> {
                    if (request != generation || isFinishing() || isDestroyed()) return;
                    try { render(page); } catch (JSONException e) { failed(e); }
                });
            } catch (IOException | JSONException e) {
                runOnUiThread(() -> { if (request == generation) failed(e); });
            }
        });
    }

    private void failed(Exception e) {
        if (isFinishing() || isDestroyed()) return;
        loading = false;
        step = -1;
        back.setEnabled(cursor > 0);
        showStatus(status, "");
        label(LauncherWork.message(e)).setTextColor(ERROR_INK);
        label(cursor > 0 ? "Go back to change your choices, or cancel." : "Nothing has been installed.");
    }

    private void render(JSONObject page) throws JSONException {
        TextView heading = label(page.getString("name"));
        heading.setTextColor(AMBER_BRIGHT);
        heading.setTypeface(condensedTypeface(true));
        heading.setTextSize(21);
        review = page.has("files");
        if (review) {
            section("Review installation");
            String summary = page.getString("summary");
            if (!summary.isEmpty()) label(summary).setPadding(0, 0, 0, dp(12));
            int files = page.getInt("files");
            label(files + (files == 1 ? " file • " : " files • ") + Formatter.formatFileSize(this, page.getLong("bytes"))
                    + " unpacked");
            label("Install in Player data → mods. Changes apply on the next Play.");
            if (page.getInt("missing") > 0) label("Files missing from the archive: " + page.getInt("missing")
                    + ". The mod may not work correctly.").setTextColor(ERROR_INK);
            if (page.getInt("refused") > 0) label("Unsafe file paths skipped: " + page.getInt("refused"))
                    .setTextColor(ERROR_INK);
            if (!page.getString("warnings").isEmpty()) label(page.getString("warnings")).setTextColor(ERROR_INK);
            endSection();
        } else {
            step = page.getInt("index");
            String title = page.getString("title");
            TextView subtitle = label("Step " + (cursor + 1) + (title.isEmpty() ? "" : " • " + title));
            subtitle.setTextSize(16);
            subtitle.setTextColor(AMBER);
            String saved = cursor < answers.size() ? answers.get(cursor) : "";
            String bits = saved.startsWith(step + ":") ? saved.substring(saved.indexOf(':') + 1) : "";
            JSONArray groups = page.getJSONArray("groups");
            for (int i = 0; i < groups.length(); i++) group(groups.getJSONObject(i), i, bits);
            for (int id : thumbnails.keySet()) decode(id, false);
        }
        scroll.scrollTo(0, 0);
        showStatus(status, "");
        loading = false;
        back.setEnabled(cursor > 0);
        next.setText(review ? "Install" : "Next");
        validateChoices();
    }

    private void validateChoices() {
        status.setOnClickListener(null);
        status.setClickable(false);
        for (RequiredGroup group : needsSelection) {
            if (group.members.stream().anyMatch(CompoundButton::isEnabled)
                    && group.members.stream().noneMatch(CompoundButton::isChecked)) {
                showStatus(status, "Choose an option in “" + group.name + "”");
                status.setOnClickListener(v -> scroll.smoothScrollTo(0, group.panel.getTop()));
                next.setEnabled(false);
                return;
            }
        }
        showStatus(status, "");
        next.setEnabled(true);
    }

    private void group(JSONObject group, int index, String bits) throws JSONException {
        String kind = group.getString("kind");
        boolean optionalOne = kind.equals("SelectAtMostOne");
        boolean single = optionalOne || kind.equals("SelectExactlyOne");
        boolean all = kind.equals("SelectAll");
        String rule = optionalOne ? "Choose one or none" : single ? "Choose one" : all ? "All available options required"
                : kind.equals("SelectAtLeastOne") ? "Choose at least one" : "Choose any";
        String name = group.getString("name");
        section(name.isEmpty() ? rule : name);
        if (!name.isEmpty()) label(rule).setTextColor(AMBER_DIM);
        LinearLayout panel = body;
        JSONArray options = group.getJSONArray("options");
        boolean locked = false;
        for (int i = 0; single && i < options.length(); i++) {
            if (options.getJSONObject(i).getString("kind").equals("Required")) locked = true;
        }
        List<CompoundButton> members = new ArrayList<>();
        for (int i = 0; i < options.length(); i++) {
            JSONObject option = options.getJSONObject(i);
            String type = option.getString("kind");
            String caption = option.getString("name");
            String badge = "";
            switch (type) {
                case "Required": badge = "Required"; break;
                case "Recommended": badge = "Recommended"; break;
                case "NotUsable": badge = "Unavailable"; break;
                case "CouldBeUsable": badge = "May not work"; break;
            }
            boolean checked = choices.size() < bits.length() ? bits.charAt(choices.size()) == '1'
                    : option.getBoolean("selected");
            boolean enabled = !all && !locked && !type.equals("Required") && !type.equals("NotUsable");
            choices.add(option(caption, badge, option.getString("description"), option.getInt("image"),
                    single, checked, enabled, members));
        }
        if (optionalOne) option("None", "", "", -1, true,
                members.stream().noneMatch(CompoundButton::isChecked), !locked, members);
        if (kind.equals("SelectAtLeastOne") || kind.equals("SelectExactlyOne")) {
            needsSelection.add(new RequiredGroup(name.isEmpty() ? "Group " + (index + 1) : name, panel, members));
        }
        endSection();
    }

    private CompoundButton option(String name, String badge, String description, int image,
            boolean single, boolean checked, boolean enabled, List<CompoundButton> members) {
        LinearLayout panel = body;
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4), dp(4), dp(4), dp(6));
        LinearLayout.LayoutParams placement = new LinearLayout.LayoutParams(-1, -2);
        placement.topMargin = dp(6);
        panel.addView(row, placement);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        row.addView(body, new LinearLayout.LayoutParams(0, -2, 1));
        CompoundButton button = single ? new RadioButton(this) : new CheckBox(this);
        members.add(button);
        button.setId(View.generateViewId());
        button.setSaveEnabled(false);
        button.setText(name);
        button.setTypeface(condensedTypeface(true));
        button.setTextSize(16);
        button.setMinHeight(dp(48));
        button.setEnabled(enabled);
        button.setTextColor(enabled || checked ? AMBER_BRIGHT : AMBER_DIM);
        button.setButtonTintList(ColorStateList.valueOf(enabled ? AMBER : AMBER_DIM));
        body.addView(button, new LinearLayout.LayoutParams(-1, -2));
        button.setChecked(checked);
        if (!badge.isEmpty()) {
            TextView tag = label(badge);
            tag.setTypeface(condensedTypeface(true));
            tag.setTextSize(12);
            tag.setTextColor(badge.equals("Recommended") ? AMBER : AMBER_DIM);
            tag.setPadding(dp(32), 0, 0, dp(4));
        }
        if (!description.isEmpty()) description(description);
        if (image >= 0) {
            ImageView thumb = new ImageView(this);
            thumb.setScaleType(ImageView.ScaleType.FIT_CENTER);
            thumb.setContentDescription("Enlarge image for " + name);
            thumb.setVisibility(View.INVISIBLE);
            thumb.setOnClickListener(v -> decode(image, true));
            int width = Math.min(dp(112), getResources().getDisplayMetrics().widthPixels / 4);
            row.addView(thumb, new LinearLayout.LayoutParams(width, dp(84)));
            thumbnails.computeIfAbsent(image, k -> new ArrayList<>()).add(thumb);
        }
        body = panel;
        if (enabled) {
            row.setOnClickListener(v -> button.performClick());
            row.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.setFocusable(false);
        }
        highlight(row, checked);
        // RadioGroup only coordinates direct children, not controls inside option rows.
        button.setOnCheckedChangeListener((control, selected) -> {
            if (single && selected) {
                for (CompoundButton other : members) if (other != control) other.setChecked(false);
            }
            highlight(row, selected);
            validateChoices();
        });
        return button;
    }

    private void highlight(View row, boolean checked) {
        row.setBackground(box(this, checked ? 0x19ffb642 : 0, checked ? AMBER_DIM : HAIRLINE, 3));
    }

    private void description(String text) {
        TextView detail = label(text);
        detail.setPadding(dp(32), 0, dp(4), dp(4));
        detail.setMaxLines(4);
        detail.setEllipsize(TextUtils.TruncateAt.END);
        TextView more = label("Show more");
        more.setPadding(dp(32), 0, 0, 0);
        more.setGravity(Gravity.CENTER_VERTICAL);
        more.setMinHeight(dp(48));
        more.setTextColor(AMBER);
        more.setVisibility(View.GONE);
        detail.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            android.text.Layout layout = detail.getLayout();
            if (layout == null || detail.getMaxLines() != 4) return;
            int last = layout.getLineCount() - 1;
            boolean clipped = last >= 0 && (layout.getEllipsisCount(last) > 0
                    || layout.getLineEnd(last) < text.length() || last >= 4);
            more.post(() -> more.setVisibility(clipped ? View.VISIBLE : View.GONE));
        });
        more.setOnClickListener(v -> {
            boolean expand = detail.getMaxLines() == 4;
            detail.setMaxLines(expand ? Integer.MAX_VALUE : 4);
            more.setText(expand ? "Show less" : "Show more");
        });
    }

    @Override protected void onDestroy() {
        generation++;
        super.onDestroy();
    }

    private void decode(int image, boolean enlarge) {
        File files = getFilesDir();
        int page = generation;
        // At most 64 shared thumbnails per page, each at most 160 x 160 pixels.
        int limit = enlarge ? 1024 : 160;
        LauncherWork.reader().execute(() -> {
            if (page != generation) return;
            Bitmap bitmap = null;
            try {
                String path = ModStage.open(files.toPath(), token).dir.resolve("previews")
                        .resolve(Integer.toString(image)).toString();
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(path, options);
                options.inJustDecodeBounds = false;
                options.inSampleSize = 1;
                while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > limit) {
                    options.inSampleSize *= 2;
                }
                bitmap = BitmapFactory.decodeFile(path, options);
            } catch (IOException ignored) { /* Optional artwork. */ }
            Bitmap result = bitmap;
            runOnUiThread(() -> {
                if (page != generation || isFinishing() || isDestroyed()) return;
                if (!enlarge) {
                    for (ImageView thumb : thumbnails.get(image)) {
                        thumb.setImageBitmap(result);
                        thumb.setVisibility(result == null ? View.GONE : View.VISIBLE);
                    }
                } else if (result != null) {
                    ImageView view = new ImageView(this);
                    view.setAdjustViewBounds(true);
                    view.setImageBitmap(result);
                    showDialog(this, dialogBuilder(this, "Preview").setPositiveButton("Close", null).setView(view));
                }
            });
        });
    }
}
