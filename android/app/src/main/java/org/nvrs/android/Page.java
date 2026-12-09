package org.nvrs.android;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.LinearInterpolator;
import android.widget.*;

import java.util.Locale;

/**
 * New Vegas Pip-Boy Model 3000 amber CRT launcher chrome built purely from
 * platform views and drawables.
 */
abstract class Page extends Activity {
    enum Tab {
        HOME("HOME"), SETTINGS("SETTINGS"), MODS("MOD MANAGER");

        final String label;
        Tab(String label) { this.label = label; }
    }

    static final int BG = Color.rgb(11, 9, 5);
    static final int BG_SCAN = Color.rgb(16, 12, 6);
    static final int PANEL = Color.rgb(20, 16, 8);
    static final int INPUT_BG = Color.rgb(8, 6, 3);
    static final int BORDER = Color.rgb(107, 75, 24);
    static final int BORDER_DISABLED = Color.rgb(74, 55, 22);
    static final int AMBER = Color.rgb(255, 182, 66);
    static final int AMBER_DIM = Color.rgb(192, 138, 50);
    static final int AMBER_DISABLED = Color.rgb(128, 95, 40);
    static final int ERROR_INK = Color.rgb(255, 118, 84);
    static final int DIALOG_THEME = android.R.style.Theme_Material_Dialog_Alert;

    private static final int BEZEL_TOP = Color.rgb(26, 26, 28);
    private static final int BEZEL_BOTTOM = Color.rgb(12, 12, 14);
    private static final int CRT_CENTER = Color.rgb(34, 26, 10);
    private static final int CRT_MID = Color.rgb(19, 15, 5);
    private static final int CRT_EDGE = Color.rgb(6, 5, 2);
    private static final int AMBER_GLOW = Color.argb(135, 255, 165, 30);
    private static final int AMBER_DIM_GLOW = Color.argb(75, 255, 165, 30);

    LinearLayout body;
    ScrollView scroll;
    private LinearLayout root;

    Tab activeTab() {
        return null;
    }

    int dp(int size) {
        return dp(this, size);
    }

    static int dp(Activity activity, int size) {
        return Math.round(size * activity.getResources().getDisplayMetrics().density);
    }

    static float dpF(View view, float size) {
        return size * view.getResources().getDisplayMetrics().density;
    }

