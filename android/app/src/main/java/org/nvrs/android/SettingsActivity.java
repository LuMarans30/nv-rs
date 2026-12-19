package org.nvrs.android;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Point;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.function.IntConsumer;
import java.util.function.IntUnaryOperator;

import static org.nvrs.android.Profile.*;

public final class SettingsActivity extends Page {
    @Override
    Tab activeTab() {
        return Tab.SETTINGS;
    }

    // A new Settings window can paint the last known thumb position before the INI read.
    // Only the fresh read below enables editing.
    private static Uri lastTouchTree;
    private static TouchSettings lastTouch;
    private TouchSettings touch;
    private boolean hasGyro;
    // Same order as TouchSettings.Gyro.OFF, HOLD_LT, ALWAYS_ON, HOLD_LOOK.
    private static final String[] GYRO_MODES = {"Off", "Hold LT to aim", "Always on", "Hold Look"};
    private Switch menuTaps, gyroInvertX, gyroInvertY;
    private Button editTouch;
    private Picker gyroMode;
    private Slider opacity, gyroHorizontal, gyroVertical;
    private LinearLayout gyroControls;
    private TextView touchStatus;
    private int touchRead;
    private boolean touchNeedsReload;
    private final Switch[] flags = new Switch[COUNT];
    private EditText limit;
    private String[] draft = new String[COUNT];
    private static final String[] STEREO_MODES = {
            "Off", "Parallel view (VR)", "Cross view (inverted)", "Red/cyan anaglyph"};
    private Button reset;
    private Picker resolution, stereoMode;
    private LinearLayout stereoControls, aoControls, shadowControls;
    private final Runnable saveLimit = this::save;
    private GraphicsSlider filter, strength, stereoDepth, convergence;
    private TextView prefsHint;
    private TextView status, workStatus;
    private Profile.Values loaded;
    private Uri displayTree;
    private boolean syncingDisplay;
    private boolean resumed, refreshingDisplay, displayNeedsReload = true;
    private int displayRead;
    private static final int PICK_DRIVER = 8;
    private static final int PICK_GAME = 10;
    private static final int PICK_PLAYER_DATA = 11;
    private static final int BROWSE_PLAYER_DATA = 12;
    private static final int BROWSE_GAME = 13;
    static final String CHOOSE_PLAYER_DATA = "choosePlayerData";
    private final Runnable workListener = this::refreshUi;
    private DriverStore drivers;
    private TextView currentGameFolder, gameFolderHint, importStatus, driverSummary, driverStatus;
    private Button chooseGame, openGame, rescanGame, importDriver, selectDriver, debugDriver, removeDriver;
    private TextView maintenanceStatus;
    private Button rescanMods;
    private TextView playerLocation, playerStatus;
    private Button choosePlayer, openPlayer;
    private boolean rejectedGamePicker;
    private String lastGameLabel, lastPlayerLabel, lastDriverSummary;
    private NexusKey nexusKey;
    private LinearLayout nexusActions, nexusEditing;
    private Button editNexusKey, forgetNexusKey;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        page("Settings");
        workStatus = statusLabel();
        gameSection();
        playerDataSection();
        touchSection();
        displaySection(state);
        driverSection();
        nexusSection();
        maintenanceSection();
        if (state == null && getIntent().getBooleanExtra(CHOOSE_PLAYER_DATA, false)) pickPlayerData();
    }

    private void gameSection() {
        section("Game files");
        label("Choose your Fallout: New Vegas folder. Play reads it directly without copying.");
        currentGameFolder = readoutView();
        gameFolderHint = statusLabel();
        gameFolderHint.setTextColor(ERROR_INK);
        gameFolderHint.setPadding(0, dp(6), 0, 0);
        LinearLayout gameActions = buttonRow();
        chooseGame = rowButton(gameActions, "Choose folder", this::pickGame);
        chooseGame.setContentDescription("Choose game folder");
        openGame = rowButton(gameActions, "Open in Files", this::openGameFolder);
        openGame.setContentDescription("Open game folder in Files");
        importStatus = statusLabel();
        importStatus.setPadding(0, dp(8), 0, 0);
    }

    private void playerDataSection() {
        section("Player data");
        label("Stores your saves, INIs, and mods. Changing folders does not move existing files.");
        playerLocation = readoutView();
        LinearLayout playerActions = buttonRow();
        choosePlayer = rowButton(playerActions, "Choose folder", this::pickPlayerData);
        choosePlayer.setContentDescription("Choose player data folder");
        openPlayer = rowButton(playerActions, "Open in Files", this::openPlayerData);
        openPlayer.setContentDescription("Open player data folder");
        playerStatus = statusLabel();
        playerStatus.setPadding(0, dp(8), 0, 0);
    }

    private TextView readoutView() {
        TextView view = label("");
        styleReadout(this, view);
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) view.getLayoutParams();
        lp.topMargin = dp(8);
        lp.bottomMargin = dp(2);
        view.setLayoutParams(lp);
        return view;
    }

    private void refreshPlayerData(PlayerData.Location location, boolean busy) {
        if (!location.label.equals(lastPlayerLabel)) {
            lastPlayerLabel = location.label;
            playerLocation.setText(labelValue("Current location: ", location.label));
        }
        choosePlayer.setEnabled(!busy);
        openPlayer.setVisibility(location.tree == null ? View.GONE : View.VISIBLE);
        openPlayer.setEnabled(!busy);
        rescanMods.setEnabled(!busy && location.tree != null);
    }

    private void nexusSection() {
        section("Nexus Mods");
        nexusKey = new NexusKey(this);
        body.addView(nexusKey, new LinearLayout.LayoutParams(-1, -2));
        nexusActions = buttonRow();
        editNexusKey = rowButton(nexusActions, "Set key", () -> showNexusEditor(true));
        forgetNexusKey = rowButton(nexusActions, "Forget key", () -> {
            NexusKey.forget(this);
            showNexusEditor(false);
        });
        nexusEditing = buttonRow();
        rowButton(nexusEditing, "Cancel", () -> showNexusEditor(false));
        Button save = rowButton(nexusEditing, "Save", () -> {
            if (nexusKey.save() != null) showNexusEditor(false);
        });
        save.setFilterTouchesWhenObscured(true);
        showNexusEditor(false);
    }

    private void showNexusEditor(boolean editing) {
        boolean saved = nexusKey.hasStoredKey();
        int secure = android.view.WindowManager.LayoutParams.FLAG_SECURE;
        if (editing) getWindow().addFlags(secure);
        nexusActions.setVisibility(editing ? View.GONE : View.VISIBLE);
        nexusEditing.setVisibility(editing ? View.VISIBLE : View.GONE);
        editNexusKey.setText(saved ? "Replace key" : "Set key");
        forgetNexusKey.setVisibility(saved ? View.VISIBLE : View.GONE);
        nexusKey.setEditing(editing, saved);
        if (!editing) getWindow().clearFlags(secure);
    }

    private void maintenanceSection() {
        // Changes Play's fingerprint cannot see. Rarely needed, so they live at the bottom.
        section("Maintenance");
        label("Play caches the file index. Re-scan only after changing files outside nv-rs.");

        LinearLayout rescanRow = buttonRow();
        rescanGame = rowButton(rescanRow, "Re-scan game files", this::rescanGameFiles);
        rescanGame.setContentDescription(
                "Clear the game index so the next Play re-scans the game folder");
        rescanMods = rowButton(rescanRow, "Re-scan mods", this::rescanMods);
        rescanMods.setContentDescription(
                "Clear the mods index so the next Play re-scans the mods folder");

        maintenanceStatus = statusLabel();
        maintenanceStatus.setPadding(0, dp(8), 0, 0);
    }

    private void playerMessage(String message, boolean error) {
        playerStatus.setTextColor(error ? ERROR_INK : AMBER_DIM);
        showStatus(playerStatus, message);
    }

    private void driverMessage(String message, boolean error) {
        driverStatus.setTextColor(error ? ERROR_INK : AMBER_DIM);
        showStatus(driverStatus, message);
    }

    private static final String BUSY = "Another operation is in progress. Try again when it finishes.";

    private void pickPlayerData() {
        if (LauncherWork.active() != null) return;
        try {
            startActivityForResult(PlayerData.picker(PlayerData.location(this).tree), PICK_PLAYER_DATA);
        } catch (ActivityNotFoundException e) {
            playerMessage("No system folder picker available.", true);
        }
    }

    private void openPlayerData() {
        if (LauncherWork.active() != null) return;
        Uri tree = PlayerData.location(this).tree;
        if (tree != null && !FolderPicker.openInFiles(this, FolderPicker.rootDocument(tree), BROWSE_PLAYER_DATA))
            playerMessage("No file manager available. Open the folder manually.", true);
    }

    private Switch toggle(String text) {
        Switch control = new Switch(this);
        control.setText(text);
        control.setMinHeight(dp(48));
        control.setPadding(0, dp(4), 0, dp(4));
        control.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        styleSwitch(this, control);
        body.addView(control);
        return control;
    }

    private void touchSection() {
        section("Touch controls");
        menuTaps = toggle("Tap to click in menus");
        menuTaps.setOnCheckedChangeListener((v, checked) -> {
            if (touch == null || checked == touch.menuTaps) return;
            saveTouch(current -> new TouchSettings(current.layout, current.horizontal, current.vertical,
                    current.deadZone, checked, current.opacity, current.gyro));
        });
        hairline(this, body, 6, 4);
        opacity = touchSlider("Controller opacity", 100, new StickPreview(), IntUnaryOperator.identity(), value -> {
            if (touch == null || value == touch.opacity) return;
            saveTouch(current -> new TouchSettings(current.layout, current.horizontal, current.vertical,
                    current.deadZone, current.menuTaps, value, current.gyro));
        });
        hairline(this, body, 6, 4);
        hasGyro = getPackageManager().hasSystemFeature(PackageManager.FEATURE_SENSOR_GYROSCOPE);
        gyroMode = picker("Gyro mode", GYRO_MODES[0], () -> showChoices(this, "Gyro mode", GYRO_MODES, (dialog, mode) -> {
            if (touch == null || mode == touch.gyro.choice()) return;
            saveGyro(g -> g.withChoice(mode));
        }));
        LinearLayout savedTouchBody = body;
        gyroControls = indentGroup();
        body = gyroControls;
        gyroHorizontal = gyroSlider("Gyro horizontal sensitivity", value -> {
            if (touch == null || value == touch.gyro.horizontal) return;
            saveGyro(g -> g.withGains(value, g.vertical));
        });
        gyroVertical = gyroSlider("Gyro vertical sensitivity", value -> {
            if (touch == null || value == touch.gyro.vertical) return;
            saveGyro(g -> g.withGains(g.horizontal, value));
        });
        gyroInvertX = toggle("Invert horizontal gyro");
        gyroInvertX.setOnCheckedChangeListener((v, checked) -> {
            if (touch == null || checked == touch.gyro.invertX) return;
            saveGyro(g -> g.withInversion(checked, g.invertY));
        });
        gyroInvertY = toggle("Invert vertical gyro");
        gyroInvertY.setOnCheckedChangeListener((v, checked) -> {
            if (touch == null || checked == touch.gyro.invertY) return;
            saveGyro(g -> g.withInversion(g.invertX, checked));
        });
        body = savedTouchBody;
        editTouch = button("Edit touch layout", () -> {
            Intent editor = new Intent(this, TouchLayoutActivity.class).setData(displayTree);
            startActivity(TouchStore.attach(editor, touch));
        });
        touchStatus = statusLabel();
        touchStatus.setPadding(0, dp(6), 0, 0);
    }

    private Picker picker(String key, String value, Runnable click) {
        Picker control = new Picker(key, value, click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        body.addView(control, lp);
        return control;
    }

    /** A selector: left-aligned key, right-aligned value and caret, distinct from action buttons. */
    private final class Picker extends LinearLayout {
        private final TextView keyView, valueView;

        Picker(String key, String value, Runnable click) {
            super(SettingsActivity.this);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setMinimumHeight(dp(48));
            setPadding(dp(14), dp(10), dp(14), dp(10));
            setBackground(buttonBackground(SettingsActivity.this, false));
            setClickable(true);
            setFocusable(true);
            setOnClickListener(v -> click.run());

            keyView = new TextView(SettingsActivity.this);
            keyView.setText(key);
            keyView.setTextSize(14.5f);
            keyView.setTypeface(condensedTypeface(true));
            keyView.setLetterSpacing(0.06f);
            keyView.setTextColor(AMBER_DIM);
            addView(keyView, new LinearLayout.LayoutParams(0, -2, 1f));

            valueView = new TextView(SettingsActivity.this);
            valueView.setTextSize(13.5f);
            valueView.setTypeface(monoTypeface(true));
            valueView.setGravity(Gravity.END);
            valueView.setTextColor(AMBER_BRIGHT);
            addView(valueView, new LinearLayout.LayoutParams(-2, -2));
            setValue(value);
        }

        void setValue(String value) {
            valueView.setText(value + "  ▾");
            setContentDescription(keyView.getText() + ": " + value);
        }

        @Override public void setEnabled(boolean enabled) {
            super.setEnabled(enabled);
            keyView.setEnabled(enabled);
            valueView.setEnabled(enabled);
            int keyColor = enabled ? AMBER_DIM : AMBER_DISABLED;
            int valueColor = enabled ? AMBER_BRIGHT : AMBER_DISABLED;
            if (keyView.getCurrentTextColor() != keyColor) keyView.setTextColor(keyColor);
            if (valueView.getCurrentTextColor() != valueColor) valueView.setTextColor(valueColor);
        }
    }

    private Slider gyroSlider(String title, IntConsumer save) {
        return touchSlider(title, TouchSettings.Gyro.SLIDER_MAX, null, TouchSettings.Gyro::gainAt, save);
    }

    private Slider touchSlider(String title, int max, View preview, IntUnaryOperator valueAt, IntConsumer save) {
        Slider slider = new Slider(title, 0, max, preview);
        SeekBar.OnSeekBarChangeListener listener = new SeekBar.OnSeekBarChangeListener() {
            private boolean dragging;
            @Override public void onProgressChanged(SeekBar view, int value, boolean fromUser) {
                value = valueAt.applyAsInt(value);
                if (preview != null) preview.setAlpha(value / 100f);
                slider.describe(value == 0 ? "0% · Hidden" : value + "%");
                if (fromUser && !dragging) save.accept(value); // Keyboard or accessibility.
            }
            @Override public void onStartTrackingTouch(SeekBar view) { dragging = true; }
            @Override public void onStopTrackingTouch(SeekBar view) {
                dragging = false;
                save.accept(valueAt.applyAsInt(view.getProgress()));
            }
        };
        slider.bar.setOnSeekBarChangeListener(listener);
        listener.onProgressChanged(slider.bar, slider.bar.getProgress(), false);
        return slider;
    }

    private void showTouch(TouchSettings settings) {
        menuTaps.setChecked(settings.menuTaps);
        gyroMode.setValue(GYRO_MODES[settings.gyro.choice()]);
        gyroInvertX.setChecked(settings.gyro.invertX);
        gyroInvertY.setChecked(settings.gyro.invertY);
        menuTaps.jumpDrawablesToCurrentState();
        gyroInvertX.jumpDrawablesToCurrentState();
        gyroInvertY.jumpDrawablesToCurrentState();
        opacity.bar.setProgress(settings.opacity);
        gyroHorizontal.bar.setProgress(TouchSettings.Gyro.positionFor(settings.gyro.horizontal));
        gyroVertical.bar.setProgress(TouchSettings.Gyro.positionFor(settings.gyro.vertical));
    }

    private void touchMessage(String message) {
        if (!hasGyro) message += (message.isEmpty() ? "" : "\n") + "This device has no gyroscope.";
        showStatus(touchStatus, message);
    }

    private void saveGyro(java.util.function.UnaryOperator<TouchSettings.Gyro> edit) {
        saveTouch(current -> current.withGyro(edit.apply(current.gyro)));
    }

    private void saveTouch(java.util.function.UnaryOperator<TouchSettings> edit) {
        int read = touchRead;
        LauncherWork.Operation<TouchSettings> op = TouchStore.save(this, displayTree, edit);
        if (op == null) {
            showTouch(touch);
            touchMessage(BUSY);
            return;
        }
        op.future.whenComplete((saved, failure) -> runOnUiThread(() -> {
            if (!resumed || read != touchRead) return;
            if (failure == null) touch = lastTouch = saved;
            showTouch(touch);
            touchMessage(failure == null ? "" : LauncherWork.message(failure));
            refreshUi();
        }));
        refreshUi();
    }

    private void loadTouch() {
        int read = ++touchRead;
        touch = null;
        showTouch(displayTree != null && displayTree.equals(lastTouchTree) ? lastTouch : TouchSettings.DEFAULT);
        touchMessage(displayTree == null ? "Choose a Player data folder to configure touch controls." : "");
        if (displayTree == null) return;
        TouchStore.load(this, displayTree).whenComplete((settings, failure) -> runOnUiThread(() -> {
            if (!resumed || read != touchRead) return;
            if (failure == null) {
                touch = lastTouch = settings;
                lastTouchTree = displayTree;
                showTouch(touch);
            } else {
                touchMessage(LauncherWork.message(failure));
            }
            refreshUi();
        }));
    }

    private void flag(int key, String title) {
        flags[key] = toggle(title);
        flags[key].setOnCheckedChangeListener((v, checked) -> {
            if (syncingDisplay) return;
            draft[key] = checked ? "1" : "0";
            save();
        });
    }

    private void frameLimit() {
        LinearLayout limitRow = new LinearLayout(this);
        limitRow.setOrientation(LinearLayout.HORIZONTAL);
        limitRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(-1, -2);
        rowParams.topMargin = dp(4);
        rowParams.bottomMargin = dp(4);
        body.addView(limitRow, rowParams);

        LinearLayout captions = new LinearLayout(this);
        captions.setOrientation(LinearLayout.VERTICAL);
        captions.setPaddingRelative(0, 0, dp(12), 0);
        limitRow.addView(captions, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView caption = new TextView(this);
        caption.setText("Gameplay frame limit");
        caption.setTextColor(AMBER_BRIGHT);
        caption.setTypeface(condensedTypeface(false));
        caption.setTextSize(CONTROL_SP);
        captions.addView(caption);

        TextView hint = new TextView(this);
        hint.setText("0 = uncapped");
        hint.setTextColor(AMBER_DIM);
        hint.setTypeface(monoTypeface(false));
        hint.setTextSize(11.5f);
        hint.setPadding(0, dp(2), 0, 0);
        captions.addView(hint);

        limit = new EditText(this);
        limit.setSingleLine(true);
        limit.setInputType(InputType.TYPE_CLASS_NUMBER);
        limit.setImeOptions(EditorInfo.IME_ACTION_DONE);
        limit.setGravity(Gravity.CENTER);
        limit.setMinHeight(dp(44));
        limit.setTextSize(INPUT_SP);
        styleInput(this, limit);
        limit.setPadding(dp(6), dp(8), dp(6), dp(8));
        limit.setId(View.generateViewId());
        caption.setLabelFor(limit.getId());
        limit.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            InputMethodManager keyboard = getSystemService(InputMethodManager.class);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(view.getWindowToken(), 0);
            view.clearFocus();
            save();
            return true;
        });
        limitRow.addView(limit, new LinearLayout.LayoutParams(dp(92), -2));

        onTextChanged(limit, () -> {
            if (!syncingDisplay) {
                draft[LIMIT] = limit.getText().toString();
                displayError(null);
                limit.removeCallbacks(saveLimit);
                limit.postDelayed(saveLimit, 800);
            }
        });
    }

    private void displaySection(Bundle state) {
        section("Graphics & display");
        resolution = picker("Resolution", "Game default", this::chooseResolution);
        LinearLayout.LayoutParams resLp = (LinearLayout.LayoutParams) resolution.getLayoutParams();
        resLp.topMargin = dp(2);
        resolution.setLayoutParams(resLp);

        filter = new GraphicsSlider(FILTER, "Anisotropic filtering");
        prefsHint = statusLabel();
        prefsHint.setTextColor(AMBER_DIM);
        prefsHint.setPadding(0, dp(4), 0, 0);

        hairline(this, body, 6, 4);
        LinearLayout savedBody = body;
        flag(AO, "Ambient occlusion");
        aoControls = indentGroup();
        body = aoControls;
        strength = new GraphicsSlider(STRENGTH, "Occlusion strength");
        body = savedBody;

        hairline(this, body, 6, 4);
        flag(SHADOWS, "Sun shadows");
        shadowControls = indentGroup();
        body = shadowControls;
        flag(SKY, "Follow sun and moon position");
        flag(CHARACTERS, "Characters cast sun shadows");
        body = savedBody;

        hairline(this, body, 6, 4);
        stereoMode = picker("3D mode (experimental)", STEREO_MODES[0], () -> showChoices(this, "3D mode (experimental)", STEREO_MODES,
                (dialog, mode) -> {
                    if (!stereoMode.isEnabled() || mode == value(STEREO)) return;
                    draft[STEREO] = Integer.toString(mode);
                    show(loaded);
                    save();
                }));
        stereoControls = indentGroup();
        body = stereoControls;
        stereoDepth = new GraphicsSlider(DEPTH, "Depth strength", 0, 150);
        convergence = new GraphicsSlider(CONVERGENCE, "Convergence distance", 50, 1000);
        body = savedBody;

        hairline(this, body, 6, 4);
        flag(FPS, "Show frame rate");
        frameLimit();

        hairline(this, body, 8, 2);
        reset = button("Reset graphics", this::resetGraphics);
        status = statusLabel();
        status.setTextColor(ERROR_INK);
        status.setPadding(0, dp(8), 0, 0);
        displayTree = PlayerData.location(this).tree;
        if (state != null && Objects.equals(displayTree, state.getParcelable("displayTree"))) {
            String[] restored = state.getStringArray("displayDraft");
            if (restored != null && restored.length == COUNT) draft = restored;
        }
        show(Profile.cached(displayTree));
        updateDisplayControls();
    }

    private static String option(int key, long value) {
        if (key == STRENGTH || key == DEPTH) return value + "%";
        if (key == CONVERGENCE) return value + " units";
        return value < 0 ? "Game default" : value == 0 ? "Off" : value + "×";
    }

    // A miniature idle Move stick without loading the editor's full control atlas.
    private final class StickPreview extends View {
        private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);

        StickPreview() {
            super(SettingsActivity.this);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onDraw(Canvas canvas) {
            float unit = Math.min(getWidth(), getHeight()) / 40f;
            canvas.save();
            canvas.translate(getWidth() / 2f, getHeight() / 2f);
            canvas.scale(unit, unit);
            ink.setStyle(Paint.Style.FILL);
            ink.setColor(0x600e0a04);
            canvas.drawCircle(0, 0, 18, ink);
            ink.setColor(0x55ffd17d);
            canvas.drawCircle(0, 0, 6, ink);
            ink.setStyle(Paint.Style.STROKE);
            ink.setStrokeWidth(1);
            ink.setColor(0x7effd17d);
            canvas.drawCircle(0, 0, 18, ink);
            ink.setColor(0xa8ffd17d);
            canvas.drawCircle(0, 0, 7.5f, ink);
            ink.setColor(0xd8ffd17d);
            for (int i = 0; i < 4; i++) {
                canvas.drawLine(0, 15, 0, 17, ink);
                canvas.rotate(90);
            }
            canvas.restore();
        }
    }

    private class Slider {
        private final TextView caption;
        private final TextView readout;
        final SeekBar bar = new SeekBar(SettingsActivity.this);

        Slider(String title, int min, int max) {
            this(title, min, max, null, false);
        }

        Slider(String title, int min, int max, View preview) {
            this(title, min, max, preview, false);
        }

        Slider(String title, int min, int max, View preview, boolean ticks) {
            LinearLayout header = new LinearLayout(SettingsActivity.this);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams headerLp = new LinearLayout.LayoutParams(-1, -2);
            headerLp.topMargin = dp(8);
            body.addView(header, headerLp);

            caption = new TextView(SettingsActivity.this);
            caption.setText(title);
            caption.setTextColor(controlInk());
            caption.setTypeface(condensedTypeface(false));
            caption.setTextSize(CONTROL_SP);
            header.addView(caption, new LinearLayout.LayoutParams(0, -2, 1f));

            readout = new TextView(SettingsActivity.this);
            readout.setTextColor(controlInk());
            readout.setTypeface(monoTypeface(true));
            readout.setTextSize(13f);
            readout.setGravity(Gravity.END);
            header.addView(readout, new LinearLayout.LayoutParams(-2, -2));

            bar.setContentDescription(title);
            styleSeekBar(SettingsActivity.this, bar, ticks);
            bar.setMin(min);
            bar.setMax(max);
            bar.setKeyProgressIncrement(1);
            if (preview == null) {
                body.addView(bar, new LinearLayout.LayoutParams(-1, dp(40)));
            } else {
                LinearLayout row = new LinearLayout(SettingsActivity.this);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.addView(bar, new LinearLayout.LayoutParams(0, -1, 1));
                LinearLayout.LayoutParams prevLp = new LinearLayout.LayoutParams(dp(40), dp(40));
                prevLp.setMarginStart(dp(6));
                row.addView(preview, prevLp);
                body.addView(row, new LinearLayout.LayoutParams(-1, dp(42)));
            }
        }

        void describe(String text) {
            readout.setText(text);
            if (android.os.Build.VERSION.SDK_INT >= 30) bar.setStateDescription(text);
        }

        void setEnabled(boolean enabled) {
            bar.setEnabled(enabled);
            caption.setEnabled(enabled);
            readout.setEnabled(enabled);
        }
    }

    private final class GraphicsSlider extends Slider {
        private final int key;

        GraphicsSlider(int key, String title) {
            this(key, title, key == FILTER ? 0 : 10, key == FILTER ? FILTER_LEVELS.length - 1 : 100);
        }

        GraphicsSlider(int key, String title, int min, int max) {
            super(title, min, max, null, key == FILTER);
            this.key = key;
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                private boolean dragging;
                @Override public void onProgressChanged(SeekBar view, int progress, boolean fromUser) {
                    if (!fromUser) return;
                    long value = key == FILTER ? FILTER_LEVELS[progress] : progress;
                    draft[key] = Long.toString(value);
                    describe(option(key, value));
                    if (!dragging) save(); // Keyboard or accessibility.
                }
                @Override public void onStartTrackingTouch(SeekBar view) {
                    dragging = true;
                    limit.removeCallbacks(saveLimit);
                }
                @Override public void onStopTrackingTouch(SeekBar view) {
                    dragging = false;
                    save();
                }
            });
        }

        void showValue(long value) {
            // Approximate hand-written filtering values on the track, not in the file or label.
            if (key == FILTER) {
                int nearest = 0;
                for (int i = 1; i < FILTER_LEVELS.length; i++) {
                    if (Math.abs(value - FILTER_LEVELS[i]) < Math.abs(value - FILTER_LEVELS[nearest])) nearest = i;
                }
                bar.setProgress(nearest);
            } else {
                bar.setProgress((int) value);
            }
            describe(option(key, value));
        }
    }

    private Point nativeResolution() {
        Point size = new Point();
        getWindowManager().getDefaultDisplay().getRealSize(size);
        return new Point(Math.max(size.x, size.y), Math.min(size.x, size.y));
    }

    private void resetGraphics() {
        Profile.Values current = loaded;
        if (current == null || !reset.isEnabled()) return;
        showDialog(this, dialogBuilder(this, "Reset graphics?")
                .setMessage("Restore default resolution, filtering, lighting, 3D and frame limit settings. "
                        + "Touch controls and GPU driver are unchanged.")
                .setNegativeButton("Cancel", null).setPositiveButton("Reset", (dialog, which) -> {
                    if (!reset.isEnabled() || !Objects.equals(displayTree, current.tree)) return;
                    Point size = nativeResolution();
                    displayError(null);
                    limit.removeCallbacks(saveLimit);
                    draft = new String[COUNT];
                    if (Profile.reset(this, current, size.x, size.y) == null) displayError(BUSY);
                    refreshUi();
                }));
    }

    private void chooseResolution() {
        Point size = nativeResolution();
        java.util.LinkedHashMap<String, int[][]> presets = new java.util.LinkedHashMap<>();
        presets.put("16:9", new int[][]{
                {960, 540}, {1280, 720}, {1600, 900}, {1920, 1080}, {2560, 1440}, {3840, 2160}});
        presets.put("16:10", new int[][]{
                {960, 600}, {1280, 800}, {1440, 900}, {1680, 1050}, {1920, 1200}, {2560, 1600}});
        presets.put("4:3", new int[][]{
                {800, 600}, {1024, 768}, {1280, 960}, {1400, 1050}, {1600, 1200}, {2048, 1536}});
        presets.put("18:9", new int[][]{
                {1080, 540}, {1440, 720}, {1800, 900}, {2160, 1080}, {2880, 1440}});
        presets.put("20:9", new int[][]{
                {1200, 540}, {1600, 720}, {2000, 900}, {2400, 1080}, {3200, 1440}});
        presets.put("21:9", new int[][]{
                {1680, 720}, {2520, 1080}, {2560, 1080}, {3440, 1440}});
        List<String> options = new java.util.ArrayList<>();
        options.add("Native");
        options.add("Custom resolution");
        options.addAll(presets.keySet());
        showChoices(this, "Resolution", options.toArray(new String[0]), (dialog, i) -> {
            if (i == 0) chooseNativeScale(size);
            else if (i == 1) customResolution(size);
            else choosePreset(options.get(i), presets.get(options.get(i)));
        });
    }

    private void chooseNativeScale(Point size) {
        int[] percentages = {100, 90, 80, 75, 67, 60, 50};
        Point[] sizes = new Point[percentages.length];
        String[] labels = new String[percentages.length];
        for (int i = 0; i < percentages.length; i++) {
            float scale = percentages[i] / 100f;
            Point scaled = new Point(Math.round(size.x * scale), Math.round(size.y * scale));
            sizes[i] = scaled;
            labels[i] = percentages[i] + "% · " + scaled.x + " × " + scaled.y;
        }
        showChoices(this, "Native resolution", labels,
                (dialog, i) -> setResolution(sizes[i].x, sizes[i].y));
    }

    private void customResolution(Point nativeSize) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(20), dp(14), dp(20), dp(4));

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.BOTTOM);
        wrap.addView(row);

        EditText width = dimensionInput("Width", value(WIDTH) > 0 ? value(WIDTH) : nativeSize.x);
        EditText height = dimensionInput("Height", value(HEIGHT) > 0 ? value(HEIGHT) : nativeSize.y);
        width.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        height.setImeOptions(EditorInfo.IME_ACTION_DONE);
        width.setNextFocusDownId(height.getId());
        row.addView(labeledDimension("WIDTH", width), new LinearLayout.LayoutParams(0, -2, 1));
        TextView separator = new TextView(this);
        separator.setText("×");
        separator.setTextSize(INPUT_SP);
        separator.setTextColor(AMBER);
        separator.setGravity(Gravity.CENTER);
        separator.setMinHeight(dp(44));
        separator.setPadding(dp(10), 0, dp(10), 0);
        row.addView(separator);
        row.addView(labeledDimension("HEIGHT", height), new LinearLayout.LayoutParams(0, -2, 1));

        TextView hint = new TextView(this);
        hint.setText("1–16384 px");
        hint.setTextSize(11.5f);
        hint.setTextColor(AMBER_DIM);
        hint.setTypeface(monoTypeface(false));
        hint.setPadding(0, dp(8), 0, 0);
        wrap.addView(hint);

        AlertDialog dialog = showDialog(this, dialogBuilder(this, "Custom resolution")
                .setView(wrap).setNegativeButton("Cancel", null).setPositiveButton("Set", null));
        Button set = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        Runnable validate = () -> {
            boolean validWidth = dimension(width) > 0, validHeight = dimension(height) > 0;
            set.setEnabled(validWidth && validHeight);
            if (validWidth) width.setTextColor(controlInk()); else width.setTextColor(ERROR_INK);
            if (validHeight) height.setTextColor(controlInk()); else height.setTextColor(ERROR_INK);
            hint.setTextColor(validWidth && validHeight ? AMBER_DIM : ERROR_INK);
        };
        onTextChanged(width, validate);
        onTextChanged(height, validate);
        validate.run();
        set.setOnClickListener(v -> {
            setResolution(dimension(width), dimension(height));
            dialog.dismiss();
        });
        height.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE || !set.isEnabled()) return false;
            set.performClick();
            return true;
        });
    }

    private View labeledDimension(String caption, EditText input) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        TextView label = new TextView(this);
        label.setText(caption);
        label.setTextSize(11f);
        label.setTextColor(AMBER_DIM);
        label.setTypeface(condensedTypeface(true));
        label.setLetterSpacing(0.06f);
        label.setLabelFor(input.getId());
        column.addView(label);
        column.addView(input);
        return column;
    }

    private EditText dimensionInput(String name, long initial) {
        EditText input = new EditText(this);
        input.setId(View.generateViewId());
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setFilters(new InputFilter[] { new InputFilter.LengthFilter(5) });
        input.setHint(name);
        input.setContentDescription(name);
        input.setText(Long.toString(initial));
        input.setSelectAllOnFocus(true);
        input.setGravity(Gravity.CENTER);
        input.setMinHeight(dp(44));
        input.setTextSize(INPUT_SP);
        styleInput(this, input);
        return input;
    }

    private static int dimension(EditText input) {
        try {
            int pixels = Integer.parseInt(input.getText().toString().trim());
            return pixels >= 1 && pixels <= 16384 ? pixels : 0;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private void choosePreset(String ratio, int[][] sizes) {
        String[] labels = new String[sizes.length];
        for (int i = 0; i < sizes.length; i++) labels[i] = sizes[i][0] + " × " + sizes[i][1];
        showChoices(this, ratio + " · Game resolution", labels,
                (dialog, i) -> setResolution(sizes[i][0], sizes[i][1]));
    }

    private void setResolution(int width, int height) {
        draft[WIDTH] = Integer.toString(width);
        draft[HEIGHT] = Integer.toString(height);
        show(loaded);
        save();
    }

    private static void onTextChanged(EditText input, Runnable changed) {
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { changed.run(); }
            @Override public void afterTextChanged(Editable s) {}
        });
    }

    private void pickGame() {
        if (LauncherWork.active() != null) return;
        try {
            startActivityForResult(GameFolder.picker(this), PICK_GAME);
        } catch (ActivityNotFoundException e) {
            setGameStatus("No system folder picker available.", true);
        }
    }

    private void openGameFolder() {
        if (LauncherWork.active() != null) return;
        Uri tree = GameFolder.selected(this);
        if (!GameFolder.canRead(this, tree)) {
            refreshGameImport();
        } else if (!FolderPicker.openInFiles(this, FolderPicker.rootDocument(tree), BROWSE_GAME)) {
            setGameStatus("No file manager available. Open the folder manually.", true);
        }
    }

    private void refreshGameImport() {
        Uri selected = GameFolder.selected(this);
        boolean readable = GameFolder.canRead(this, selected);
        String folder = selected == null ? "None" : GameFolder.label(this);
        if (!folder.equals(lastGameLabel)) {
            lastGameLabel = folder;
            currentGameFolder.setText(labelValue("Current game folder: ", folder));
        }
        boolean idle = LauncherWork.active() == null;
        chooseGame.setEnabled(idle);
        openGame.setVisibility(readable ? View.VISIBLE : View.GONE);
        openGame.setEnabled(idle && readable);
        rescanGame.setEnabled(idle && readable);
        String hint = idle && selected != null && !readable
                ? "Folder access was lost. Use Choose folder to restore it."
                : "";
        showStatus(gameFolderHint, hint);
    }

    private void rescanGameFiles() {
        rescan("Game index cleared. Next Play re-scans the game folder.", false);
    }

    private void rescanMods() {
        rescan("Mods index cleared. Next Play re-scans the mods folder.", true);
    }

    private void rescan(String cleared, boolean mods) {
        if (LauncherWork.active() != null) return;
        LauncherWork.Operation<Void> op = PlayOperation.rescan(this, mods);
        if (op == null) {
            setMaintenanceStatus(BUSY, true);
            return;
        }
        op.future.whenComplete((unused, failure) -> runOnUiThread(() -> {
            if (!resumed || isFinishing() || isDestroyed()) return;
            setMaintenanceStatus(failure == null ? cleared : LauncherWork.message(failure),
                    failure != null);
            refreshUi();
        }));
    }

    private void setMaintenanceStatus(String message, boolean error) {
        maintenanceStatus.setTextColor(error ? ERROR_INK : AMBER_DIM);
        showStatus(maintenanceStatus, message);
    }

    private void setGameStatus(String message, boolean error) {
        importStatus.setTextColor(error ? ERROR_INK : AMBER_DIM);
        showStatus(importStatus, message);
    }

    private void loadDisplay() {
        int read = ++displayRead;
        refreshingDisplay = true;
        updateDisplayControls();
        Profile.load(this, (values, error) -> {
            if (!resumed || read != displayRead) return;
            refreshingDisplay = false;
            if (LauncherWork.active() != null || (values != null && !Objects.equals(values.tree, displayTree))) {
                displayNeedsReload = true;
                refreshUi();
                return;
            }
            if (error == null) {
                show(values);
            } else {
                loaded = null;
                displayError(error);
            }
            updateDisplayControls();
            if (loaded != null) save(); // Resume any edit deferred by other launcher work.
        });
    }

    private void driverSection() {
        section("GPU driver");
        drivers = new DriverStore(this);
        String unavailable = drivers.unavailable();
        if (unavailable != null) {
            label("Stock (system Vulkan). " + unavailable);
            return;
        }
        driverSummary = readoutView();
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) driverSummary.getLayoutParams();
        lp.topMargin = 0;
        lp.bottomMargin = dp(2);
        driverSummary.setLayoutParams(lp);

        LinearLayout driverPrimary = buttonRow();
        selectDriver = rowButton(driverPrimary, "Choose driver", this::chooseDriver);
        importDriver = rowButton(driverPrimary, "Import ZIP", () -> {
            if (LauncherWork.active() != null) return;
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES,
                            new String[] { "application/zip", "application/x-zip-compressed",
                                    "application/octet-stream" });
            try {
                startActivityForResult(pick, PICK_DRIVER);
            } catch (ActivityNotFoundException e) {
                driverMessage("No system document picker available.", true);
            }
        });
        importDriver.setContentDescription("Import Turnip ZIP");
        LinearLayout driverActions = buttonRow();
        debugDriver = rowButton(driverActions, "TU_DEBUG", this::editDebug);
        debugDriver.setContentDescription("Set Turnip TU_DEBUG");
        removeDriver = rowButton(driverActions, "Remove", this::removeDriver);
        removeDriver.setContentDescription("Remove selected driver package");
        driverStatus = statusLabel();
        driverStatus.setPadding(0, dp(8), 0, 0);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Returning from Get key should leave the inline editor open.
        if (nexusEditing.getVisibility() != View.VISIBLE) showNexusEditor(false);
        resumed = true;
        touchNeedsReload = true;
        displayNeedsReload = true;
        LauncherWork.addListener(workListener);
        refreshUi();
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (draft[LIMIT] != null) save();
        LauncherWork.removeListener(workListener);
        touchRead++;
        displayRead++;
        displayNeedsReload |= refreshingDisplay;
        refreshingDisplay = false;
        super.onPause();
    }

    private void refreshUi() {
        if (!resumed || isFinishing() || isDestroyed()) return;
        LauncherWork.Operation<?> active = LauncherWork.active();
        boolean busy = active != null;
        showStatus(workStatus, busy ? active.status : "");
        PlayerData.Location location = PlayerData.location(this);
        refreshPlayerData(location, busy);
        refreshGameImport();

        LauncherWork.Operation<Void> player = PlayerData.CHOICES.take();
        if (player != null) player.future.whenComplete((unused, failure) -> {
            playerMessage(failure == null ? "Player data folder is ready." : LauncherWork.message(failure), failure != null);
            if (failure == null) touchNeedsReload = displayNeedsReload = true;
        });
        LauncherWork.Operation<Void> game = GameFolder.CHOICES.take();
        if (game != null) game.future.whenComplete((unused, failure) ->
                setGameStatus(failure == null ? "" : LauncherWork.message(failure), failure != null));
        if (!busy && rejectedGamePicker) {
            rejectedGamePicker = false;
            setGameStatus(BUSY, true);
        }

        if (!Objects.equals(displayTree, location.tree)) {
            displayTree = location.tree;
            draft = new String[COUNT];
            loaded = null;
            touchNeedsReload = displayNeedsReload = true;
        }
        if (!busy && touchNeedsReload) {
            touchNeedsReload = false;
            loadTouch();
        }
        boolean canEditTouch = !busy && touch != null;
        menuTaps.setEnabled(canEditTouch);
        editTouch.setEnabled(canEditTouch);
        opacity.setEnabled(canEditTouch);
        gyroMode.setEnabled(canEditTouch && hasGyro);
        gyroControls.setVisibility(hasGyro && touch != null && touch.gyro.enabled ? View.VISIBLE : View.GONE);
        boolean canTuneGyro = canEditTouch && hasGyro && touch.gyro.enabled;
        gyroHorizontal.setEnabled(canTuneGyro);
        gyroVertical.setEnabled(canTuneGyro);
        gyroInvertX.setEnabled(canTuneGyro);
        gyroInvertY.setEnabled(canTuneGyro);
        LauncherWork.Operation<Profile.Values> saved = Profile.SAVES.take();
        if (saved != null) saved.future.whenComplete((values, failure) -> {
            if (failure != null) {
                // Reload both INIs rather than displaying a change that failed to save.
                draft = new String[COUNT];
                displayNeedsReload = true;
                displayError(LauncherWork.message(failure));
            } else if (Objects.equals(displayTree, values.tree)) {
                String invalidLimit = draft[LIMIT] != null && !validLimit(draft[LIMIT]) ? draft[LIMIT] : null;
                draft = new String[COUNT];
                draft[LIMIT] = invalidLimit;
                show(values);
                displayNeedsReload = false;
            }
        });
        if (!busy && displayNeedsReload && !refreshingDisplay) {
            displayNeedsReload = false;
            if (saved == null) displayError(null);
            loadDisplay();
        }
        updateDisplayControls();

        if (driverSummary != null) {
            refreshDrivers(busy);
            LauncherWork.Operation<String> driver = DriverStore.CHANGES.take();
            if (driver != null) driver.future.whenComplete((message, failure) ->
                    driverMessage(failure == null ? message : LauncherWork.message(failure), failure != null));
        }
    }

    private void refreshDrivers(boolean busy) {
        boolean hasSelection = false;
        if (!busy) {
            String summary = drivers.summary();
            if (!summary.equals(lastDriverSummary)) {
                lastDriverSummary = summary;
                if (summary.startsWith("Current GPU driver: ")) {
                    driverSummary.setText(labelValue("Current GPU driver: ",
                            summary.substring("Current GPU driver: ".length())));
                } else if (summary.startsWith("GPU driver selected: ")) {
                    driverSummary.setText(labelValue("GPU driver selected: ",
                            summary.substring("GPU driver selected: ".length())));
                } else {
                    driverSummary.setText(summary);
                }
            }
            try {
                hasSelection = drivers.selected() != null;
            } catch (IOException ignored) {
                // Choose Stock to replace an unreadable selection.
            }
        }
        importDriver.setEnabled(!busy);
        selectDriver.setEnabled(!busy);
        debugDriver.setEnabled(!busy && hasSelection);
        removeDriver.setEnabled(!busy && hasSelection);
    }

    private void chooseDriver() {
        if (LauncherWork.active() != null) return;
        List<DriverStore.Package> packages = drivers.installed();
        String[] names = new String[packages.size() + 1];
        names[0] = "Stock (system Vulkan)";
        for (int i = 0; i < packages.size(); i++)
            names[i + 1] = packages.get(i).title();
        showChoices(this, "GPU driver for the next launch", names, (dialog, index) -> {
            if (drivers.selectAsync(index == 0 ? null : packages.get(index - 1)) == null) driverMessage(BUSY, true);
            refreshUi();
        });
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK) return;
        Uri uri = data == null ? null : data.getData();
        int flags = data == null ? 0 : data.getFlags();
        if (request == PICK_PLAYER_DATA) {
            if (PlayerData.choose(this, uri, flags) == null) playerMessage(BUSY, true);
        } else if (request == PICK_GAME) {
            rejectedGamePicker = GameFolder.chooseAsync(this, uri, flags) == null;
        } else if (request == PICK_DRIVER && driverSummary != null) {
            if (drivers.installAsync(uri) == null) driverMessage(BUSY, true);
        } else {
            return;
        }
        refreshUi();
    }

    private void editDebug() {
        if (LauncherWork.active() != null) return;
        try {
            DriverStore.Package driver = drivers.selected();
            if (driver == null)
                return;
            EditText flags = new EditText(this);
            flags.setSingleLine(true);
            flags.setHint("e.g. nolrz");
            flags.setTextSize(INPUT_SP);
            styleInput(this, flags);
            flags.setText(drivers.debug(driver));
            TextView dialogError = new TextView(this);
            dialogError.setTextColor(ERROR_INK);
            dialogError.setTextSize(12);
            dialogError.setPadding(0, dp(6), 0, 0);
            dialogError.setVisibility(View.GONE);
            dialogError.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            onTextChanged(flags, () -> showStatus(dialogError, ""));
            LinearLayout wrap = new LinearLayout(this);
            wrap.setOrientation(LinearLayout.VERTICAL);
            wrap.setPadding(dp(20), dp(8), dp(20), dp(8));
            wrap.addView(flags, new LinearLayout.LayoutParams(-1, -2));
            wrap.addView(dialogError, new LinearLayout.LayoutParams(-1, -2));
            AlertDialog dialog = showDialog(this, dialogBuilder(this, "TU_DEBUG for " + driver.name)
                    .setMessage("Comma-separated Turnip flags (blank = default).")
                    .setView(wrap).setNegativeButton("Cancel", null).setPositiveButton("Save", null));
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String value = flags.getText().toString().trim();
                if (!DriverStore.validDebug(value)) {
                    showStatus(dialogError, "Use comma-separated flags, or leave it blank.");
                } else if (drivers.debugAsync(driver, value) == null) {
                    showStatus(dialogError, BUSY);
                } else {
                    dialog.dismiss();
                    refreshUi();
                }
            });
        } catch (IOException e) {
            driverMessage(LauncherWork.message(e), true);
        }
    }

    private void removeDriver() {
        if (LauncherWork.active() != null) return;
        try {
            DriverStore.Package driver = drivers.selected();
            if (driver == null)
                return;
            showDialog(this, dialogBuilder(this, "Remove " + driver.name + "?")
                    .setMessage("The next launch uses stock Vulkan.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Remove", (dialog, which) -> {
                        if (drivers.removeAsync(driver) == null) driverMessage(BUSY, true);
                        refreshUi();
                    }));
        } catch (IOException e) {
            driverMessage(LauncherWork.message(e), true);
        }
    }

    private static boolean validLimit(String text) {
        try {
            long value = Long.parseLong(text.trim());
            return value >= 0 && value <= 0xffffffffL;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private void save() {
        limit.removeCallbacks(saveLimit);
        if (loaded == null || loaded.tree == null || refreshingDisplay) return;
        if (LauncherWork.active() != null) {
            if (draft[LIMIT] != null) displayNeedsReload = true;
            return;
        }
        long[] changes = Profile.unchanged();
        boolean changed = false;
        boolean invalidLimit = draft[LIMIT] != null && !validLimit(draft[LIMIT]);
        if (invalidLimit) displayError("Enter a whole number (0–4294967295).");
        for (int i = 0; i < COUNT; i++) {
            if (draft[i] == null || (i == LIMIT && invalidLimit)) continue;
            long n = Long.parseLong(draft[i].trim());
            if (n != loaded.fields[i]) {
                changes[i] = n;
                changed = true;
            }
        }
        if (!changed) return;
        if (!invalidLimit) displayError(null);
        if (Profile.save(this, loaded.tree, changes) == null) displayError(BUSY);
        refreshUi();
    }

    private void displayError(String error) {
        showStatus(status, error == null ? "" : error);
    }

    private long value(int key) {
        return draft[key] == null ? loaded.fields[key] : Long.parseLong(draft[key]);
    }

    private void show(Profile.Values values) {
        loaded = values;
        if (values == null) return;
        syncingDisplay = true;
        for (int i = 0; i < COUNT; i++) {
            if (flags[i] != null) {
                flags[i].setChecked(value(i) == 1);
                flags[i].jumpDrawablesToCurrentState();
            }
        }
        String text = draft[LIMIT] == null ? Long.toString(values.fields[LIMIT]) : draft[LIMIT];
        if (!text.contentEquals(limit.getText())) limit.setText(text);
        resolution.setValue(value(WIDTH) <= 0 || value(HEIGHT) <= 0 ? "Game default"
                : value(WIDTH) + " × " + value(HEIGHT));
        filter.showValue(value(FILTER));
        stereoMode.setValue(STEREO_MODES[(int) value(STEREO)]);
        stereoDepth.showValue(value(DEPTH));
        convergence.showValue(value(CONVERGENCE));
        strength.showValue(value(STRENGTH));
        syncingDisplay = false;
    }

    private void updateDisplayControls() {
        // Never autosave against a cached baseline while its refresh is in flight.
        boolean editable = loaded != null && loaded.tree != null && !refreshingDisplay && LauncherWork.active() == null;
        for (Switch flag : flags) if (flag != null) flag.setEnabled(editable);
        limit.setEnabled(editable);
        boolean prefs = loaded != null && loaded.fields[WIDTH] != -1;
        resolution.setEnabled(editable && prefs);
        filter.setEnabled(editable && prefs);
        showStatus(prefsHint, loaded != null && !prefs ? "Play once to enable resolution and filtering." : "");
        stereoMode.setEnabled(editable);
        boolean stereo = loaded != null && value(STEREO) != 0;
        stereoControls.setVisibility(stereo ? View.VISIBLE : View.GONE);
        stereoDepth.setEnabled(editable && stereo);
        convergence.setEnabled(editable && stereo);
        boolean ao = loaded != null && value(AO) == 1;
        aoControls.setVisibility(ao ? View.VISIBLE : View.GONE);
        strength.setEnabled(editable && ao);
        boolean shadows = loaded != null && value(SHADOWS) == 1;
        shadowControls.setVisibility(shadows ? View.VISIBLE : View.GONE);
        flags[SKY].setEnabled(editable && shadows);
        flags[CHARACTERS].setEnabled(editable && shadows);
        reset.setEnabled(editable);
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putParcelable("displayTree", displayTree);
        state.putStringArray("displayDraft", draft.clone());
    }
}
