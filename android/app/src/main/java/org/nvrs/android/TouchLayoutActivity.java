package org.nvrs.android;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.nvrs.android.TouchSettings.DEFAULT_DEAD;
import static org.nvrs.android.TouchSettings.DEFAULT_GAIN;

/** Edits a snapshot of the selected Player data folder's touch controls. */
public final class TouchLayoutActivity extends Activity {
    private static final int MOVE = 0, LOOK = 1;
    private static final String LAYOUT = "layout", HORIZONTAL = "swipeX", VERTICAL = "swipeY", DEAD = "moveDeadZone";
    private static final String[] NAMES = TouchSettings.CONTROLS;
    private LauncherWork.Operation<TouchSettings> saving;

    // The same two alpha masks and draw list as the game, rendered here by Canvas.
    private static native byte[] atlas(int[] info);
    private static native int preview(String layout, float w, float h, float[] out, float[] draws);
    // Each group: x, y, half width, half height, corner radius, pixels per logical unit.
    // The last four floats are the reserved console rectangle.
    private static final int CONSOLE = NAMES.length * 6;
    private final float[] groups = new float[CONSOLE + 4];
    private final String[] edits = new String[NAMES.length];
    // Only non-negative selections are movable, resizable controls.
    private static final int NONE = -1, CONSOLE_HELP = -2;
    private int selected = NONE;
    private Editor editor;
    private ScrollView tools;
    private LinearLayout moveOptions, lookOptions, menuActions;
    private SeekBar horizontal, vertical, deadZone;
    private TextView selection;
    private Button smaller, larger, save, resetStick;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        System.loadLibrary("nv_android_settings");
        TouchSettings saved = TouchStore.snapshot(getIntent());
        String layout = state == null ? saved.layout : state.getString(LAYOUT, saved.layout);
        String[] parts = layout.split(";", -1);
        Arrays.fill(edits, "");
        System.arraycopy(parts, 0, edits, 0, Math.min(parts.length, edits.length));
        if (state != null) selected = state.getInt("selected", NONE);