    static void styleWindow(Activity activity) {
        Window window = activity.getWindow();
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        window.setStatusBarColor(BEZEL_BOTTOM);
        window.setNavigationBarColor(BEZEL_BOTTOM);
        if (Build.VERSION.SDK_INT >= 26) {
            View decor = window.getDecorView();
            decor.setSystemUiVisibility(decor.getSystemUiVisibility()
                    & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
    }

    static Drawable crtBackground(Activity activity) {
        return new CrtBackgroundDrawable(activity.getResources().getDisplayMetrics().density, false);
    }

    static Drawable crtOverlay(Activity activity) {
        return new CrtOverlayDrawable(activity.getResources().getDisplayMetrics().density);
    }

    static View wrapPipBoyScreen(Activity activity, View content) {
        return wrapPipBoyScreen(activity, content, null);
    }

    static View wrapPipBoyScreen(Activity activity, View content, Tab activeTab) {
        float density = activity.getResources().getDisplayMetrics().density;
        int bezelSide = dp(activity, 8);
        int bezelTop = dp(activity, 8);
        int screenBottom = activeTab == null ? dp(activity, 10) : dp(activity, 2);
        int cornerRadius = dp(activity, 10);

        LinearLayout shell = new LinearLayout(activity);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackground(new PipBoyBezelDrawable(
                density, bezelSide, bezelTop, screenBottom, cornerRadius, activeTab != null));

        CrtBackgroundDrawable crtBg = new CrtBackgroundDrawable(density, false);
        FrameLayout screen = new CrtScreenLayout(activity, crtBg);
        if (Build.VERSION.SDK_INT >= 21) {
            screen.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), cornerRadius);
                }
            });
            screen.setClipToOutline(true);
        }
        screen.addView(content, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout.LayoutParams screenParams = new LinearLayout.LayoutParams(-1, 0, 1f);
        screenParams.setMargins(bezelSide, bezelTop, bezelSide, screenBottom);
        shell.addView(screen, screenParams);

        if (activeTab != null) {
            shell.addView(createTabBar(activity, density, activeTab),
                    new LinearLayout.LayoutParams(-1, dp(activity, 66)));
        }
        return shell;
    }

    private static final class CrtScreenLayout extends FrameLayout {
        // Home and Settings are separate Activities; keep one sweep phase across both screens.
        private static final ValueAnimator SCAN_ANIMATOR = createScanAnimator();
        private static int scanningScreens;

        private final CrtBackgroundDrawable crtBg;
        private final ValueAnimator.AnimatorUpdateListener scanListener;
        private boolean scanning;

        CrtScreenLayout(Activity activity, CrtBackgroundDrawable crtBg) {
            super(activity);
            this.crtBg = crtBg;
            scanListener = animator -> crtBg.setSweepProgress((float) animator.getAnimatedValue());
            setBackground(crtBg);
            setForeground(crtOverlay(activity));
        }

        private static ValueAnimator createScanAnimator() {
            ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
            animator.setDuration(9000L);
            animator.setRepeatCount(ValueAnimator.INFINITE);
            animator.setRepeatMode(ValueAnimator.RESTART);
            animator.setInterpolator(new LinearInterpolator());
            return animator;
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            updateScanAnimation();
        }

        @Override
        protected void onDetachedFromWindow() {
            stopScanAnimation();
            super.onDetachedFromWindow();
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            updateScanAnimation();
        }

        @Override
        protected void onVisibilityChanged(View changedView, int visibility) {
            super.onVisibilityChanged(changedView, visibility);
            if (crtBg != null) updateScanAnimation();
        }

        private boolean shouldAnimate() {
            if (!isAttachedToWindow() || getWindowVisibility() != VISIBLE || !isShown()) {
                return false;
            }
            if (Build.VERSION.SDK_INT >= 26) {
                return ValueAnimator.areAnimatorsEnabled();
            }
            return Settings.Global.getFloat(getContext().getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f;
        }

        private void updateScanAnimation() {
            if (!shouldAnimate()) {
                stopScanAnimation();
                return;
            }
            if (scanning) return;

            scanning = true;
            scanningScreens++;
            SCAN_ANIMATOR.addUpdateListener(scanListener);
            if (!SCAN_ANIMATOR.isStarted()) SCAN_ANIMATOR.start();
            else if (SCAN_ANIMATOR.isPaused()) SCAN_ANIMATOR.resume();
            scanListener.onAnimationUpdate(SCAN_ANIMATOR);
        }

        private void stopScanAnimation() {
            if (!scanning) return;
            scanning = false;
            SCAN_ANIMATOR.removeUpdateListener(scanListener);
            if (--scanningScreens == 0) SCAN_ANIMATOR.pause();
            crtBg.setSweepProgress(-1f);
        }
    }

    private static View createTabBar(Activity activity, float density, Tab activeTab) {
        BitmapShader weather = createWeatherShader(density);
        LinearLayout bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.setBackground(new PipBoyTabBarDrawable(density, weather));

        int tabWidth = Math.min(dp(activity, 108),
                activity.getResources().getDisplayMetrics().widthPixels / Tab.values().length);
        for (Tab tab : Tab.values()) {
            PipBoyTabButton button = new PipBoyTabButton(activity, density, weather, tab.label, tab == activeTab);
            button.setOnClickListener(v -> openTab(activity, tab, activeTab));
            bar.addView(button, new LinearLayout.LayoutParams(tabWidth, -1));
        }
        return bar;
    }

    private static void openTab(Activity activity, Tab target, Tab current) {
        if (target == current)
            return;
        if (target == Tab.HOME) {
            Intent intent = new Intent(activity, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP
                            | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            activity.startActivity(intent);
            activity.finish();
            activity.overridePendingTransition(0, 0);
        } else {
            Intent intent = new Intent(activity, target == Tab.SETTINGS ? SettingsActivity.class : ModManagerActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            activity.startActivity(intent);
            if (current != Tab.HOME) activity.finish();
            activity.overridePendingTransition(0, 0);
        }
    }

    static void phosphorGlow(TextView view, boolean bright) {
        float radius = dpF(view, bright ? 3.5f : 1.5f);
        view.setShadowLayer(radius, 0f, 0f, bright ? AMBER_GLOW : AMBER_DIM_GLOW);
    }

    static GradientDrawable box(Activity activity, int fill, int stroke, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(activity, radiusDp));
        drawable.setStroke(dp(activity, 1), stroke);
        return drawable;
    }

    /** Square CRT frame: dark well inside a hairline border, no rounded Material track. */
    private static GradientDrawable transferFrame(Activity activity) {
        GradientDrawable frame = new GradientDrawable();
        frame.setColor(Color.argb(190, 8, 6, 3));
        frame.setStroke(dp(activity, 1), BORDER);
        return frame;
    }

    /** Crisp rectangular progress fill for transfers; replaces the platform's rounded bar. */
    static void styleTransferBar(Activity activity, ProgressBar bar) {
        int inset = Math.max(1, dp(activity, 1));
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(AMBER);
        ClipDrawable clip = new ClipDrawable(fill, Gravity.START, ClipDrawable.HORIZONTAL);
        LayerDrawable determinate = new LayerDrawable(new Drawable[] { transferFrame(activity), clip });
        determinate.setId(0, android.R.id.background);
        determinate.setId(1, android.R.id.progress);
        determinate.setLayerInset(1, inset, inset, inset, inset);
        // Unknown sizes still copy, so show a lit amber well instead of a Material sweep.
        GradientDrawable lit = new GradientDrawable();
        lit.setColor(Color.argb(90, 255, 182, 66));
        LayerDrawable indeterminate = new LayerDrawable(new Drawable[] { transferFrame(activity), lit });
        indeterminate.setLayerInset(1, inset, inset, inset, inset);
        bar.setProgressDrawable(determinate);
        bar.setIndeterminateDrawable(indeterminate);
        bar.setBackground(null);
    }

    static void styleButton(Activity activity, Button btn, boolean primary) {
        int restFill = primary ? Color.argb(58, 255, 182, 66) : Color.argb(24, 255, 182, 66);
        int restBorder = primary ? AMBER : BORDER;
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] { -android.R.attr.state_enabled },
                box(activity, Color.argb(10, 255, 182, 66), BORDER_DISABLED, 2));
        bg.addState(new int[] { android.R.attr.state_pressed }, box(activity, AMBER, AMBER, 2));
        bg.addState(new int[] { android.R.attr.state_focused },
                box(activity, Color.argb(92, 255, 182, 66), AMBER, 2));
        bg.addState(new int[0], box(activity, restFill, restBorder, 2));
        btn.setBackground(bg);
        btn.setTextColor(new ColorStateList(
                new int[][] {
                        new int[] { -android.R.attr.state_enabled },
                        new int[] { android.R.attr.state_pressed },
                        new int[0]
                },
                new int[] { AMBER_DISABLED, BG, AMBER }));
        btn.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        btn.setTextSize(15);
        btn.setLetterSpacing(0.05f);
        btn.setAllCaps(false);
        btn.setGravity(Gravity.CENTER);
        btn.setMinimumHeight(dp(activity, 48));
        int h = dp(activity, 14);
        int v = dp(activity, 10);
        btn.setPadding(h, v, h, v);
    }

    private static ColorStateList controlInk() {
        return new ColorStateList(
                new int[][] { new int[] { -android.R.attr.state_enabled }, new int[0] },
                new int[] { AMBER_DISABLED, AMBER });
    }

    static void styleInput(Activity activity, EditText input) {
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] { -android.R.attr.state_enabled }, box(activity, INPUT_BG, BORDER_DISABLED, 2));
        bg.addState(new int[] { android.R.attr.state_focused }, box(activity, INPUT_BG, AMBER, 2));
        bg.addState(new int[0], box(activity, INPUT_BG, BORDER, 2));
        input.setBackground(bg);
        input.setTextColor(controlInk());
        input.setHintTextColor(AMBER_DISABLED);
        input.setHighlightColor(Color.argb(80, 255, 182, 66));
        input.setTypeface(Typeface.MONOSPACE);
        if (Build.VERSION.SDK_INT >= 29) {
            GradientDrawable cursor = new GradientDrawable();
            cursor.setSize(dp(activity, 2), dp(activity, 18));
            cursor.setColor(AMBER);
            input.setTextCursorDrawable(cursor);
        }
        int p = dp(activity, 10);
        input.setPadding(p, p, p, p);
    }

    static void styleSwitch(Activity activity, Switch toggle) {
        toggle.setTextColor(controlInk());
        toggle.setTypeface(Typeface.MONOSPACE);
        toggle.setTextSize(14);
        toggle.setShowText(false);
        toggle.setSplitTrack(false);

        int width = dp(activity, 48);
        int height = dp(activity, 24);
        int inset = dp(activity, 3);
        int[] disabled = { -android.R.attr.state_enabled };
        int[] checked = { android.R.attr.state_checked };
        StateListDrawable trackStates = new StateListDrawable();
        trackStates.addState(disabled, switchTrack(activity, INPUT_BG, BORDER_DISABLED, width, height));
        trackStates.addState(checked, switchTrack(activity, Color.argb(72, 255, 182, 66), AMBER, width, height));
        trackStates.addState(new int[0], switchTrack(activity, INPUT_BG, BORDER, width, height));
        LayerDrawable track = new LayerDrawable(new Drawable[] { trackStates });
        // Switch uses track padding to keep the thumb inside the outline at both ends.
        track.setPadding(inset, inset, inset, inset);

        int thumbWidth = dp(activity, 18);
        int thumbHeight = height - 2 * inset;
        StateListDrawable thumb = new StateListDrawable();
        thumb.addState(disabled, switchThumb(activity, AMBER_DISABLED, thumbWidth, thumbHeight, inset));
        thumb.addState(checked, switchThumb(activity, AMBER, thumbWidth, thumbHeight, inset));
        thumb.addState(new int[0], switchThumb(activity, AMBER_DIM, thumbWidth, thumbHeight, inset));

        toggle.setTrackTintList(null);
        toggle.setThumbTintList(null);
        toggle.setTrackDrawable(track);
        toggle.setThumbDrawable(thumb);
        toggle.setSwitchMinWidth(width);
        toggle.setSwitchPadding(dp(activity, 12));
    }

    private static Drawable switchTrack(Activity activity, int fill, int stroke, int width, int height) {
        GradientDrawable track = box(activity, fill, stroke, 2);
        track.setSize(width, height);
        return track;
    }

    private static Drawable switchThumb(Activity activity, int fill, int width, int height, int inset) {
        GradientDrawable thumb = new GradientDrawable();
        thumb.setCornerRadius(dp(activity, 1));
        thumb.setColor(fill);
        thumb.setSize(width, height);
        return new InsetDrawable(thumb, 0, inset, 0, inset);
    }

    void page(String title) {
        page(title, false);
    }

    void page(String title, boolean centered) {
        // Every page is the launcher process: the first one to open starts the log, whether the
        // process was restored on Home, Settings or the Mod Manager.
        LaunchLog.beginLauncher(this);
        styleWindow(this);
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        root = body = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFocusableInTouchMode(true);
        if (Build.VERSION.SDK_INT >= 26)
            root.setDefaultFocusHighlightEnabled(false);
        if (centered)
            root.setGravity(Gravity.CENTER_VERTICAL);
        int pad = dp(18);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);
        setContentView(wrapPipBoyScreen(this, scroll, activeTab()));
        root.requestFocus();
        setTitle(title);

        if (activeTab() == Tab.HOME) {
            TextView tag = label("[ FALLOUT: NEW VEGAS ]");
            tag.setTextSize(13);
            tag.setTextColor(AMBER_DIM);
            tag.setTypeface(Typeface.MONOSPACE);
            tag.setLetterSpacing(0.12f);
            phosphorGlow(tag, false);
        }

        TextView heading = label(title.toUpperCase(Locale.ROOT));
        heading.setTextSize(28);
        heading.setTextColor(AMBER);
        heading.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        heading.setLetterSpacing(0.06f);
        phosphorGlow(heading, true);
        if (Build.VERSION.SDK_INT >= 28)
            heading.setAccessibilityHeading(true);

        View rule = new View(this);
        rule.setBackground(new PipBoyRuleDrawable(getResources().getDisplayMetrics().density, AMBER, true));
        LinearLayout.LayoutParams ruleParams = new LinearLayout.LayoutParams(-1, dp(7));
        ruleParams.topMargin = dp(4);
        ruleParams.bottomMargin = dp(6);
        root.addView(rule, ruleParams);
    }

    void section(String title) {
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setBackground(new PipBoyPanelDrawable(getResources().getDisplayMetrics().density));
        int pad = dp(14);
        body.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams placement = new LinearLayout.LayoutParams(-1, -2);
        placement.topMargin = dp(12);
        root.addView(body, placement);

        TextView heading = label("[ " + title.toUpperCase(Locale.ROOT) + " ]");
        heading.setTextSize(14);
        heading.setTextColor(AMBER);
        heading.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        heading.setLetterSpacing(0.08f);
        phosphorGlow(heading, true);
        if (Build.VERSION.SDK_INT >= 28)
            heading.setAccessibilityHeading(true);
        heading.setPadding(0, 0, 0, dp(4));

        View divider = new View(this);
        divider.setBackground(new PipBoyRuleDrawable(getResources().getDisplayMetrics().density, BORDER, false));
        LinearLayout.LayoutParams divParams = new LinearLayout.LayoutParams(-1, dp(5));
        divParams.bottomMargin = dp(8);
        body.addView(divider, divParams);
    }

    TextView label(String text) {
        TextView value = new TextView(this);
        value.setText(text);
        value.setTextColor(AMBER_DIM);
        value.setTextSize(14);
        value.setLineSpacing(0f, 1.2f);
        phosphorGlow(value, false);
        body.addView(value);
        return value;
    }

    Button button(String text, Runnable click) {
        return addButton(text, click, false);
    }

    final class ImportProgress {
        private final ProgressBar bar;
        private final TextView amount;

        ImportProgress() {
            bar = new ProgressBar(Page.this, null, android.R.attr.progressBarStyleHorizontal);
            bar.setMax(1000);
            bar.setContentDescription("Game import progress");
            styleTransferBar(Page.this, bar);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(14));
            params.topMargin = dp(6);
            body.addView(bar, params);
            amount = transferText();
            show(null);
        }

        void show(GameImport.Progress progress) {
            bar.setVisibility(progress == null ? View.GONE : View.VISIBLE);
            long total = progress == null ? GameImport.Progress.CHECKING : progress.totalBytes;
            if (total == GameImport.Progress.CHECKING || total == 0) {
                bar.setIndeterminate(true);
                amount.setVisibility(View.GONE);
                return;
            }
            long copied = progress.copiedBytes;
            bar.setIndeterminate(total < 0);
            if (total > 0) bar.setProgress((int) Math.min(1000, copied * 1000.0 / total));
            showStatus(amount, GameImport.transfer(total, copied));
        }
    }

    /** Amber transfer readout: monospace so live counters don't jitter as digits change. */
    private TextView transferText() {
        TextView value = label("");
        value.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        value.setTextColor(AMBER);
        value.setLetterSpacing(0.04f);
        value.setPadding(0, dp(6), 0, 0);
        phosphorGlow(value, true);
        return value;
    }

    /** A status line that stays out of the layout until it has something to say. */
    TextView statusLabel() {
        TextView value = label("");
        value.setVisibility(View.GONE);
        value.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        return value;
    }

    /** Shows a status message, or hides the line and its padding when the message is empty. */
    static void showStatus(TextView view, String message) {
        if (!message.contentEquals(view.getText())) view.setText(message);
        view.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
    }

    Button primaryButton(String text, Runnable click) {
        return addButton(text, click, true);
    }

    /** A horizontal line of equal-height buttons for related actions. */
    LinearLayout buttonRow() {
        LinearLayout row = new EqualHeightRow(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        body.addView(row, lp);
        return row;
    }

    /** Adds a button that shares its row evenly with its visible siblings. */
    Button rowButton(LinearLayout row, String text, Runnable click) {
        Button btn = new PipBoyButton(this, false);
        btn.setText(text);
        btn.setTextSize(13.5f);
        btn.setLetterSpacing(0.02f);
        btn.setPadding(dp(8), dp(10), dp(8), dp(10));
        btn.setOnClickListener(v -> click.run());
        row.addView(btn, new LinearLayout.LayoutParams(0, -2, 1f));
        return btn;
    }

    private Button addButton(String text, Runnable click, boolean primary) {
        Button btn = new PipBoyButton(this, primary);
        btn.setText(text);
        btn.setOnClickListener(v -> click.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        body.addView(btn, lp);
        return btn;
    }

    private static final class PipBoyButton extends Button {
        private final boolean styled;

        PipBoyButton(Activity activity, boolean primary) {
            super(activity);
            styleButton(activity, this, primary);
            styled = true;
            updateGlow();
        }

        @Override
        protected void drawableStateChanged() {
            super.drawableStateChanged();
            if (styled) updateGlow();
        }

        private void updateGlow() {
            boolean glow = isEnabled() && !isPressed();
            if (glow && getShadowColor() != AMBER_DIM_GLOW) {
                phosphorGlow(this, false);
            } else if (!glow && getShadowRadius() != 0f) {
                setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT);
            }
        }
    }

    private static final class EqualHeightRow extends LinearLayout {
        EqualHeightRow(Activity activity) {
            super(activity);
            setOrientation(HORIZONTAL);
            setBaselineAligned(false);
            GradientDrawable gap = new GradientDrawable();
            gap.setSize(dp(activity, 8), 0);
            gap.setColor(Color.TRANSPARENT);
            setDividerDrawable(gap);
            setShowDividers(SHOW_DIVIDER_MIDDLE);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            // Measure at the final weighted widths first, so labels can wrap without clipping.
            int tallest = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                if (child.getVisibility() != GONE) tallest = Math.max(tallest, child.getMeasuredHeight());
            }
            int height = MeasureSpec.makeMeasureSpec(tallest, MeasureSpec.EXACTLY);
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                if (child.getVisibility() != GONE && child.getMeasuredHeight() != tallest) {
                    int width = MeasureSpec.makeMeasureSpec(child.getMeasuredWidth(), MeasureSpec.EXACTLY);
                    child.measure(width, height);
                }
            }
        }
    }

    static AlertDialog.Builder dialogBuilder(Activity activity, String title) {
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.VERTICAL);
        TextView heading = new TextView(activity);
        heading.setText("[ " + title.toUpperCase(Locale.ROOT) + " ]");
        heading.setTextSize(14);
        heading.setTextColor(AMBER);
        heading.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        heading.setLetterSpacing(0.08f);
        heading.setPadding(dp(activity, 20), dp(activity, 16), dp(activity, 20), dp(activity, 8));
        phosphorGlow(heading, true);
        header.addView(heading);
        View divider = new View(activity);
        divider.setBackground(new PipBoyRuleDrawable(activity.getResources().getDisplayMetrics().density, BORDER, false));
        LinearLayout.LayoutParams divParams = new LinearLayout.LayoutParams(-1, dp(activity, 5));
        divParams.leftMargin = dp(activity, 14);
        divParams.rightMargin = dp(activity, 14);
        header.addView(divider, divParams);
        return new AlertDialog.Builder(activity, DIALOG_THEME).setCustomTitle(header);
    }

    static AlertDialog showDialog(Activity activity, AlertDialog.Builder builder) {
        AlertDialog dialog = builder.create();
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(
                    new CrtBackgroundDrawable(activity.getResources().getDisplayMetrics().density, true));
        }
        View message = dialog.findViewById(android.R.id.message);
        if (message instanceof TextView) {
            TextView tv = (TextView) message;
            tv.setTextColor(AMBER_DIM);
            tv.setTextSize(13);
            tv.setLineSpacing(0f, 1.2f);
            phosphorGlow(tv, false);
        }
        ListView list = dialog.getListView();
        if (list != null) {
            list.setDivider(new ColorDrawable(BORDER));
            list.setDividerHeight(dp(activity, 1));
        }
        for (int which : new int[] { AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE,
                AlertDialog.BUTTON_NEUTRAL }) {
            Button btn = dialog.getButton(which);
            if (btn == null)
                continue;
            styleButton(activity, btn, which == AlertDialog.BUTTON_POSITIVE);
            btn.setMinimumHeight(dp(activity, 44));
            btn.setTextSize(13);
            if (btn.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) btn.getLayoutParams();
                int m = dp(activity, 6);
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                lp.setMargins(m, m, m, m);
                btn.setLayoutParams(lp);
            }
            if (btn.getParent() instanceof ViewGroup) {
                ViewGroup bar = (ViewGroup) btn.getParent();
                bar.setBackgroundColor(Color.TRANSPARENT);
                bar.setClipChildren(false);
                bar.setClipToPadding(false);
                bar.setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 12));
                if (bar.getParent() instanceof ViewGroup) {
                    ViewGroup panel = (ViewGroup) bar.getParent();
                    panel.setBackgroundColor(Color.TRANSPARENT);
                    panel.setClipChildren(false);
                    panel.setClipToPadding(false);
                }
            }
        }
        return dialog;
    }

    static AlertDialog showChoices(Activity activity, String title, String[] items,
            DialogInterface.OnClickListener onPick) {
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(activity, android.R.layout.simple_list_item_1, items) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView row = (TextView) super.getView(position, convertView, parent);
                row.setTextColor(AMBER);
                row.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                row.setTextSize(14);
                row.setMinHeight(dp(activity, 48));
                int h = dp(activity, 20);
                int v = dp(activity, 14);
                row.setPadding(h, v, h, v);
                phosphorGlow(row, true);
                StateListDrawable bg = new StateListDrawable();
                bg.addState(new int[] { android.R.attr.state_pressed },
                        new ColorDrawable(Color.argb(64, 255, 182, 66)));
                bg.addState(new int[0], new ColorDrawable(Color.TRANSPARENT));
                row.setBackground(bg);
                return row;
            }
        };
        return showDialog(activity,
                dialogBuilder(activity, title).setAdapter(adapter, onPick).setNegativeButton("Cancel", null));
    }

    private static BitmapShader createScanlineShader(float density) {
        int pitch = Math.max(3, Math.round(density * 1.6f));
        Bitmap tile = Bitmap.createBitmap(1, pitch, Bitmap.Config.ARGB_8888);
        int bright = Color.argb(5, 255, 195, 80);
        int dark = Color.argb(12, 0, 0, 0);
        for (int y = 0; y < pitch; y++) {
            tile.setPixel(0, y, y < pitch / 2 ? bright : dark);
        }
        return new BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
    }

    /** Radial CRT phosphor glow background with subtle scanlines (also used by dialogs). */
    private static final class CrtBackgroundDrawable extends Drawable {
        private final float density;
        private final boolean dialogFrame;
        // The narrow dark ramp otherwise quantizes into visible rings on 8-bit surfaces.
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
        private final Paint scanPaint = new Paint();
        private final Paint sweepPaint = new Paint(Paint.DITHER_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private float bandHeight;
        private float sweepProgress = -1f;

        CrtBackgroundDrawable(float density, boolean dialogFrame) {
            this.density = density;
            this.dialogFrame = dialogFrame;
            scanPaint.setShader(createScanlineShader(density));
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(Math.max(1f, density));
            borderPaint.setColor(AMBER);
        }

        void setSweepProgress(float progress) {
            if (this.sweepProgress != progress) {
                this.sweepProgress = progress;
                invalidateSelf();
            }
        }

        @Override
        protected void onBoundsChange(Rect bounds) {
            super.onBoundsChange(bounds);
            rect.set(bounds);
            if (bounds.width() <= 0 || bounds.height() <= 0)
                return;
            float cx = bounds.centerX();
            float cy = bounds.top + bounds.height() * 0.44f;
            float radius = Math.max(bounds.width(), bounds.height()) * 0.72f;
            glowPaint.setShader(new RadialGradient(
                    cx, cy, Math.max(1f, radius),
                    new int[] { CRT_CENTER, CRT_MID, CRT_EDGE },
                    new float[] { 0f, 0.58f, 1f },
                    Shader.TileMode.CLAMP));
            if (!dialogFrame) {
                bandHeight = Math.max(96f * density, bounds.height() * 0.22f);
                sweepPaint.setShader(new LinearGradient(
                        0f, 0f, 0f, bandHeight,
                        new int[] {
                                Color.TRANSPARENT,
                                Color.argb(5, 255, 182, 66),
                                Color.argb(12, 255, 186, 70),
                                Color.argb(18, 255, 194, 78),
                                Color.argb(20, 255, 198, 82),
                                Color.TRANSPARENT
                        },
                        new float[] { 0f, 0.55f, 0.82f, 0.92f, 0.97f, 1f },
                        Shader.TileMode.CLAMP));
            }
        }

        @Override
        public void draw(Canvas canvas) {
            if (rect.width() <= 0 || rect.height() <= 0)
                return;
            if (dialogFrame) {
                float r = 2f * density;
                canvas.drawRoundRect(rect, r, r, glowPaint);
                canvas.drawRoundRect(rect, r, r, scanPaint);
                float inset = borderPaint.getStrokeWidth() * 0.5f;
                RectF strokeRect = new RectF(rect.left + inset, rect.top + inset,
                        rect.right - inset, rect.bottom - inset);
                canvas.drawRoundRect(strokeRect, r, r, borderPaint);
            } else {
                canvas.drawRect(rect, glowPaint);
                if (sweepProgress >= 0f && bandHeight > 0f) {
                    float travel = rect.height() + bandHeight;
                    float y = rect.top - bandHeight + sweepProgress * travel;
                    canvas.save();
                    canvas.clipRect(rect);
                    canvas.translate(0f, y);
                    canvas.drawRect(rect.left, 0f, rect.right, bandHeight, sweepPaint);
                    canvas.restore();
                }
                canvas.drawRect(rect, scanPaint);
            }
        }

        @Override public void setAlpha(int alpha) {
            glowPaint.setAlpha(alpha);
            scanPaint.setAlpha(alpha);
            sweepPaint.setAlpha(alpha);
        }

        @Override public void setColorFilter(ColorFilter colorFilter) {
            glowPaint.setColorFilter(colorFilter);
            scanPaint.setColorFilter(colorFilter);
            sweepPaint.setColorFilter(colorFilter);
        }

        @Override public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /** Full-screen CRT foreground: vignette and curved glass sheen. Scanlines stay behind the UI. */
    private static final class CrtOverlayDrawable extends Drawable {
        private final float density;
        private final Paint vignettePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
        private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
        private final Paint innerRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint specularEdgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final RectF innerRect = new RectF();

        CrtOverlayDrawable(float density) {
            this.density = density;
            innerRimPaint.setStyle(Paint.Style.STROKE);
            innerRimPaint.setStrokeWidth(3f * density);
            innerRimPaint.setColor(Color.argb(135, 0, 0, 0));

            specularEdgePaint.setStyle(Paint.Style.STROKE);
            specularEdgePaint.setStrokeWidth(1f * density);
            specularEdgePaint.setColor(Color.argb(26, 255, 226, 170));
        }

        @Override
        protected void onBoundsChange(Rect bounds) {
            super.onBoundsChange(bounds);
            rect.set(bounds);
            if (bounds.width() <= 0 || bounds.height() <= 0)
                return;
            float w = bounds.width();
            float h = bounds.height();
            float radius = (float) Math.hypot(w * 0.56f, h * 0.56f);
            vignettePaint.setShader(new RadialGradient(
                    bounds.centerX(), bounds.centerY(), Math.max(1f, radius),
                    new int[] {
                            Color.TRANSPARENT,
                            Color.argb(18, 0, 0, 0),
                            Color.argb(72, 0, 0, 0),
                            Color.argb(158, 0, 0, 0)
                    },
                    new float[] { 0f, 0.55f, 0.82f, 1f },
                    Shader.TileMode.CLAMP));

            sheenPaint.setShader(new LinearGradient(
                    bounds.left, bounds.top,
                    bounds.left + w * 0.65f, bounds.top + h * 0.42f,
                    new int[] {
                            Color.argb(20, 255, 232, 185),
                            Color.argb(6, 255, 220, 160),
                            Color.TRANSPARENT
                    },
                    new float[] { 0f, 0.35f, 1f },
                    Shader.TileMode.CLAMP));

            float inset = innerRimPaint.getStrokeWidth() * 0.5f;
            innerRect.set(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset);
        }

        @Override
        public void draw(Canvas canvas) {
            if (rect.width() <= 0 || rect.height() <= 0)
                return;
            canvas.drawRect(rect, vignettePaint);
            canvas.drawRect(rect, sheenPaint);
            float r = 10f * density;
            canvas.drawRoundRect(innerRect, r, r, innerRimPaint);
            canvas.drawLine(rect.left + r, rect.top + density, rect.right - r, rect.top + density, specularEdgePaint);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter colorFilter) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    private static BitmapShader createWeatherShader(float density) {
        int w = 128;
        int h = 64;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        int seed = 0x5A17C0DE;

        // Cast-metal / Bakelite grain + soft grime blotches
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                seed = seed * 1664525 + 1013904223;
                int n1 = (seed >>> 24) & 0xFF;
                int n2 = (seed >>> 16) & 0xFF;
                int blotch = (((x * 7 + y * 13) ^ (x * 3 - y * 5)) & 31);
                int c = 0;
                if (n1 < 95) {
                    int a = 12 + (n2 % 24) + (blotch < 8 ? 10 : 0);
                    c = Color.argb(a, 10, 9, 6);
                } else if (n1 > 215) {
                    int a = 8 + (n2 % 16);
                    c = Color.argb(a, 220, 205, 165);
                } else if (blotch < 6) {
                    c = Color.argb(14, 24, 18, 10);
                }
                if (c != 0)
                    bmp.setPixel(x, y, c);
            }
        }

        // Brushed horizontal micro-scratches
        for (int i = 0; i < 38; i++) {
            seed = seed * 1664525 + 1013904223;
            int sx = ((seed >>> 16) & 0x7FFF) % w;
            int sy = ((seed >>> 8) & 0x7FFF) % h;
            int len = 5 + (((seed >>> 24) & 0xFF) % 20);
            boolean bright = (i & 1) == 0;
            int col = bright ? Color.argb(18, 210, 198, 160) : Color.argb(26, 12, 10, 7);
            for (int dx = 0; dx < len; dx++) {
                int px = (sx + dx) % w;
                int py = (sy + (dx / 12)) % h;
                bmp.setPixel(px, py, col);
            }
        }

        BitmapShader shader = new BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
        android.graphics.Matrix m = new android.graphics.Matrix();
        float scale = Math.max(1f, density * 0.55f);
        m.setScale(scale, scale);
        shader.setLocalMatrix(m);
        return shader;
    }

    /** Pip-Boy Model 3000 outer gunmetal housing framing the recessed CRT tube. */
    private static final class PipBoyBezelDrawable extends Drawable {
        private final float density;
        private final int side, top, screenBottom, cornerRadius;
        private final boolean hasTabs;
        private final Paint metalPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint socketShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint socketHighlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint screwPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint screwSlotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF boundsF = new RectF();
        private final RectF socketF = new RectF();

        PipBoyBezelDrawable(float density, int side, int top, int screenBottom, int cornerRadius, boolean hasTabs) {
            this.density = density;
            this.side = side;
            this.top = top;
            this.screenBottom = screenBottom;
            this.cornerRadius = cornerRadius;
            this.hasTabs = hasTabs;

            rimPaint.setStyle(Paint.Style.STROKE);
            rimPaint.setStrokeWidth(Math.max(1f, density));
            rimPaint.setColor(Color.rgb(46, 46, 50));

            socketShadowPaint.setStyle(Paint.Style.STROKE);
            socketShadowPaint.setStrokeWidth(2.5f * density);
            socketShadowPaint.setColor(Color.rgb(5, 5, 6));

            socketHighlightPaint.setStyle(Paint.Style.STROKE);
            socketHighlightPaint.setStrokeWidth(1f * density);
            socketHighlightPaint.setColor(Color.rgb(56, 53, 46));

            screwPaint.setColor(Color.rgb(38, 38, 42));
            screwSlotPaint.setColor(Color.rgb(10, 10, 12));
            screwSlotPaint.setStrokeWidth(Math.max(1f, 0.9f * density));
        }

        @Override
        protected void onBoundsChange(Rect bounds) {
            super.onBoundsChange(bounds);
            boundsF.set(bounds);
            if (bounds.width() <= 0 || bounds.height() <= 0)
                return;
            metalPaint.setShader(new LinearGradient(
                    bounds.left, bounds.top, bounds.right, bounds.bottom,
                    BEZEL_TOP, BEZEL_BOTTOM, Shader.TileMode.CLAMP));
            float pad = 1.5f * density;
            float tabH = hasTabs ? 66f * density : 0f;
            socketF.set(bounds.left + side - pad, bounds.top + top - pad,
                    bounds.right - side + pad, bounds.bottom - tabH - screenBottom + pad);
        }

        @Override
        public void draw(Canvas canvas) {
            if (boundsF.width() <= 0 || boundsF.height() <= 0)
                return;
            canvas.drawRect(boundsF, metalPaint);
            float rimInset = rimPaint.getStrokeWidth() * 0.5f;
            canvas.drawRect(boundsF.left + rimInset, boundsF.top + rimInset,
                    boundsF.right - rimInset, boundsF.bottom - rimInset, rimPaint);

            float sr = cornerRadius + 1.5f * density;
            canvas.drawRoundRect(socketF, sr, sr, socketHighlightPaint);
            canvas.drawRoundRect(socketF, sr, sr, socketShadowPaint);

            float screwOffset = 4.5f * density;
            drawScrew(canvas, boundsF.left + screwOffset, boundsF.top + screwOffset, 0.6f);
            drawScrew(canvas, boundsF.right - screwOffset, boundsF.top + screwOffset, -0.5f);
            if (!hasTabs) {
                drawScrew(canvas, boundsF.left + screwOffset, boundsF.bottom - screwOffset, -0.7f);
                drawScrew(canvas, boundsF.right - screwOffset, boundsF.bottom - screwOffset, 0.4f);
            }
        }

        private void drawScrew(Canvas canvas, float cx, float cy, float angleRad) {
            float r = 2.1f * density;
            canvas.drawCircle(cx, cy, r, screwPaint);
            canvas.drawCircle(cx, cy, r, rimPaint);
            float dx = (float) Math.cos(angleRad) * (r * 0.72f);
            float dy = (float) Math.sin(angleRad) * (r * 0.72f);
            canvas.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, screwSlotPaint);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter colorFilter) {}
        @Override public int getOpacity() { return PixelFormat.OPAQUE; }
    }

    /** Weathered olive-khaki Pip-Boy 3000 control plate with soft bevel lip and grime grain. */
    private static final class PipBoyTabBarDrawable extends Drawable {
        private final float density;
        private final Paint upperPlatePaint = new Paint();
        private final Paint sideVignettePaint = new Paint();
        private final Paint lowerCasingPaint = new Paint();
        private final Paint grainPlatePaint = new Paint();
        private final Paint grainLowerPaint = new Paint();
        private final Paint seamPaint = new Paint();
        private final Paint lipPaint = new Paint();
        private final Paint ledgeShadowPaint = new Paint();
        private final Paint rivetGrimePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rivetPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rivetRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rivetSlotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF boundsF = new RectF();
        private float ledgeY;

        PipBoyTabBarDrawable(float density, BitmapShader weatherShader) {
            this.density = density;

            grainPlatePaint.setShader(weatherShader);
            grainPlatePaint.setAlpha(185);
            grainLowerPaint.setShader(weatherShader);
            grainLowerPaint.setAlpha(95);

            seamPaint.setColor(Color.rgb(7, 8, 7));
            seamPaint.setStrokeWidth(1.5f * density);

            lipPaint.setStrokeWidth(1.0f * density);

            ledgeShadowPaint.setColor(Color.argb(210, 6, 7, 5));
            ledgeShadowPaint.setStrokeWidth(2.2f * density);

            rivetGrimePaint.setColor(Color.argb(95, 12, 10, 6));
            rivetPaint.setColor(Color.rgb(44, 42, 34));
            rivetRimPaint.setStyle(Paint.Style.STROKE);
            rivetRimPaint.setStrokeWidth(Math.max(1f, density));
            rivetRimPaint.setColor(Color.rgb(92, 86, 64));
            rivetSlotPaint.setColor(Color.rgb(12, 11, 9));
            rivetSlotPaint.setStrokeWidth(Math.max(1f, 0.9f * density));
        }

        @Override
        protected void onBoundsChange(Rect bounds) {
            super.onBoundsChange(bounds);
            boundsF.set(bounds);
            if (bounds.width() <= 0 || bounds.height() <= 0)
                return;
            ledgeY = bounds.top + bounds.height() * 0.62f;

            upperPlatePaint.setShader(new LinearGradient(
                    0f, bounds.top, 0f, ledgeY,
                    new int[] {
                            Color.rgb(80, 72, 48),
                            Color.rgb(70, 63, 42),
                            Color.rgb(48, 44, 30),
                            Color.rgb(26, 24, 18)
                    },
                    new float[] { 0f, 0.45f, 0.84f, 1f },
                    Shader.TileMode.CLAMP));

            sideVignettePaint.setShader(new LinearGradient(
                    bounds.left, 0f, bounds.right, 0f,
                    new int[] {
                            Color.argb(175, 10, 11, 9),
                            Color.TRANSPARENT,
                            Color.TRANSPARENT,
                            Color.argb(175, 10, 11, 9)
                    },
                    new float[] { 0f, 0.14f, 0.86f, 1f },
                    Shader.TileMode.CLAMP));

            lipPaint.setShader(new LinearGradient(
                    bounds.left, 0f, bounds.right, 0f,
                    new int[] {
                            Color.TRANSPARENT,
                            Color.argb(95, 146, 134, 96),
                            Color.argb(95, 146, 134, 96),
                            Color.TRANSPARENT
                    },
                    new float[] { 0f, 0.14f, 0.86f, 1f },
                    Shader.TileMode.CLAMP));

            lowerCasingPaint.setShader(new LinearGradient(
                    0f, ledgeY, 0f, bounds.bottom,
                    new int[] {
                            Color.rgb(22, 24, 18),
                            Color.rgb(15, 17, 14),
                            Color.rgb(10, 11, 10)
                    },
                    new float[] { 0f, 0.4f, 1f },
                    Shader.TileMode.CLAMP));
        }

        @Override
        public void draw(Canvas canvas) {
            if (boundsF.width() <= 0 || boundsF.height() <= 0)
                return;

            canvas.drawRect(boundsF.left, boundsF.top, boundsF.right, ledgeY, upperPlatePaint);

            float lipY = boundsF.top + 2.0f * density;
            canvas.drawLine(boundsF.left, lipY, boundsF.right, lipY, lipPaint);

            canvas.drawRect(boundsF.left, boundsF.top, boundsF.right, ledgeY, grainPlatePaint);
            canvas.drawRect(boundsF.left, boundsF.top, boundsF.right, ledgeY, sideVignettePaint);

            canvas.drawRect(boundsF.left, ledgeY, boundsF.right, boundsF.bottom, lowerCasingPaint);
            canvas.drawRect(boundsF.left, ledgeY, boundsF.right, boundsF.bottom, grainLowerPaint);

            float topSeamY = boundsF.top + 0.75f * density;
            canvas.drawLine(boundsF.left, topSeamY, boundsF.right, topSeamY, seamPaint);
            canvas.drawLine(boundsF.left, ledgeY, boundsF.right, ledgeY, ledgeShadowPaint);

            float rx = 16f * density;
            float ry = boundsF.top + (ledgeY - boundsF.top) * 0.56f;
            drawRivet(canvas, boundsF.left + rx, ry, -0.55f);
            drawRivet(canvas, boundsF.right - rx, ry, 0.45f);
        }

        private void drawRivet(Canvas canvas, float cx, float cy, float angleRad) {
            float r = 2.3f * density;
            canvas.drawCircle(cx, cy + 0.6f * density, r * 1.9f, rivetGrimePaint);
            canvas.drawCircle(cx, cy, r, rivetPaint);
            canvas.drawCircle(cx, cy, r, rivetRimPaint);
            float dx = (float) Math.cos(angleRad) * (r * 0.7f);
            float dy = (float) Math.sin(angleRad) * (r * 0.7f);
            canvas.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, rivetSlotPaint);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter colorFilter) {}
        @Override public int getOpacity() { return PixelFormat.OPAQUE; }
    }

    /** Tactile weathered Pip-Boy 3000 tab button: stenciled label + textured cast collar & dome. */
    private static final class PipBoyTabButton extends View {
        private final float density;
        private final String title;
        private final boolean active;
        private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint labelWearPaint = new Paint();
        private final Paint socketGrimePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint collarGrainPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint outerLipArcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint innerWallPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint innerBottomCatchPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint seamPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint domePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint domeGrainPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint domeRefractPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint domeRimVignettePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint domeReflectPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint focusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        private final Path collarPath = new Path();
        private final RectF outerLipRect = new RectF();
        private final RectF innerCatchRect = new RectF();
        private final RectF labelStripRect = new RectF();
        private final RectF focusRect = new RectF();
        private float cx, cy, ringR, domeR;

        PipBoyTabButton(Activity activity, float density, BitmapShader weatherShader, String title, boolean active) {
            super(activity);
            this.density = density;
            this.title = title;
            this.active = active;

            setClickable(true);
            setFocusable(true);
            setSelected(active);
            setContentDescription(title);

            labelPaint.setTypeface(Typeface.SANS_SERIF);
            labelPaint.setFakeBoldText(true);
            labelPaint.setTextSize(12f * density);
            labelPaint.setTextScaleX(0.78f);
            labelPaint.setLetterSpacing(0.06f);
            labelPaint.setTextAlign(Paint.Align.CENTER);
            labelPaint.setColor(active ? Color.rgb(246, 226, 114) : Color.rgb(220, 200, 108));
            labelPaint.setShadowLayer(1.2f * density, 0f, 0.9f * density, Color.rgb(16, 15, 10));

            labelWearPaint.setShader(weatherShader);
            labelWearPaint.setAlpha(65);

            collarGrainPaint.setShader(weatherShader);
            collarGrainPaint.setAlpha(110);

            domeGrainPaint.setShader(weatherShader);
            domeGrainPaint.setAlpha(active ? 42 : 95);

            outerLipArcPaint.setStyle(Paint.Style.STROKE);
            outerLipArcPaint.setStrokeCap(Paint.Cap.ROUND);
            outerLipArcPaint.setStrokeWidth(1.6f * density);
            outerLipArcPaint.setColor(active
                    ? Color.argb(185, 255, 232, 182)
                    : Color.argb(145, 212, 196, 154));

            innerWallPaint.setStyle(Paint.Style.STROKE);
            innerWallPaint.setStrokeWidth(2.4f * density);
            innerWallPaint.setColor(active
                    ? Color.argb(165, 240, 136, 46)
                    : Color.argb(170, 26, 20, 15));

            innerBottomCatchPaint.setStyle(Paint.Style.STROKE);
            innerBottomCatchPaint.setStrokeCap(Paint.Cap.ROUND);
            innerBottomCatchPaint.setStrokeWidth(1.2f * density);
            innerBottomCatchPaint.setColor(Color.argb(72, 146, 128, 96));

            seamPaint.setStyle(Paint.Style.STROKE);
            seamPaint.setStrokeWidth(1.2f * density);
            seamPaint.setColor(Color.rgb(18, 11, 7));

            domeRefractPaint.setStyle(Paint.Style.STROKE);
            domeRefractPaint.setStrokeWidth(1.1f * density);
            domeRefractPaint.setColor(Color.argb(52, 255, 224, 118));

            domeRimVignettePaint.setStyle(Paint.Style.STROKE);
            domeRimVignettePaint.setStrokeWidth(1.8f * density);
            domeRimVignettePaint.setColor(active
                    ? Color.argb(115, 130, 38, 8)
                    : Color.argb(155, 16, 8, 4));

            pressPaint.setColor(Color.argb(46, 255, 195, 90));

            focusPaint.setStyle(Paint.Style.STROKE);
            focusPaint.setStrokeWidth(1.5f * density);
            focusPaint.setColor(AMBER);
        }

        @Override
        protected void drawableStateChanged() {
            super.drawableStateChanged();
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (w <= 0 || h <= 0)
                return;

            cx = w * 0.5f;
            cy = 42.5f * density;
            ringR = 17f * density;
            domeR = 11.2f * density;

            labelStripRect.set(cx - 38f * density, 4f * density, cx + 38f * density, 19f * density);

            socketGrimePaint.setShader(new RadialGradient(
                    cx, cy + 1.2f * density, ringR + 4.5f * density,
                    new int[] {
                            Color.argb(215, 6, 6, 5),
                            Color.argb(165, 10, 9, 7),
                            Color.TRANSPARENT
                    },
                    new float[] { 0.65f, 0.84f, 1f },
                    Shader.TileMode.CLAMP));

            collarPath.reset();
            collarPath.setFillType(Path.FillType.EVEN_ODD);
            collarPath.addCircle(cx, cy, ringR, Path.Direction.CW);
            collarPath.addCircle(cx, cy, domeR, Path.Direction.CW);

            float lipInset = 2.2f * density;
            outerLipRect.set(cx - ringR + lipInset, cy - ringR + lipInset,
                    cx + ringR - lipInset, cy + ringR - lipInset);
            float innerCatchR = domeR + 1.3f * density;
            innerCatchRect.set(cx - innerCatchR, cy - innerCatchR, cx + innerCatchR, cy + innerCatchR);

            if (active) {
                glowPaint.setShader(new RadialGradient(
                        cx, cy, ringR * 1.85f,
                        new int[] {
                                Color.argb(140, 255, 148, 24),
                                Color.argb(46, 232, 92, 12),
                                Color.TRANSPARENT
                        },
                        new float[] { 0.35f, 0.68f, 1f },
                        Shader.TileMode.CLAMP));

                ringPaint.setShader(new LinearGradient(
                        cx - ringR * 0.5f, cy - ringR, cx + ringR * 0.5f, cy + ringR,
                        new int[] {
                                Color.rgb(214, 184, 132),
                                Color.rgb(122, 98, 66),
                                Color.rgb(34, 28, 20)
                        },
                        new float[] { 0f, 0.52f, 1f },
                        Shader.TileMode.CLAMP));

                domePaint.setShader(new RadialGradient(
                        cx - 0.6f * density, cy - 0.6f * density, domeR,
                        new int[] {
                                Color.rgb(255, 240, 88),
                                Color.rgb(255, 162, 36),
                                Color.rgb(206, 66, 14)
                        },
                        new float[] { 0f, 0.6f, 1f },
                        Shader.TileMode.CLAMP));
            } else {
                ringPaint.setShader(new LinearGradient(
                        cx - ringR * 0.5f, cy - ringR, cx + ringR * 0.5f, cy + ringR,
                        new int[] {
                                Color.rgb(144, 132, 100),
                                Color.rgb(78, 71, 52),
                                Color.rgb(24, 22, 17)
                        },
                        new float[] { 0f, 0.5f, 1f },
                        Shader.TileMode.CLAMP));

                domePaint.setShader(new RadialGradient(
                        cx - 0.8f * density, cy - 1.2f * density, domeR,
                        new int[] {
                                Color.rgb(110, 58, 29),
                                Color.rgb(80, 38, 18),
                                Color.rgb(38, 18, 9)
                        },
                        new float[] { 0f, 0.62f, 1f },
                        Shader.TileMode.CLAMP));

                domeReflectPaint.setShader(new RadialGradient(
                        cx - domeR * 0.24f, cy - domeR * 0.34f, domeR * 0.55f,
                        new int[] { Color.argb(40, 245, 202, 162), Color.TRANSPARENT },
                        new float[] { 0f, 1f },
                        Shader.TileMode.CLAMP));
            }

            float pad = 2f * density;
            focusRect.set(pad, pad, w - pad, h - pad);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (ringR <= 0f)
                return;

            canvas.drawText(title, cx, 17f * density, labelPaint);
            canvas.drawRect(labelStripRect, labelWearPaint);

            canvas.drawCircle(cx, cy + 1.2f * density, ringR + 4.5f * density, socketGrimePaint);
            if (active) {
                canvas.drawCircle(cx, cy, ringR * 1.85f, glowPaint);
            }

            // Sculpted, weathered cast-metal collar
            canvas.drawPath(collarPath, ringPaint);
            canvas.drawPath(collarPath, collarGrainPaint);
            canvas.drawArc(outerLipRect, 198f, 144f, false, outerLipArcPaint);
            canvas.drawCircle(cx, cy, domeR + 1.3f * density, innerWallPaint);
            if (!active) {
                canvas.drawArc(innerCatchRect, 22f, 136f, false, innerBottomCatchPaint);
            }
            canvas.drawCircle(cx, cy, domeR + 0.4f * density, seamPaint);

            // Textured Bakelite / glass dome
            canvas.drawCircle(cx, cy, domeR, domePaint);
            canvas.drawCircle(cx, cy, domeR, domeGrainPaint);
            if (active) {
                canvas.drawCircle(cx, cy, domeR * 0.72f, domeRefractPaint);
            } else {
                canvas.drawCircle(cx, cy, domeR, domeReflectPaint);
            }
            canvas.drawCircle(cx, cy, domeR - 0.8f * density, domeRimVignettePaint);

            if (isPressed()) {
                canvas.drawCircle(cx, cy, domeR, pressPaint);
            }
            if (isFocused()) {
                canvas.drawRoundRect(focusRect, 3f * density, 3f * density, focusPaint);
            }
        }
    }

    /** Translucent Pip-Boy CRT panel with subtle border and bright amber corner L-brackets. */
    private static final class PipBoyPanelDrawable extends Drawable {
        private final float density;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bracketPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final Path brackets = new Path();

        PipBoyPanelDrawable(float density) {
            this.density = density;
            fillPaint.setColor(Color.argb(122, 16, 12, 4));
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(Math.max(1f, density));
            borderPaint.setColor(Color.argb(170, 107, 75, 24));
            bracketPaint.setStyle(Paint.Style.STROKE);
            bracketPaint.setStrokeWidth(Math.max(1.5f, 1.5f * density));
            bracketPaint.setColor(AMBER);
        }

        @Override
        protected void onBoundsChange(Rect bounds) {
            super.onBoundsChange(bounds);
            float inset = bracketPaint.getStrokeWidth() * 0.5f;
            rect.set(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset);
            brackets.reset();
            float arm = Math.min(9f * density, Math.min(rect.width(), rect.height()) * 0.25f);
            if (arm <= 0f)
                return;
            brackets.moveTo(rect.left, rect.top + arm);
            brackets.lineTo(rect.left, rect.top);
            brackets.lineTo(rect.left + arm, rect.top);

            brackets.moveTo(rect.right - arm, rect.top);
            brackets.lineTo(rect.right, rect.top);
            brackets.lineTo(rect.right, rect.top + arm);

            brackets.moveTo(rect.left, rect.bottom - arm);
            brackets.lineTo(rect.left, rect.bottom);
            brackets.lineTo(rect.left + arm, rect.bottom);

            brackets.moveTo(rect.right - arm, rect.bottom);
            brackets.lineTo(rect.right, rect.bottom);
            brackets.lineTo(rect.right, rect.bottom - arm);
        }

        @Override
        public void draw(Canvas canvas) {
            if (rect.width() <= 0 || rect.height() <= 0)
                return;
            float r = 2f * density;
            canvas.drawRoundRect(rect, r, r, fillPaint);
            canvas.drawRoundRect(rect, r, r, borderPaint);
            canvas.drawPath(brackets, bracketPaint);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter colorFilter) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** Pip-Boy horizontal header/section rule with small corner ticks. */
    private static final class PipBoyRuleDrawable extends Drawable {
        private final boolean topTick;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        PipBoyRuleDrawable(float density, int color, boolean topTick) {
            this.topTick = topTick;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1f, (topTick ? 1.8f : 1.2f) * density));
            paint.setColor(color);
        }

        @Override
        protected void onBoundsChange(Rect bounds) {
            super.onBoundsChange(bounds);
            path.reset();
            if (bounds.width() <= 0 || bounds.height() <= 0)
                return;
            float inset = paint.getStrokeWidth() * 0.5f;
            float left = bounds.left + inset;
            float right = bounds.right - inset;
            float y = topTick ? bounds.top + inset : bounds.bottom - inset;
            float tip = topTick ? bounds.bottom - inset : bounds.top + inset;
            path.moveTo(left, tip);
            path.lineTo(left, y);
            path.lineTo(right, y);
            path.lineTo(right, tip);
        }

        @Override
        public void draw(Canvas canvas) {
            canvas.drawPath(path, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter colorFilter) { paint.setColorFilter(colorFilter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