        // Match the native surface, including its cutout policy. Tools never resize the pad.
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams params = getWindow().getAttributes();
            params.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                    ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(params);
        }
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        immersive();
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Page.BG);
        editor = new Editor();
        root.addView(editor, new FrameLayout.LayoutParams(-1, -1));
        tools = new ScrollView(this);
        tools.setBackground(Page.panelBackground(this, true));
        tools.setClickable(true);
        int pad = Page.dp(this, 10);
        tools.setPadding(pad, pad, pad, pad);
        root.addView(tools, new FrameLayout.LayoutParams(Page.dp(this, 312), -2, Gravity.CENTER));
        tools.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> editor.positionTools());
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        tools.addView(panel);
        LinearLayout size = new LinearLayout(this);
        size.setGravity(Gravity.CENTER_VERTICAL);
        size.setMinimumHeight(Page.dp(this, 48));
        panel.addView(size, new LinearLayout.LayoutParams(-1, -2));
        smaller = action(size, "−", () -> resize(-10));
        smaller.setContentDescription("Shrink selected control");
        selection = new TextView(this);
        selection.setTextColor(Page.AMBER_BRIGHT);
        selection.setTypeface(Page.condensedTypeface(true));
        selection.setGravity(Gravity.CENTER);
        selection.setTextSize(13.5f);
        selection.setLineSpacing(0f, 1.15f);
        selection.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        size.addView(selection, new LinearLayout.LayoutParams(0, -2, 1));
        larger = action(size, "+", () -> resize(10));
        larger.setContentDescription("Enlarge selected control");

        Page.hairline(this, panel, 6, 4);

        moveOptions = new LinearLayout(this);
        moveOptions.setOrientation(LinearLayout.VERTICAL);
        panel.addView(moveOptions);
        deadZone = slider(moveOptions, "Movement dead zone", 0, 50, initial(state, DEAD, saved.deadZone));
        lookOptions = new LinearLayout(this);
        lookOptions.setOrientation(LinearLayout.VERTICAL);
        panel.addView(lookOptions);
        horizontal = slider(lookOptions, "Horizontal sensitivity", 25, 250, initial(state, HORIZONTAL, saved.horizontal));
        vertical = slider(lookOptions, "Vertical sensitivity", 25, 250, initial(state, VERTICAL, saved.vertical));
        resetStick = action(panel, "Reset stick", () -> {
            if (selected != MOVE && selected != LOOK) return;
            edits[selected] = "";
            resetTuning(selected);
            editor.refresh();
        });
        menuActions = new LinearLayout(this);
        LinearLayout.LayoutParams row = new LinearLayout.LayoutParams(-1, Page.dp(this, 48));
        row.topMargin = Page.dp(this, 4);
        panel.addView(menuActions, row);
        action(menuActions, "Cancel", this::finish);
        action(menuActions, "Reset", () -> Page.showDialog(this, Page.dialogBuilder(this, "Restore default layout?")
                .setMessage("This resets all positions, sizes, swipe sensitivity and the movement dead zone. Tap Save to keep the defaults.")
                .setNegativeButton("Cancel", null).setPositiveButton("Reset", (dialog, which) -> {
                    selected = NONE;
                    Arrays.fill(edits, "");
                    resetTuning(MOVE);
                    resetTuning(LOOK);
                    editor.refresh();
                })));
        save = action(menuActions, "Save", this::saveLayout);
        // FrameLayout measures the menu before the editor gets its first onSizeChanged.
        updateMenuOptions(null);
        setContentView(root);
        @SuppressWarnings("unchecked")
        LauncherWork.Operation<TouchSettings> pending =
                (LauncherWork.Operation<TouchSettings>) getLastNonConfigurationInstance();
        if (pending != null) watchSave(pending);
    }

    private void saveLayout() {
        if (saving != null) return;
        String layout = String.join(";", edits);
        int x = horizontal.getProgress(), y = vertical.getProgress(), dead = deadZone.getProgress();
        LauncherWork.Operation<TouchSettings> op = TouchStore.save(this, getIntent().getData(),
                current -> new TouchSettings(layout, x, y, dead, current.menuTaps, current.opacity, current.gyro));
        if (op == null) Toast.makeText(this, "Another operation is in progress. Try again.", Toast.LENGTH_SHORT).show();
        else watchSave(op);
    }

    @Override public Object onRetainNonConfigurationInstance() { return saving; }

    private void watchSave(LauncherWork.Operation<TouchSettings> op) {
        saving = op;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        save.setText("Saving…");
        op.future.whenComplete((settings, failure) -> {
            if (isFinishing() || isDestroyed() || isChangingConfigurations()) return;
            saving = null;
            if (failure == null) {
                finish();
            } else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
                save.setText("Save");
                Toast.makeText(this, LauncherWork.message(failure), Toast.LENGTH_LONG).show();
            }
        });
    }

    private void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) immersive();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString(LAYOUT, String.join(";", edits));
        state.putInt("selected", selected);
        state.putInt(HORIZONTAL, horizontal.getProgress());
        state.putInt(VERTICAL, vertical.getProgress());
        state.putInt(DEAD, deadZone.getProgress());
    }

    private int initial(Bundle state, String key, int fallback) {
        return state == null ? fallback : state.getInt(key, fallback);
    }

    private void resetTuning(int stick) {
        if (stick == MOVE) deadZone.setProgress(DEFAULT_DEAD);
        if (stick == LOOK) {
            horizontal.setProgress(DEFAULT_GAIN);
            vertical.setProgress(DEFAULT_GAIN);
        }
    }

    private SeekBar slider(LinearLayout parent, String title, int min, int max, int value) {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = Page.dp(this, 4);
        header.setPadding(Page.dp(this, 6), 0, Page.dp(this, 6), 0);
        parent.addView(header, lp);

        TextView caption = new TextView(this);
        caption.setText(title);
        caption.setTextColor(Page.AMBER_BODY);
        caption.setTypeface(Page.condensedTypeface(false));
        caption.setTextSize(13.5f);
        header.addView(caption, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView readout = new TextView(this);
        readout.setTextColor(Page.AMBER_BRIGHT);
        readout.setTypeface(Page.monoTypeface(true));
        readout.setTextSize(12.5f);
        header.addView(readout, new LinearLayout.LayoutParams(-2, -2));

        SeekBar bar = new SeekBar(this);
        bar.setContentDescription(title);
        Page.styleSeekBar(this, bar);
        bar.setMin(min);
        bar.setMax(max);
        bar.setKeyProgressIncrement(1);
        bar.setProgress(value);
        SeekBar.OnSeekBarChangeListener listener = new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar view, int progress, boolean fromUser) {
                readout.setText(progress + "%");
                if (Build.VERSION.SDK_INT >= 30) view.setStateDescription(progress + "%");
            }
            @Override public void onStartTrackingTouch(SeekBar view) {}
            @Override public void onStopTrackingTouch(SeekBar view) {}
        };
        bar.setOnSeekBarChangeListener(listener);
        listener.onProgressChanged(bar, bar.getProgress(), false);
        parent.addView(bar, new LinearLayout.LayoutParams(-1, Page.dp(this, 40)));
        return bar;
    }

    private void updateMenuOptions(String warning) {
        smaller.setVisibility(selected < 0 ? View.GONE : View.VISIBLE);
        larger.setVisibility(selected < 0 ? View.GONE : View.VISIBLE);
        menuActions.setVisibility(selected == NONE ? View.VISIBLE : View.GONE);
        moveOptions.setVisibility(selected == MOVE ? View.VISIBLE : View.GONE);
        lookOptions.setVisibility(selected == LOOK ? View.VISIBLE : View.GONE);
        resetStick.setVisibility(selected == MOVE || selected == LOOK ? View.VISIBLE : View.GONE);
        selection.setTextColor(warning != null && selected != CONSOLE_HELP ? Page.ERROR_INK : Page.AMBER_BRIGHT);
        if (selected == CONSOLE_HELP) {
            selection.setText("Double-tap this area in game\nto open the console.");
        } else if (warning != null) {
            selection.setText(warning);
        } else if (selected == NONE) {
            selection.setText("Drag to move\nTap empty space to toggle this menu");
        } else if (editor.unit > 0) {
            String name = NAMES[selected];
            selection.setText((name.equals("L3") ? "L3 · Sneak" : name) + "  " + editor.percent() + "%");
        }
    }

    private Button action(LinearLayout bar, String title, Runnable run) {
        Button button = new Button(this);
        Page.styleButton(this, button, title.equals("Save"));
        button.setPadding(0, 0, 0, 0);
        button.setText(title);
        button.setOnClickListener(v -> run.run());
        if (bar.getOrientation() == LinearLayout.VERTICAL) {
            bar.addView(button, new LinearLayout.LayoutParams(-1, Page.dp(this, 48)));
        } else if (title.length() == 1) {
            bar.addView(button, new LinearLayout.LayoutParams(Page.dp(this, 48), -1));
        } else {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -1, 1);
            if (bar.getChildCount() != 0) params.leftMargin = Page.dp(this, 6);
            bar.addView(button, params);
        }
        return button;
    }

    private void resize(int delta) {
        if (selected < 0) return;
        int i = selected * 6;
        editor.place(groups[i], groups[i + 1], editor.percent() + delta);
    }

    private final class Editor extends View {
        private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Rect source = new Rect();
        private final RectF target = new RectF();
        private final RectF consoleBounds = new RectF();
        private final Bitmap masks;
        private final int tile;
        private final float[] draws;
        private int drawLength;
        private final int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
        private float w, h, unit;
        private float startX, startY, originX, originY;
        private boolean dragging, menuWasOpen;
        private int pointerId;

        Editor() {
            super(TouchLayoutActivity.this);
            int[] info = new int[4];
            byte[] alpha = atlas(info);
            masks = Bitmap.createBitmap(info[0], info[1], Bitmap.Config.ALPHA_8);
            masks.copyPixelsFromBuffer(ByteBuffer.wrap(alpha));
            tile = info[2];
            draws = new float[info[3] * 9];
            ink.setTextAlign(Paint.Align.CENTER);
            ink.setTypeface(Typeface.MONOSPACE);
        }

        @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            w = width;
            h = height;
            unit = Math.min(h / 360, w / 480);
            refresh();
        }

        int percent() {
            return Math.round(100 * groups[selected * 6 + 5] / unit);
        }

        void place(float x, float y, int percent) {
            edits[selected] = Math.max(0, Math.min(1, x / w)) + "," + Math.max(0, Math.min(1, y / h))
                    + "," + percent / 100f;
            refresh();
        }

        private String conflict() {
            for (int i = 0; i < CONSOLE; i += 6) {
                for (int j = 0; j < CONSOLE; j += 6) {
                    if (i != j && Math.abs(groups[i] - groups[j]) < groups[j + 2]
                            && Math.abs(groups[i + 1] - groups[j + 1]) < groups[j + 3])
                        return "Separate " + NAMES[i / 6] + " and " + NAMES[j / 6];
                }
            }
            return null;
        }

        void refresh() {
            if (unit <= 0) return;
            drawLength = preview(String.join(";", edits), w, h, groups, draws);
            consoleBounds.set(groups[CONSOLE], groups[CONSOLE + 1], groups[CONSOLE + 2], groups[CONSOLE + 3]);
            String warning = conflict();
            save.setEnabled(warning == null);
            updateMenuOptions(warning);
            smaller.setEnabled(selected >= 0 && percent() > 60);
            larger.setEnabled(selected >= 0 && percent() < 180);
            positionTools();
            invalidate();
        }

        // The stick panel is taller. Recheck after layout so the panel can't cover its stick.
        void positionTools() {
            float dx = 0, dy = 0;
            if (selected >= 0) {
                int i = selected * 6;
                float x = groups[i] - w / 2, y = groups[i + 1] - h / 2;
                float clearX = tools.getWidth() / 2f + groups[i + 2] + 8 * unit;
                float clearY = tools.getHeight() / 2f + groups[i + 3] + 8 * unit;
                if (Math.abs(x) < clearX && Math.abs(y) < clearY) {
                    float roomX = Math.max(0, (w - tools.getWidth()) / 2 - 8 * unit);
                    float roomY = Math.max(0, (h - tools.getHeight()) / 2 - 8 * unit);
                    if (clearY - Math.abs(y) <= roomY) dy = -Math.copySign(roomY, y);
                    else dx = -Math.copySign(roomX, x);
                }
            }
            tools.setTranslationX(dx);
            tools.setTranslationY(dy);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) pointerId = event.getPointerId(0);
            int pointer = event.findPointerIndex(pointerId);
            if (pointer < 0) return true;
            float x = event.getX(pointer), y = event.getY(pointer);
            if (action == MotionEvent.ACTION_DOWN) {
                menuWasOpen = selected == NONE && tools.getVisibility() == VISIBLE;
                tools.scrollTo(0, 0);
                selected = consoleBounds.contains(x, y) ? CONSOLE_HELP : NONE;
                dragging = false;
                startX = x;
                startY = y;
                double best = Double.MAX_VALUE;
                for (int i = 0; i < CONSOLE; i += 6) {
                    float dx = x - groups[i], dy = y - groups[i + 1];
                    double distance = Math.hypot(dx, dy);
                    if (Math.abs(dx) <= groups[i + 2] + 6 * unit && Math.abs(dy) <= groups[i + 3] + 6 * unit
                            && distance < best) {
                        selected = i / 6;
                        originX = groups[i];
                        originY = groups[i + 1];
                        best = distance;
                    }
                }
                refresh();
            } else if (action == MotionEvent.ACTION_CANCEL) {
                tools.setVisibility(VISIBLE);
            } else if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP
                    || (action == MotionEvent.ACTION_POINTER_UP && event.getActionIndex() == pointer)) {
                dragging |= Math.hypot(x - startX, y - startY) > slop;
                if (dragging && selected >= 0) {
                    tools.setVisibility(INVISIBLE);
                    place(originX + x - startX, originY + y - startY, percent());
                }
                if (action != MotionEvent.ACTION_MOVE) {
                    if (selected != NONE) tools.setVisibility(VISIBLE);
                    else if (!dragging) tools.setVisibility(menuWasOpen ? INVISIBLE : VISIBLE);
                    pointerId = -1;
                }
            }
            return true;
        }

        @Override protected void onDraw(Canvas canvas) {
            ink.setColor(selected == CONSOLE_HELP ? Page.AMBER : Page.BORDER);
            ink.setStyle(Paint.Style.STROKE);
            ink.setStrokeWidth(unit);
            canvas.drawRoundRect(consoleBounds, 5 * unit, 5 * unit, ink);
            ink.setStyle(Paint.Style.FILL);
            ink.setColor(selected == CONSOLE_HELP ? Page.AMBER : Page.AMBER_DIM);
            ink.setTextSize(10 * unit);
            canvas.drawText("Console", consoleBounds.centerX(),
                    consoleBounds.centerY() - (ink.ascent() + ink.descent()) / 2, ink);
            // Each draw: atlas origin, centre, radius, RGBA. No duplicated icon paths.
            for (int i = 0; i < drawLength; i += 9) {
                int u = (int) draws[i], v = (int) draws[i + 1];
                float x = draws[i + 2], y = draws[i + 3], radius = draws[i + 4];
                source.set(u, v, u + tile, v + tile);
                target.set(x - radius, y - radius, x + radius, y + radius);
                ink.setARGB(Math.round(draws[i + 8] * 255), Math.round(draws[i + 5] * 255),
                        Math.round(draws[i + 6] * 255), Math.round(draws[i + 7] * 255));
                canvas.drawBitmap(masks, source, target, ink);
            }
            if (selected >= 0) {
                int i = selected * 6;
                float x = groups[i], y = groups[i + 1], a = groups[i + 2] + 4 * unit, b = groups[i + 3] + 4 * unit;
                float r = groups[i + 4] + 4 * unit;
                ink.setColor(save.isEnabled() ? Page.AMBER : Page.ERROR_INK);
                ink.setStyle(Paint.Style.STROKE);
                ink.setStrokeWidth(1.5f * unit);
                canvas.drawRoundRect(x - a, y - b, x + a, y + b, r, r, ink);
            }
        }
    }
}
