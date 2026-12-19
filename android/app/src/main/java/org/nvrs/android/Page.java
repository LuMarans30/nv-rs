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
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.provider.Settings;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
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
    static final int BORDER = Color.rgb(112, 78, 26);
    static final int BORDER_BRIGHT = Color.rgb(196, 138, 46);
    static final int BORDER_DISABLED = Color.rgb(74, 55, 22);
    static final int HAIRLINE = Color.argb(95, 112, 78, 26);
    static final float LABEL_SP = 13.5f;
    static final float CONTROL_SP = 14.5f;
    static final float INPUT_SP = 15f;

    static final int AMBER = Color.rgb(255, 182, 66);
    static final int AMBER_BRIGHT = Color.rgb(255, 214, 122);
    static final int AMBER_BODY = Color.rgb(218, 162, 64);
    static final int AMBER_DIM = Color.rgb(184, 132, 48);
    static final int AMBER_DISABLED = Color.rgb(150, 112, 46);
    static final int ERROR_INK = Color.rgb(255, 118, 84);
    static final int DIALOG_THEME = android.R.style.Theme_Material_Dialog_Alert;

    private static final int BEZEL_TOP = Color.rgb(29, 30, 24);
    private static final int BEZEL_BOTTOM = Color.rgb(15, 16, 12);
    private static final int NAV_BOTTOM = Color.rgb(10, 11, 10);
    private static final int CRT_CENTER = Color.rgb(33, 25, 9);
    private static final int CRT_MID = Color.rgb(18, 14, 5);
    private static final int CRT_EDGE = Color.rgb(6, 5, 2);
    private static final int AMBER_GLOW = Color.argb(128, 255, 165, 30);
    private static final int AMBER_DIM_GLOW = Color.argb(72, 255, 165, 30);
    private static final int TAB_BAR_DP = 72;

    LinearLayout body;
    ScrollView scroll;
    private LinearLayout root;
    private LinearLayout footer;
    private View footerDivider;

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

    static Typeface condensedTypeface(boolean bold) {
        return Typeface.create("sans-serif-condensed", bold ? Typeface.BOLD : Typeface.NORMAL);
    }

    static Typeface monoTypeface(boolean bold) {
        return Typeface.create(Typeface.MONOSPACE, bold ? Typeface.BOLD : Typeface.NORMAL);
    }

    static void styleWindow(Activity activity) {
        Window window = activity.getWindow();
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        window.setStatusBarColor(BEZEL_TOP);
        window.setNavigationBarColor(NAV_BOTTOM);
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

    static Drawable panelBackground(Activity activity, boolean elevated) {
        return new PipBoyPanelDrawable(activity.getResources().getDisplayMetrics().density, elevated);
    }

    static View wrapPipBoyScreen(Activity activity, View content) {
        return wrapPipBoyScreen(activity, content, null);
    }

    static View wrapPipBoyScreen(Activity activity, View content, Tab activeTab) {
        float density = activity.getResources().getDisplayMetrics().density;
        int bezelSide = dp(activity, 8);
        int bezelTop = dp(activity, 8);
        int screenBottom = activeTab == null ? dp(activity, 10) : dp(activity, 5);
        int cornerRadius = dp(activity, 10);
        BitmapShader weather = createWeatherShader(density);

        LinearLayout shell = new LinearLayout(activity);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setClipChildren(false);
        shell.setBackground(new PipBoyBezelDrawable(
                density, weather, bezelSide, bezelTop, screenBottom, cornerRadius, activeTab != null));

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
            shell.addView(new PipBoyTabBar(activity, density, weather, activeTab),
                    new LinearLayout.LayoutParams(-1, dp(activity, TAB_BAR_DP)));
        }
        return shell;
    }

    private static final class CrtScreenLayout extends FrameLayout {
        // Home and Settings are separate Activities; keep one sweep phase across all screens.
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

    private static final class PipBoyTabBar extends LinearLayout {
        // Tab switches replace the Activity. Carry only the previous lamp position across windows.
        private static Tab lastVisible;
        private final Tab selected;
        private final ValueAnimator clock = ValueAnimator.ofFloat(0f, 1f);
        private PipBoyTabButton fading;
        private boolean striking;

        PipBoyTabBar(Activity activity, float density, BitmapShader weather, Tab activeTab) {
            super(activity);
            selected = activeTab;
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER);
            setClipChildren(false);
            setClipToPadding(false);
            setBackground(new PipBoyTabBarDrawable(density, weather));

            int tabWidth = Math.min(dp(activity, 120),
                    activity.getResources().getDisplayMetrics().widthPixels / Tab.values().length);
            for (Tab tab : Tab.values()) {
                PipBoyTabButton button = new PipBoyTabButton(activity, density, weather, tab.label, tab == activeTab);
                button.setOnClickListener(v -> openTab(activity, tab, activeTab));
                addView(button, new LinearLayout.LayoutParams(tabWidth, -1));
            }
            clock.setDuration(60000L);
            clock.setRepeatCount(ValueAnimator.INFINITE);
            clock.setInterpolator(new LinearInterpolator());
            clock.addUpdateListener(a -> updateLamps(a.getCurrentPlayTime()));
        }

        private PipBoyTabButton button(Tab tab) {
            return (PipBoyTabButton) getChildAt(tab.ordinal());
        }

        @Override public void onVisibilityAggregated(boolean visible) {
            super.onVisibilityAggregated(visible);
            if (!visible) {
                clock.cancel();
                if (fading != null) fading.setEmission(0f);
                fading = null;
                return;
            }
            striking = lastVisible != selected;
            if (striking && lastVisible != null) fading = button(lastVisible);
            lastVisible = selected;
            if (ValueAnimator.areAnimatorsEnabled()) {
                clock.start();
            } else {
                button(selected).setEmission(1f);
                fading = null;
            }
        }

        private void updateLamps(long ms) {
            int seed = selected.ordinal() * 977;
            if (fading != null) {
                float remaining = Math.max(0f, 1f - ms / 170f);
                fading.setEmission(remaining * remaining);
                if (remaining == 0f) fading = null;
            }
            // Fast electrical chatter over slower supply drift, staggered per lamp,
            // independent of frame rate.
            long t = ms + seed;
            float level = 0.90f + 0.075f * noise(t, 37) + 0.040f * noise(t * 3, 173);
            if (striking && ms < 230) {
                level -= 0.48f * Math.max(0f, 1f - ms / 40f);
                level -= 0.46f * Math.max(0f, 1f - Math.abs(ms - 82) / 34f);
                level -= 0.18f * Math.max(0f, 1f - Math.abs(ms - 161) / 42f);
            } else {
                // Occasional isolated dip on a jittered schedule, plus rarer brownouts.
                if (sample((int) (t / 520)) > 0.80f) {
                    level -= 0.30f * Math.max(0f, 1f - Math.abs(ms % 520 - 260) / 80f);
                }
                level -= brownout(ms, seed);
            }
            button(selected).setEmission(Math.max(0.05f, Math.min(1f, level)));
        }

        /** Rare ~230ms brownout stutter: three sharp dips on a jittered schedule. */
        private static float brownout(long ms, int seed) {
            long window = 4700L;
            int w = (int) (ms / window);
            if (sample(w * 31 + seed) < 0.90f) return 0f;
            long start = (long) ((sample(w * 31 + seed + 7) * 0.5f + 0.5f) * (window - 260));
            long pos = ms % window - start;
            if (pos < 0 || pos > 230) return 0f;
            float dip = 0.55f * dipPulse(pos, 26, 20);
            dip = Math.max(dip, 0.40f * dipPulse(pos, 78, 14));
            dip = Math.max(dip, 0.62f * dipPulse(pos, 134, 28));
            return dip;
        }

        private static float dipPulse(long pos, long at, long half) {
            return Math.max(0f, 1f - Math.abs(pos - at) / (float) half);
        }

        private static float noise(long ms, int period) {
            int step = (int) (ms / period);
            float t = (ms % period) / (float) period;
            float a = sample(step);
            return a + (sample(step + 1) - a) * t * t * (3f - 2f * t);
        }

    }

    /** Repeatable noise in [-1, 1] for both the lamp supply and the plate finish. */
    private static float sample(int step) {
        int x = (step ^ 0x5a17c0de) * 0x45d9f3b;
        x = (x ^ (x >>> 16)) * 0x45d9f3b;
        return x / 2147483648f;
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
        float radius = dpF(view, bright ? 3.2f : 1.4f);
        view.setShadowLayer(radius, 0f, 0f, bright ? AMBER_GLOW : AMBER_DIM_GLOW);
    }

    static GradientDrawable box(Activity activity, int fill, int stroke, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(activity, radiusDp));
        drawable.setStroke(dp(activity, 1), stroke);
        return drawable;
    }

    /** Mod list card with an amber status bar along its leading edge. */
    static Drawable modRowBackground(Activity activity, boolean enabled, boolean activeDrag) {
        float density = activity.getResources().getDisplayMetrics().density;
        int fill = activeDrag ? Color.argb(200, 26, 20, 7)
                : enabled ? Color.argb(122, 20, 15, 5) : Color.argb(60, 10, 8, 3);
        int stroke = activeDrag ? AMBER : enabled ? BORDER : BORDER_DISABLED;
        int accent = activeDrag ? AMBER_BRIGHT : enabled ? AMBER : BORDER_DISABLED;
        return new ModCardDrawable(density, fill, stroke, accent, activeDrag);
    }

    /** Square CRT frame: subtle phosphor gradient well inside a hairline border. */
    static StateListDrawable buttonBackground(Activity activity, boolean primary) {
        float density = activity.getResources().getDisplayMetrics().density;
        int strokeWidth = primary ? Math.max(1, Math.round(1.4f * density)) : dp(activity, 1);
        GradientDrawable rest = buttonPlate(activity,
                primary ? Color.argb(88, 255, 182, 66) : Color.argb(30, 255, 182, 66),
                primary ? Color.argb(42, 255, 182, 66) : Color.argb(12, 255, 182, 66),
                primary ? Color.rgb(255, 198, 96) : BORDER,
                strokeWidth);
        GradientDrawable focused = buttonPlate(activity,
                primary ? Color.argb(115, 255, 182, 66) : Color.argb(72, 255, 182, 66),
                primary ? Color.argb(62, 255, 182, 66) : Color.argb(36, 255, 182, 66),
                AMBER_BRIGHT,
                dp(activity, 1));
        GradientDrawable disabled = buttonPlate(activity,
                Color.argb(10, 255, 182, 66),
                Color.argb(6, 255, 182, 66),
                BORDER_DISABLED,
                strokeWidth);
        GradientDrawable pressed = box(activity, AMBER, AMBER_BRIGHT, 2);

        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] { -android.R.attr.state_enabled }, disabled);
        bg.addState(new int[] { android.R.attr.state_pressed }, pressed);
        bg.addState(new int[] { android.R.attr.state_focused }, focused);
        bg.addState(new int[0], rest);
        return bg;
    }

    static void styleButton(Activity activity, Button btn, boolean primary) {
        btn.setBackground(buttonBackground(activity, primary));
        btn.setTextColor(new ColorStateList(
                new int[][] {
                        new int[] { -android.R.attr.state_enabled },
                        new int[] { android.R.attr.state_pressed },
                        new int[0]
                },
                new int[] { AMBER_DISABLED, BG, primary ? AMBER_BRIGHT : AMBER }));
        btn.setTypeface(condensedTypeface(true));
        btn.setTextSize(15);
        btn.setLetterSpacing(0.06f);
        btn.setAllCaps(false);
        btn.setGravity(Gravity.CENTER);
        btn.setMinimumHeight(dp(activity, 48));
        int h = dp(activity, 14);
        int v = dp(activity, 10);
        btn.setPadding(h, v, h, v);
    }

    private static GradientDrawable buttonPlate(Activity activity, int top, int bottom, int stroke, int strokeWidth) {
        GradientDrawable drawable = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[] { top, bottom });
        drawable.setCornerRadius(dp(activity, 2));
        drawable.setStroke(strokeWidth, stroke);
        return drawable;
    }

    static ColorStateList controlInk() {
        return new ColorStateList(
                new int[][] { new int[] { -android.R.attr.state_enabled }, new int[0] },
                new int[] { AMBER_DISABLED, AMBER_BRIGHT });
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
        input.setTypeface(monoTypeface(false));
        if (Build.VERSION.SDK_INT >= 29) {
            GradientDrawable cursor = new GradientDrawable();
            cursor.setSize(dp(activity, 2), dp(activity, 18));
            cursor.setColor(AMBER);
            input.setTextCursorDrawable(cursor);
        }
        int p = dp(activity, 10);
        input.setPadding(p, p, p, p);
    }

    static void styleReadout(Activity activity, TextView view) {
        view.setBackground(box(activity, INPUT_BG, HAIRLINE, 2));
        view.setTextColor(AMBER_BODY);
        view.setTextSize(13f);
        view.setLineSpacing(0f, 1.2f);
        view.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT);
        view.setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8));
    }

    static CharSequence labelValue(String prefix, String value) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        int pStart = out.length();
        out.append(prefix);
        out.setSpan(new ForegroundColorSpan(AMBER_DIM), pStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        int vStart = out.length();
        out.append(value);
        out.setSpan(new TypefaceSpan("monospace"), vStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        out.setSpan(new StyleSpan(Typeface.BOLD), vStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        out.setSpan(new ForegroundColorSpan(AMBER_BRIGHT), vStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return out;
    }

    static void styleSwitch(Activity activity, Switch toggle) {
        float density = activity.getResources().getDisplayMetrics().density;
        toggle.setTextColor(controlInk());
        toggle.setTypeface(condensedTypeface(false));
        toggle.setTextSize(CONTROL_SP);
        toggle.setShowText(false);
        toggle.setSplitTrack(false);

        int inset = dp(activity, 3);
        toggle.setTrackTintList(null);
        toggle.setThumbTintList(null);
        toggle.setTrackDrawable(new SwitchTrackDrawable(density, inset));
        toggle.setThumbDrawable(new InsetDrawable(new SwitchThumbDrawable(density), 0, inset, 0, inset));
        toggle.setSwitchMinWidth(dp(activity, 42));
        toggle.setSwitchPadding(dp(activity, 12));
    }

    static void styleSeekBar(Activity activity, SeekBar bar) {
        styleSeekBar(activity, bar, false);
    }

    static void styleSeekBar(Activity activity, SeekBar bar, boolean ticks) {
        float density = activity.getResources().getDisplayMetrics().density;
        bar.setProgressTintList(null);
        bar.setThumbTintList(null);
        bar.setProgressBackgroundTintList(null);
        bar.setSplitTrack(false);
        bar.setPadding(dp(activity, 8), 0, dp(activity, 8), 0);
        bar.setProgressDrawable(new SeekBarTrackDrawable(density, ticks));
        bar.setThumb(new SeekBarThumbDrawable(density));
        bar.setThumbOffset(dp(activity, 5));
    }

    static View hairline(Activity activity, ViewGroup parent, int topDp, int bottomDp) {
        View line = new View(activity);
        line.setBackgroundColor(HAIRLINE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, Math.max(1, dp(activity, 1)));
        lp.topMargin = dp(activity, topDp);
        lp.bottomMargin = dp(activity, bottomDp);
        parent.addView(line, lp);
        return line;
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
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setScrollbarFadingEnabled(true);
        scroll.setScrollBarStyle(View.SCROLLBARS_INSIDE_OVERLAY);
        if (Build.VERSION.SDK_INT >= 29) {
            GradientDrawable thumb = new GradientDrawable();
            thumb.setColor(Color.argb(120, 255, 182, 66));
            thumb.setCornerRadius(dp(2));
            thumb.setSize(dp(3), -1);
            scroll.setVerticalScrollbarThumbDrawable(thumb);
            scroll.setVerticalScrollbarTrackDrawable(new ColorDrawable(Color.TRANSPARENT));
        }

        root = body = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFocusableInTouchMode(true);
        if (Build.VERSION.SDK_INT >= 26)
            root.setDefaultFocusHighlightEnabled(false);
        if (centered)
            root.setGravity(Gravity.CENTER_VERTICAL);
        int pad = dp(14);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);

        LinearLayout screenHost = new LinearLayout(this);
        screenHost.setOrientation(LinearLayout.VERTICAL);
        screenHost.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        footerDivider = new View(this);
        footerDivider.setBackgroundColor(HAIRLINE);
        footerDivider.setVisibility(View.GONE);
        screenHost.addView(footerDivider, new LinearLayout.LayoutParams(-1, Math.max(1, dp(1))));

        footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.VERTICAL);
        footer.setBackgroundColor(Color.argb(140, 10, 8, 3));
        footer.setPadding(pad, dp(10), pad, dp(12));
        footer.setVisibility(View.GONE);
        screenHost.addView(footer, new LinearLayout.LayoutParams(-1, -2));

        setContentView(wrapPipBoyScreen(this, screenHost, activeTab()));
        root.requestFocus();
        setTitle(title);

        if (activeTab() == Tab.HOME) {
            LinearLayout kickerRow = new LinearLayout(this);
            kickerRow.setOrientation(LinearLayout.HORIZONTAL);
            kickerRow.setGravity(Gravity.CENTER_VERTICAL);
            root.addView(kickerRow, new LinearLayout.LayoutParams(-1, -2));

            TextView tag = new TextView(this);
            tag.setText("[ FALLOUT: NEW VEGAS ]");
            tag.setTextSize(12);
            tag.setTextColor(AMBER_DIM);
            tag.setTypeface(monoTypeface(false));
            tag.setLetterSpacing(0.11f);
            kickerRow.addView(tag, new LinearLayout.LayoutParams(0, -2, 1f));

            if (!"unknown".equals(BuildConfig.GIT_COMMIT)) {
                TextView rev = new TextView(this);
                rev.setText("REV " + BuildConfig.GIT_COMMIT.toUpperCase(Locale.ROOT));
                rev.setTextSize(10.5f);
                rev.setTextColor(AMBER_DIM);
                rev.setTypeface(monoTypeface(false));
                rev.setLetterSpacing(0.06f);
                kickerRow.addView(rev, new LinearLayout.LayoutParams(-2, -2));
            }
        }

        TextView heading = label(title.toUpperCase(Locale.ROOT));
        heading.setTextSize(27);
        heading.setTextColor(AMBER_BRIGHT);
        heading.setTypeface(condensedTypeface(true));
        heading.setLetterSpacing(0.08f);
        phosphorGlow(heading, true);
        if (Build.VERSION.SDK_INT >= 28)
            heading.setAccessibilityHeading(true);

        View rule = new View(this);
        rule.setBackground(new PipBoyRuleDrawable(getResources().getDisplayMetrics().density, AMBER, true));
        LinearLayout.LayoutParams ruleParams = new LinearLayout.LayoutParams(-1, dp(5));
        ruleParams.topMargin = dp(4);
        ruleParams.bottomMargin = dp(2);
        root.addView(rule, ruleParams);
    }

    void beginFooter() {
        footerDivider.setVisibility(View.VISIBLE);
        footer.setVisibility(View.VISIBLE);
        body = footer;
    }

    void endFooter() {
        body = root;
    }

    void section(String title) {
        section(title, null);
    }

    /**
     * A section whose heading is a control when `onFold` is given: it starts folded, the views
     * added afterwards (with {@link #label}, {@link #buttonRow} and `body`) stay hidden until the
     * heading is tapped, and `onFold` hears each change. A null `onFold` leaves it plain.
     */
    void section(String title, java.util.function.Consumer<Boolean> onFold) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(new PipBoyPanelDrawable(getResources().getDisplayMetrics().density, false));
        int pad = dp(12);
        panel.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams placement = new LinearLayout.LayoutParams(-1, -2);
        placement.topMargin = dp(10);
        root.addView(panel, placement);

        body = panel;
        String shown = title.toUpperCase(Locale.ROOT);
        TextView heading = label("[ " + shown + " ]");
        heading.setTextSize(13.5f);
        heading.setTextColor(AMBER);
        heading.setTypeface(condensedTypeface(true));
        heading.setLetterSpacing(0.1f);
        phosphorGlow(heading, false);
        if (Build.VERSION.SDK_INT >= 28)
            heading.setAccessibilityHeading(true);
        heading.setPadding(0, 0, 0, dp(4));

        View divider = new View(this);
        divider.setBackgroundColor(HAIRLINE);
        LinearLayout.LayoutParams divParams = new LinearLayout.LayoutParams(-1, Math.max(1, dp(1)));
        divParams.bottomMargin = dp(8);
        body.addView(divider, divParams);

        if (onFold == null) return;
        LinearLayout contents = new LinearLayout(this);
        contents.setOrientation(LinearLayout.VERTICAL);
        contents.setVisibility(View.GONE);
        panel.addView(contents, new LinearLayout.LayoutParams(-1, -2));
        // The rest of the section is added to `body`, as everywhere else.
        body = contents;
        boolean[] open = {false};
        Runnable show = () -> {
            String arrow = open[0] ? "\u25be" : "\u25b8";
            SpannableString labelText = new SpannableString("[ " + arrow + " " + shown + " ]");
            labelText.setSpan(new RelativeSizeSpan(1.15f), 2, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            heading.setText(labelText);
            heading.setContentDescription((open[0] ? "Hide " : "Show ")
                    + title.toLowerCase(Locale.ROOT));
            heading.setPadding(0, open[0] ? dp(2) : dp(1), 0, open[0] ? dp(6) : dp(1));
            divider.setVisibility(open[0] ? View.VISIBLE : View.GONE);
            contents.setVisibility(open[0] ? View.VISIBLE : View.GONE);
        };
        heading.setClickable(true);
        heading.setFocusable(true);
        heading.setOnClickListener(v -> {
            open[0] = !open[0];
            show.run();
            onFold.accept(open[0]);
        });
        show.run();
    }

    void endSection() {
        body = root;
    }

    LinearLayout indentGroup() {
        LinearLayout group = new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);
        group.setPadding(dp(14), 0, 0, 0);
        group.setBackground(new LeftRailDrawable(getResources().getDisplayMetrics().density));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(2);
        lp.bottomMargin = dp(4);
        body.addView(group, lp);
        return group;
    }

    TextView label(String text) {
        TextView value = new TextView(this);
        value.setText(text);
        value.setTextColor(AMBER_BODY);
        value.setTextSize(LABEL_SP);
        value.setLineSpacing(0f, 1.24f);
        body.addView(value);
        return value;
    }

    Button button(String text, Runnable click) {
        return addButton(text, click, false);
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
        btn.setLetterSpacing(0.03f);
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
        private final boolean primary;

        PipBoyButton(Activity activity, boolean primary) {
            super(activity);
            this.primary = primary;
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
            if (glow) {
                phosphorGlow(this, primary);
            } else if (getShadowRadius() != 0f) {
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
        heading.setTextSize(14.5f);
        heading.setTextColor(AMBER_BRIGHT);
        heading.setTypeface(condensedTypeface(true));
        heading.setLetterSpacing(0.09f);
        heading.setPadding(dp(activity, 20), dp(activity, 16), dp(activity, 20), dp(activity, 8));
        phosphorGlow(heading, true);
        header.addView(heading);
        View divider = new View(activity);
        divider.setBackgroundColor(HAIRLINE);
        LinearLayout.LayoutParams divParams = new LinearLayout.LayoutParams(-1, Math.max(1, dp(activity, 1)));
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
            tv.setTextColor(AMBER_BODY);
            tv.setTextSize(13.5f);
            tv.setLineSpacing(0f, 1.24f);
        }
        ListView list = dialog.getListView();
        if (list != null) {
            list.setDivider(new ColorDrawable(HAIRLINE));
            list.setDividerHeight(Math.max(1, dp(activity, 1)));
        }
        for (int which : new int[] { AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE,
                AlertDialog.BUTTON_NEUTRAL }) {
            Button btn = dialog.getButton(which);
            if (btn == null)
                continue;
            styleButton(activity, btn, which == AlertDialog.BUTTON_POSITIVE);
            btn.setMinimumHeight(dp(activity, 44));
            btn.setTextSize(13.5f);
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
                row.setTextColor(AMBER_BRIGHT);
                row.setTypeface(condensedTypeface(true));
                row.setTextSize(15);
                row.setMinHeight(dp(activity, 48));
                int h = dp(activity, 20);
                int v = dp(activity, 14);
                row.setPadding(h, v, h, v);
                phosphorGlow(row, false);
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

    /** Combines CRT horizontal scanlines with subtle spatial dithering to prevent gradient banding. */
    private static BitmapShader createScanlineDitherShader(float density) {
        int pitch = Math.max(3, Math.round(density * 1.6f));
        int w = 64;
        int h = pitch * 8;
        Bitmap tile = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        int seed = 0x4E565253;
        for (int y = 0; y < h; y++) {
            boolean brightRow = (y % pitch) < (pitch / 2);
            for (int x = 0; x < w; x++) {
                seed = seed * 1664525 + 1013904223;
                int n = ((seed >>> 24) & 7) - 3; // [-3..+4]
                int base = brightRow ? 4 : -10;
                int delta = base + n;
                int pixel = delta >= 0
                        ? Color.argb(Math.min(14, delta), 255, 195, 80)
                        : Color.argb(Math.min(18, -delta), 0, 0, 0);
                tile.setPixel(x, y, pixel);
            }
        }
        return new BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
    }

    /** Radial CRT phosphor glow background with scanlines and dithered glass texture. */
    private static final class CrtBackgroundDrawable extends Drawable {
        private final float density;
        private final boolean dialogFrame;
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
        private final Paint scanPaint = new Paint();
        private final Paint sweepPaint = new Paint(Paint.DITHER_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bracketPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final Path brackets = new Path();
        private float bandHeight;
        private float sweepProgress = -1f;

        CrtBackgroundDrawable(float density, boolean dialogFrame) {
            this.density = density;
            this.dialogFrame = dialogFrame;
            scanPaint.setShader(createScanlineDitherShader(density));
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(Math.max(1f, density));
            borderPaint.setColor(BORDER_BRIGHT);
            bracketPaint.setStyle(Paint.Style.STROKE);
            bracketPaint.setStrokeWidth(Math.max(1.5f, 1.5f * density));
            bracketPaint.setColor(AMBER_BRIGHT);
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
            float radius = Math.max(bounds.width(), bounds.height()) * 0.74f;
            glowPaint.setShader(new RadialGradient(
                    cx, cy, Math.max(1f, radius),
                    dialogFrame
                            ? new int[] { Color.argb(246, 26, 20, 7), Color.argb(246, 15, 12, 4), Color.argb(248, 8, 6, 2) }
                            : new int[] {
                                    CRT_CENTER,
                                    Color.rgb(27, 20, 7),
                                    CRT_MID,
                                    Color.rgb(12, 9, 3),
                                    CRT_EDGE
                            },
                    dialogFrame
                            ? new float[] { 0f, 0.58f, 1f }
                            : new float[] { 0f, 0.25f, 0.52f, 0.78f, 1f },
                    Shader.TileMode.CLAMP));
            if (dialogFrame) {
                float inset = bracketPaint.getStrokeWidth() * 0.5f;
                float l = bounds.left + inset;
                float t = bounds.top + inset;
                float r = bounds.right - inset;
                float b = bounds.bottom - inset;
                float arm = Math.min(9f * density, Math.min(rect.width(), rect.height()) * 0.2f);
                brackets.reset();
                brackets.moveTo(l, t + arm); brackets.lineTo(l, t); brackets.lineTo(l + arm, t);
                brackets.moveTo(r - arm, t); brackets.lineTo(r, t); brackets.lineTo(r, t + arm);
                brackets.moveTo(l, b - arm); brackets.lineTo(l, b); brackets.lineTo(l + arm, b);
                brackets.moveTo(r - arm, b); brackets.lineTo(r, b); brackets.lineTo(r, b - arm);
            } else {
                bandHeight = Math.max(96f * density, bounds.height() * 0.24f);
                sweepPaint.setShader(new LinearGradient(
                        0f, 0f, 0f, bandHeight,
                        new int[] {
                                Color.TRANSPARENT,
                                Color.argb(3, 255, 182, 66),
                                Color.argb(7, 255, 186, 70),
                                Color.argb(11, 255, 192, 76),
                                Color.argb(7, 255, 188, 72),
                                Color.argb(2, 255, 182, 66),
                                Color.TRANSPARENT
                        },
                        new float[] { 0f, 0.22f, 0.45f, 0.66f, 0.84f, 0.94f, 1f },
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
                canvas.drawPath(brackets, bracketPaint);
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
            innerRimPaint.setColor(Color.argb(145, 0, 0, 0));

            specularEdgePaint.setStyle(Paint.Style.STROKE);
            specularEdgePaint.setStrokeWidth(1f * density);
            specularEdgePaint.setColor(Color.argb(24, 255, 226, 170));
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
                            Color.argb(14, 0, 0, 0),
                            Color.argb(66, 0, 0, 0),
                            Color.argb(154, 0, 0, 0)
                    },
                    new float[] { 0f, 0.56f, 0.83f, 1f },
                    Shader.TileMode.CLAMP));

            sheenPaint.setShader(new LinearGradient(
                    bounds.left, bounds.top,
                    bounds.left + w * 0.62f, bounds.top + h * 0.36f,
                    new int[] {
                            Color.argb(16, 255, 232, 185),
                            Color.argb(4, 255, 220, 160),
                            Color.TRANSPARENT
                    },
                    new float[] { 0f, 0.34f, 1f },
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

    /** Pip-Boy Model 3000 outer weathered olive-gunmetal housing framing the recessed CRT tube. */
    private static final class PipBoyBezelDrawable extends Drawable {
        private final float density;
        private final int side, top, screenBottom, cornerRadius;
        private final boolean hasTabs;
        private final Paint metalPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint grainPaint = new Paint();
        private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint socketShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint socketHighlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint screwPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint screwSlotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF boundsF = new RectF();
        private final RectF socketF = new RectF();

        PipBoyBezelDrawable(float density, BitmapShader weatherShader, int side, int top,
                int screenBottom, int cornerRadius, boolean hasTabs) {
            this.density = density;
            this.side = side;
            this.top = top;
            this.screenBottom = screenBottom;
            this.cornerRadius = cornerRadius;
            this.hasTabs = hasTabs;

            grainPaint.setShader(weatherShader);
            grainPaint.setAlpha(68);

            rimPaint.setStyle(Paint.Style.STROKE);
            rimPaint.setStrokeWidth(Math.max(1f, density));
            rimPaint.setColor(Color.rgb(52, 53, 44));

            socketShadowPaint.setStyle(Paint.Style.STROKE);
            socketShadowPaint.setStrokeWidth(2.5f * density);
            socketShadowPaint.setColor(Color.rgb(5, 5, 4));

            socketHighlightPaint.setStyle(Paint.Style.STROKE);
            socketHighlightPaint.setStrokeWidth(1f * density);
            socketHighlightPaint.setColor(Color.rgb(64, 61, 48));

            screwPaint.setColor(Color.rgb(42, 43, 35));
            screwSlotPaint.setColor(Color.rgb(10, 10, 9));
            screwSlotPaint.setStrokeWidth(Math.max(1f, 0.9f * density));
        }

        @Override
        protected void onBoundsChange(Rect bounds) {
            super.onBoundsChange(bounds);
            boundsF.set(bounds);
            if (bounds.width() <= 0 || bounds.height() <= 0)
                return;
            metalPaint.setShader(new LinearGradient(
                    bounds.left, bounds.top, bounds.left, bounds.bottom,
                    BEZEL_TOP, BEZEL_BOTTOM, Shader.TileMode.CLAMP));
            float pad = 1.5f * density;
            float tabH = hasTabs ? TAB_BAR_DP * density : 0f;
            socketF.set(bounds.left + side - pad, bounds.top + top - pad,
                    bounds.right - side + pad, bounds.bottom - tabH - screenBottom + pad);
        }

        @Override
        public void draw(Canvas canvas) {
            if (boundsF.width() <= 0 || boundsF.height() <= 0)
                return;
            canvas.drawRect(boundsF, metalPaint);
            canvas.drawRect(boundsF, grainPaint);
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
        private final Paint finishPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private Bitmap finish;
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

        private static float surfaceNoise(float x, float y) {
            int i = (int) x, j = (int) y;
            float u = x - i, v = y - j;
            int n = i + 7919 * j;
            float a = sample(n) * (1f - u) + sample(n + 1) * u;
            float b = sample(n + 7919) * (1f - u) + sample(n + 7920) * u;
            return a * (1f - v) + b * v;
        }

        // Fixed overhead light, beneath the existing fine scratches. Generate only at layout
        // size changes so the finish stays registered to the plate while the lamps flicker.
        private Bitmap createFinish(int w, int h) {
            int[] pixels = new int[w * h];
            float ledge = h * 0.67f;
            for (int y = 0; y < h; y++) {
                float edge = Math.max(0f, 1f - Math.min(y, Math.abs(y - ledge)) / 9f);
                for (int x = 0; x < w; x++) {
                    float patch = surfaceNoise(x / 18f, y / 6f);
                    float brush = surfaceNoise(x / 8f, y);
                    float roughness = 0.5f + 0.33f * patch + 0.17f * brush;
                    // Smoother strips catch a narrower, brighter reflection from the upper left.
                    float slope = (y - 0.12f * h + 0.024f * x) / (5f + 17f * roughness);
                    float sheen = (1f - 0.75f * roughness) / (1f + slope * slope);
                    float tone = 27f * sheen + 8f * patch + 6f * brush - 5f;
                    if (y >= ledge) tone *= 0.35f;
                    int color = tone > 0f ? Color.argb((int) tone, 219, 205, 159)
                            : Color.argb((int) (-tone * 2f), 12, 10, 7);

                    // Isolated dull oxide flecks, concentrated along the top lip and seam.
                    float oxide = 0.60f * surfaceNoise(x / 6f, y / 4f)
                            + 0.25f * surfaceNoise(x / 2f, y / 1.5f)
                            + 0.15f * sample(x + 4093 * y) + 0.24f * edge;
                    if (oxide > 0.54f) {
                        int alpha = Math.min(140, (int) ((oxide - 0.54f) * 510f));
                        color = Color.argb(y < ledge ? alpha : alpha / 2, 112, 52, 23);
                    }
                    pixels[y * w + x] = color;
                }
            }
            return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);
        }

        @Override
        protected void onBoundsChange(Rect bounds) {
            super.onBoundsChange(bounds);
            boundsF.set(bounds);
            if (bounds.width() <= 0 || bounds.height() <= 0)
                return;
            ledgeY = bounds.top + bounds.height() * 0.67f;
            float pitch = Math.max(1f, 0.75f * density);
            finish = createFinish(Math.max(1, Math.round(bounds.width() / pitch)),
                    Math.max(1, Math.round(bounds.height() / pitch)));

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
                            NAV_BOTTOM
                    },
                    new float[] { 0f, 0.45f, 1f },
                    Shader.TileMode.CLAMP));
        }

        @Override
        public void draw(Canvas canvas) {
            if (boundsF.width() <= 0 || boundsF.height() <= 0)
                return;

            canvas.drawRect(boundsF.left, boundsF.top, boundsF.right, ledgeY, upperPlatePaint);
            canvas.drawRect(boundsF.left, ledgeY, boundsF.right, boundsF.bottom, lowerCasingPaint);
            canvas.drawBitmap(finish, null, boundsF, finishPaint);

            float lipY = boundsF.top + 2.0f * density;
            canvas.drawLine(boundsF.left, lipY, boundsF.right, lipY, lipPaint);

            canvas.drawRect(boundsF.left, boundsF.top, boundsF.right, ledgeY, grainPlatePaint);
            canvas.drawRect(boundsF.left, boundsF.top, boundsF.right, ledgeY, sideVignettePaint);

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
        private int emission;
        private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint washPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint litDomeCoolPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint socketGrimePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint spillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint litRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint litDomePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint collarGrainPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint collarAoPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint collarSpecklePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private Bitmap collarSpeckle;
        private float collarSpecklePad;
        private final Paint outerLipArcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint innerWallPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint innerBottomCatchPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint seamPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint domePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint domeGrainPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint domeSpecularPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint domeRimVignettePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint domeReflectPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint focusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        private final Path collarPath = new Path();
        private final RectF outerLipRect = new RectF();
        private final RectF innerCatchRect = new RectF();
        private final RectF specularRect = new RectF();
        private final RectF focusRect = new RectF();
        private float cx, cy, ringR, domeR, glowR;

        private static final float EMBER = 0.055f;

        PipBoyTabButton(Activity activity, float density, BitmapShader weatherShader, String title, boolean active) {
            super(activity);
            this.density = density;
            this.title = title;
            emission = active ? 255 : 0;
            PorterDuffXfermode add = new PorterDuffXfermode(PorterDuff.Mode.ADD);
            spillPaint.setXfermode(add);
            litRingPaint.setXfermode(add);
            litDomePaint.setXfermode(add);
            washPaint.setXfermode(add);
            litDomeCoolPaint.setXfermode(add);

            setClickable(true);
            setFocusable(true);
            setSelected(active);
            setContentDescription(title);

            labelPaint.setTypeface(Typeface.SANS_SERIF);
            labelPaint.setFakeBoldText(true);
            labelPaint.setTextSize(12f * density);
            labelPaint.setTextScaleX(0.80f);
            labelPaint.setLetterSpacing(0.06f);
            labelPaint.setTextAlign(Paint.Align.CENTER);
            labelPaint.setColor(Color.rgb(198, 178, 96));
            labelPaint.setShadowLayer((active ? 2.4f : 1.1f) * density, 0f,
                    0.8f * density, active ? Color.argb(130, 255, 165, 30) : Color.rgb(16, 15, 10));

            collarGrainPaint.setShader(weatherShader);
            collarGrainPaint.setAlpha(105);

            domeGrainPaint.setShader(weatherShader);
            domeGrainPaint.setAlpha(65);

            outerLipArcPaint.setStyle(Paint.Style.STROKE);
            outerLipArcPaint.setStrokeCap(Paint.Cap.ROUND);
            outerLipArcPaint.setStrokeWidth(1.5f * density);
            outerLipArcPaint.setColor(Color.argb(150, 230, 215, 171));

            innerWallPaint.setStyle(Paint.Style.STROKE);
            innerWallPaint.setStrokeWidth(2.1f * density);
            innerWallPaint.setColor(Color.argb(170, 26, 20, 15));

            innerBottomCatchPaint.setStyle(Paint.Style.STROKE);
            innerBottomCatchPaint.setStrokeCap(Paint.Cap.ROUND);
            innerBottomCatchPaint.setStrokeWidth(1.1f * density);
            innerBottomCatchPaint.setColor(Color.argb(72, 146, 128, 96));

            seamPaint.setStyle(Paint.Style.STROKE);
            seamPaint.setStrokeWidth(0.8f * density);
            seamPaint.setColor(Color.rgb(31, 14, 6));

            domeSpecularPaint.setStyle(Paint.Style.STROKE);
            domeSpecularPaint.setStrokeCap(Paint.Cap.ROUND);
            domeSpecularPaint.setStrokeWidth(1.3f * density);
            domeSpecularPaint.setColor(Color.argb(95, 255, 246, 210));

            domeRimVignettePaint.setStyle(Paint.Style.STROKE);
            domeRimVignettePaint.setStrokeWidth(1.4f * density);
            domeRimVignettePaint.setColor(Color.argb(90, 63, 21, 4));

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

        void setEmission(float level) {
            int alpha = Math.round(level * 255f);
            if (emission == alpha) return;
            emission = alpha;
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (w <= 0 || h <= 0)
                return;

            cx = w * 0.5f;
            cy = 44.5f * density;
            ringR = 15.5f * density;
            domeR = 10.0f * density;
            glowR = ringR * 1.65f;

            socketGrimePaint.setShader(new RadialGradient(
                    cx, cy + 1.1f * density, ringR + 4.2f * density,
                    new int[] {
                            Color.argb(205, 6, 6, 5),
                            Color.argb(155, 10, 9, 7),
                            Color.TRANSPARENT
                    },
                    new float[] { 0.65f, 0.84f, 1f },
                    Shader.TileMode.CLAMP));

            collarPath.reset();
            collarPath.setFillType(Path.FillType.EVEN_ODD);
            collarPath.addCircle(cx, cy, ringR, Path.Direction.CW);
            collarPath.addCircle(cx, cy, domeR, Path.Direction.CW);

            float lipInset = 2.0f * density;
            outerLipRect.set(cx - ringR + lipInset, cy - ringR + lipInset,
                    cx + ringR - lipInset, cy + ringR - lipInset);
            float innerCatchR = domeR + 1.2f * density;
            innerCatchRect.set(cx - innerCatchR, cy - innerCatchR, cx + innerCatchR, cy + innerCatchR);
            float specR = domeR * 0.64f;
            specularRect.set(cx - specR, cy - specR, cx + specR, cy + specR);

            // Reflected light spreads farther along the plate than the halo in the glass.
            spillPaint.setShader(new RadialGradient(cx, cy, 41f * density,
                    new int[] { 0x56ff952e, 0x36ff841c, 0x10ff6510, 0x00ff6510 },
                    new float[] { 0f, 0.38f, 0.73f, 1f }, Shader.TileMode.CLAMP));
            glowPaint.setShader(new RadialGradient(cx, cy, glowR,
                    new int[] { 0x88ff981a, 0x30e85c0c, 0x00e85c0c },
                    new float[] { 0.36f, 0.68f, 1f }, Shader.TileMode.CLAMP));

            ringPaint.setShader(new LinearGradient(
                    cx - ringR * 0.5f, cy - ringR, cx + ringR * 0.5f, cy + ringR,
                    new int[] { 0xff70664d, 0xffa49771, 0xff4e4734, 0xff181611, 0xff393224 },
                    new float[] { 0f, 0.13f, 0.49f, 0.80f, 1f }, Shader.TileMode.CLAMP));
            litRingPaint.setShader(new RadialGradient(cx, cy, ringR,
                    new int[] { 0xff9c5a1c, 0xffb57322, 0x48e8a048, 0x12e09540 },
                    new float[] { 0.64f, 0.73f, 0.81f, 1f }, Shader.TileMode.CLAMP));

            litDomePaint.setShader(new RadialGradient(
                    cx - 0.5f * density, cy - 0.5f * density, domeR,
                    new int[] { 0xffc4d28e, 0xffc89a20, 0xffc53606 },
                    new float[] { 0f, 0.58f, 1f }, Shader.TileMode.CLAMP));

            // Deep red-orange layer that shows through as the filament cools.
            litDomeCoolPaint.setShader(new RadialGradient(
                    cx - 0.5f * density, cy - 0.5f * density, domeR,
                    new int[] { 0xffd06a20, 0xffa83408, 0xff6e1602 },
                    new float[] { 0f, 0.6f, 1f }, Shader.TileMode.CLAMP));

            // Wide additive wash: lets the lamp bleed above the plate onto the bezel.
            washPaint.setShader(new RadialGradient(cx, cy, 64f * density,
                    new int[] { 0x26ff981a, 0x12ff7a16, 0x00ff6510 },
                    new float[] { 0f, 0.48f, 1f }, Shader.TileMode.CLAMP));

            domePaint.setShader(new RadialGradient(
                    cx - 0.8f * density, cy - 1.2f * density, domeR,
                    new int[] { 0xff6a381c, 0xff4c2411, 0xff241108 },
                    new float[] { 0f, 0.62f, 1f }, Shader.TileMode.CLAMP));

            domeReflectPaint.setShader(new RadialGradient(
                    cx - domeR * 0.24f, cy - domeR * 0.34f, domeR * 0.55f,
                    new int[] { Color.argb(38, 245, 202, 162), Color.TRANSPARENT },
                    new float[] { 0f, 1f }, Shader.TileMode.CLAMP));

            float pad = 2f * density;
            focusRect.set(pad, pad, w - pad, h - pad);

            // Tarnish and contact grime: darkens the recesses, keeps the rim from reading polished.
            collarAoPaint.setShader(new RadialGradient(cx, cy, ringR,
                    new int[] { 0x00000000, 0x00000000, 0x28080604, 0x5a080604, 0xa0080604, 0xc8050403 },
                    new float[] { 0f, 0.66f, 0.78f, 0.89f, 0.96f, 1f },
                    Shader.TileMode.CLAMP));
            collarSpecklePad = (float) Math.ceil(ringR + 2f * density);
            collarSpeckle = createCollarSpeckle();
        }

        /** Pitting, oxide flecks and the odd bright scuff, confined to the cast collar. */
        private Bitmap createCollarSpeckle() {
            int size = (int) Math.ceil(collarSpecklePad * 2f);
            int[] px = new int[size * size];
            float inner = domeR + 0.6f * density;
            float outer = ringR;
            float band = outer - inner;
            for (int y = 0; y < size; y++) {
                float dy = y + 0.5f - collarSpecklePad;
                for (int x = 0; x < size; x++) {
                    float dx = x + 0.5f - collarSpecklePad;
                    float r = (float) Math.sqrt(dx * dx + dy * dy);
                    if (r < inner || r > outer) continue;
                    float edge = Math.max(0f, 1f - Math.min(r - inner, outer - r) / (band * 0.28f));
                    float fleck = sample(x * 131 + y * 593 + 17);
                    float scuff = sample(x * 71 + y * 419 + 53);
                    float shade = sample((x / 3) * 37 + (y / 3) * 101 + 3);
                    int argb = 0;
                    if (fleck > 0.58f) {
                        int alpha = Math.min(150, (int) ((fleck - 0.58f) / 0.42f * 160f * (0.4f + 0.6f * edge)));
                        argb = Color.argb(alpha, 48, 30, 16);
                    } else if (scuff < -0.90f) {
                        argb = Color.argb(52, 196, 176, 126);
                    } else if (shade > 0.30f) {
                        int alpha = Math.min(48, (int) ((shade - 0.30f) / 0.70f * 56f));
                        argb = Color.argb(alpha, 30, 23, 15);
                    }
                    px[y * size + x] = argb;
                }
            }
            return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888);
        }

        private static int blend(int a, int b, float t) {
            return Color.rgb(
                    Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * t),
                    Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * t),
                    Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t));
        }

        private void drawLabel(Canvas canvas, float em) {
            float y = 18.5f * density;
            if (isSelected()) {
                float e = Math.max(0f, Math.min(1f, em));
                labelPaint.setColor(blend(Color.rgb(176, 126, 46), Color.rgb(252, 232, 128), e));
            } else {
                labelPaint.setColor(Color.rgb(198, 178, 96));
            }
            canvas.drawText(title, cx, y, labelPaint);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (ringR <= 0f)
                return;

            float em = emission / 255f;
            // Inactive lamps keep a barely-there ember so the strip reads as powered.
            float lit = Math.max(em, EMBER);
            float spill = lit * lit;

            if (spill > 0f) {
                washPaint.setAlpha(Math.round(spill * 255f));
                canvas.save();
                canvas.scale(1f, 0.9f, cx, cy);
                canvas.drawCircle(cx, cy, 64f * density, washPaint);
                canvas.restore();

                spillPaint.setAlpha(Math.round(spill * 255f));
                canvas.save();
                canvas.scale(1f, 0.66f, cx, cy);
                canvas.drawCircle(cx, cy, 41f * density, spillPaint);
                canvas.restore();
            }
            drawLabel(canvas, em);

            canvas.drawCircle(cx, cy + 1.1f * density, ringR + 4.2f * density, socketGrimePaint);
            glowPaint.setAlpha(Math.round(lit * 255f));
            canvas.drawCircle(cx, cy, glowR, glowPaint);

            // Sculpted, weathered cast-metal collar
            canvas.drawPath(collarPath, ringPaint);
            canvas.drawCircle(cx, cy, domeR + 1.1f * density, innerWallPaint);
            litRingPaint.setAlpha(Math.round(lit * 255f));
            canvas.drawPath(collarPath, litRingPaint);
            canvas.drawPath(collarPath, collarGrainPaint);
            canvas.drawPath(collarPath, collarAoPaint);
            if (collarSpeckle != null) {
                canvas.drawBitmap(collarSpeckle, cx - collarSpecklePad, cy - collarSpecklePad,
                        collarSpecklePaint);
            }
            // Worn highlight on the lip, broken into uneven segments.
            outerLipArcPaint.setAlpha(150);
            canvas.drawArc(outerLipRect, 201f, 50f, false, outerLipArcPaint);
            outerLipArcPaint.setAlpha(78);
            canvas.drawArc(outerLipRect, 259f, 33f, false, outerLipArcPaint);
            outerLipArcPaint.setAlpha(112);
            canvas.drawArc(outerLipRect, 302f, 29f, false, outerLipArcPaint);
            canvas.drawArc(innerCatchRect, 22f, 136f, false, innerBottomCatchPaint);
            canvas.drawCircle(cx, cy, domeR + 0.35f * density, seamPaint);

            // Only the light behind the glass flickers, never the reflection or texture.
            canvas.drawCircle(cx, cy, domeR, domePaint);
            litDomePaint.setAlpha(Math.round(lit * 255f));
            canvas.drawCircle(cx, cy, domeR, litDomePaint);
            int cool = Math.round(lit * (1f - lit) * 2f * 130f);
            if (cool > 0) {
                litDomeCoolPaint.setAlpha(cool);
                canvas.drawCircle(cx, cy, domeR, litDomeCoolPaint);
            }
            canvas.drawCircle(cx, cy, domeR, domeGrainPaint);
            canvas.drawCircle(cx, cy, domeR, domeReflectPaint);
            canvas.drawArc(specularRect, 208f, 72f, false, domeSpecularPaint);
            canvas.drawCircle(cx, cy, domeR - 0.7f * density, domeRimVignettePaint);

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

        PipBoyPanelDrawable(float density, boolean elevated) {
            this.density = density;
            fillPaint.setColor(elevated ? Color.argb(236, 16, 12, 5) : Color.argb(104, 14, 11, 4));
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(Math.max(1f, density));
            borderPaint.setColor(elevated ? Color.argb(175, 112, 78, 26) : Color.argb(64, 112, 78, 26));
            bracketPaint.setStyle(Paint.Style.STROKE);
            bracketPaint.setStrokeWidth(Math.max(1.5f, 1.5f * density));
            bracketPaint.setColor(elevated ? AMBER_BRIGHT : AMBER);
        }

        @Override
        protected void onBoundsChange(Rect bounds) {
            super.onBoundsChange(bounds);
            float inset = bracketPaint.getStrokeWidth() * 0.5f;
            rect.set(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset);
            brackets.reset();
            float arm = Math.min(8f * density, Math.min(rect.width(), rect.height()) * 0.25f);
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

    /** Pip-Boy mod card with left status stripe. */
    private static final class ModCardDrawable extends Drawable {
        private final float density;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stripePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final RectF stripeRect = new RectF();

        ModCardDrawable(float density, int fill, int stroke, int accent, boolean activeDrag) {
            this.density = density;
            fillPaint.setColor(fill);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(Math.max(1f, (activeDrag ? 1.4f : 1f) * density));
            borderPaint.setColor(stroke);
            stripePaint.setColor(accent);
        }

        @Override
        protected void onBoundsChange(Rect bounds) {
            super.onBoundsChange(bounds);
            float inset = borderPaint.getStrokeWidth() * 0.5f;
            rect.set(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset);
            stripeRect.set(bounds.left, bounds.top + density, bounds.left + 3f * density, bounds.bottom - density);
        }

        @Override
        public void draw(Canvas canvas) {
            if (rect.width() <= 0 || rect.height() <= 0)
                return;
            float r = 2f * density;
            canvas.drawRoundRect(rect, r, r, fillPaint);
            canvas.drawRoundRect(rect, r, r, borderPaint);
            canvas.drawRoundRect(stripeRect, r * 0.5f, r * 0.5f, stripePaint);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter colorFilter) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** Left vertical guide line for dependent settings groups. */
    private static final class LeftRailDrawable extends Drawable {
        private final float density;
        private final Paint railPaint = new Paint();

        LeftRailDrawable(float density) {
            this.density = density;
            railPaint.setColor(HAIRLINE);
            railPaint.setStrokeWidth(Math.max(1.5f, 1.5f * density));
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.height() <= 0) return;
            float x = b.left + 4f * density;
            canvas.drawLine(x, b.top + 4f * density, x, b.bottom - 4f * density, railPaint);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter colorFilter) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** Pip-Boy horizontal header rule with small corner ticks. */
    private static final class PipBoyRuleDrawable extends Drawable {
        private final boolean topTick;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        PipBoyRuleDrawable(float density, int color, boolean topTick) {
            this.topTick = topTick;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1f, (topTick ? 1.6f : 1.1f) * density));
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

    /** Flat Pip-Boy phosphor switch track: lit amber when on, hollow wireframe when off. */
    private static final class SwitchTrackDrawable extends Drawable {
        private final float density;
        private final int inset;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private boolean checked, enabled = true;

        SwitchTrackDrawable(float density, int inset) {
            this.density = density;
            this.inset = inset;
            borderPaint.setStyle(Paint.Style.STROKE);
        }

        @Override public boolean isStateful() { return true; }

        @Override
        protected boolean onStateChange(int[] state) {
            boolean nextChecked = false;
            boolean nextEnabled = false;
            for (int s : state) {
                if (s == android.R.attr.state_checked) nextChecked = true;
                else if (s == android.R.attr.state_enabled) nextEnabled = true;
            }
            if (nextChecked == checked && nextEnabled == enabled) return false;
            checked = nextChecked;
            enabled = nextEnabled;
            invalidateSelf();
            return true;
        }

        @Override public int getIntrinsicWidth() { return Math.round(42f * density); }
        @Override public int getIntrinsicHeight() { return Math.round(20f * density); }

        @Override
        public boolean getPadding(Rect padding) {
            padding.set(inset, inset, inset, inset);
            return true;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.width() <= 0 || b.height() <= 0) return;
            float strokeW = Math.max(1f, (checked && enabled ? 1.2f : 1f) * density);
            borderPaint.setStrokeWidth(strokeW);
            float half = strokeW * 0.5f;
            rect.set(b.left + half, b.top + half, b.right - half, b.bottom - half);
            float r = 2.5f * density;

            if (!enabled) {
                fillPaint.setColor(INPUT_BG);
                borderPaint.setColor(BORDER_DISABLED);
            } else if (checked) {
                fillPaint.setColor(Color.argb(56, 255, 182, 66));
                borderPaint.setColor(AMBER);
            } else {
                fillPaint.setColor(INPUT_BG);
                borderPaint.setColor(BORDER);
            }
            canvas.drawRoundRect(rect, r, r, fillPaint);
            canvas.drawRoundRect(rect, r, r, borderPaint);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter colorFilter) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** Flat Pip-Boy phosphor switch nub. */
    private static final class SwitchThumbDrawable extends Drawable {
        private final float density;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private boolean checked, enabled = true, pressed;

        SwitchThumbDrawable(float density) {
            this.density = density;
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(Math.max(1f, 1.2f * density));
        }

        @Override public boolean isStateful() { return true; }

        @Override
        protected boolean onStateChange(int[] state) {
            boolean nc = false, ne = false, np = false;
            for (int s : state) {
                if (s == android.R.attr.state_checked) nc = true;
                else if (s == android.R.attr.state_enabled) ne = true;
                else if (s == android.R.attr.state_pressed) np = true;
            }
            if (nc == checked && ne == enabled && np == pressed) return false;
            checked = nc;
            enabled = ne;
            pressed = np;
            invalidateSelf();
            return true;
        }

        @Override public int getIntrinsicWidth() { return Math.round(14f * density); }
        @Override public int getIntrinsicHeight() { return Math.round(14f * density); }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.width() <= 0 || b.height() <= 0) return;
            float half = borderPaint.getStrokeWidth() * 0.5f;
            rect.set(b.left + half, b.top + half, b.right - half, b.bottom - half);
            float r = 1.5f * density;

            if (!enabled) {
                fillPaint.setColor(checked ? Color.rgb(74, 55, 22) : Color.rgb(18, 14, 6));
                borderPaint.setColor(BORDER_DISABLED);
                canvas.drawRoundRect(rect, r, r, fillPaint);
                canvas.drawRoundRect(rect, r, r, borderPaint);
            } else if (checked) {
                fillPaint.setColor(pressed ? AMBER_BRIGHT : AMBER);
                borderPaint.setColor(AMBER_BRIGHT);
                canvas.drawRoundRect(rect, r, r, fillPaint);
                canvas.drawRoundRect(rect, r, r, borderPaint);
            } else {
                fillPaint.setColor(Color.rgb(22, 17, 7));
                borderPaint.setColor(pressed ? AMBER : AMBER_DIM);
                canvas.drawRoundRect(rect, r, r, fillPaint);
                canvas.drawRoundRect(rect, r, r, borderPaint);
            }
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter colorFilter) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** Graduated Pip-Boy CRT bar channel for SeekBars. */
    private static final class SeekBarTrackDrawable extends Drawable {
        private final float density;
        private final Paint wellPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tickPaint = new Paint();
        private final RectF channel = new RectF();
        private final RectF progress = new RectF();
        private final boolean ticks;
        private boolean enabled = true;

        SeekBarTrackDrawable(float density, boolean ticks) {
            this.density = density;
            this.ticks = ticks;
            wellPaint.setColor(INPUT_BG);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(Math.max(1f, density));
            tickPaint.setStrokeWidth(Math.max(1f, density));
        }

        @Override public boolean isStateful() { return true; }

        @Override
        protected boolean onStateChange(int[] state) {
            boolean ne = false;
            for (int s : state) {
                if (s == android.R.attr.state_enabled) {
                    ne = true;
                    break;
                }
            }
            if (ne == enabled) return false;
            enabled = ne;
            invalidateSelf();
            return true;
        }

        @Override
        protected boolean onLevelChange(int level) {
            invalidateSelf();
            return true;
        }

        @Override public int getIntrinsicHeight() { return Math.round(22f * density); }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.width() <= 0 || b.height() <= 0) return;
            float h = 6f * density;
            float cy = b.exactCenterY();
            channel.set(b.left, cy - h * 0.5f, b.right, cy + h * 0.5f);
            float r = 1.5f * density;

            canvas.drawRoundRect(channel, r, r, wellPaint);

            float fraction = Math.max(0f, Math.min(1f, getLevel() / 10000f));
            float fillX = channel.left + channel.width() * fraction;
            if (fillX > channel.left + density) {
                float pad = Math.max(1f, density);
                progress.set(channel.left + pad * 0.5f, channel.top + pad * 0.5f,
                        Math.min(channel.right - pad * 0.5f, fillX), channel.bottom - pad * 0.5f);
                fillPaint.setColor(enabled ? AMBER : AMBER_DISABLED);
                canvas.drawRoundRect(progress, r * 0.5f, r * 0.5f, fillPaint);
            }

            // Graduation ticks at 25%, 50%, 75% only for stepped sliders, where they line up.
            if (ticks) for (int i = 1; i <= 3; i++) {
                float tx = channel.left + channel.width() * (i * 0.25f);
                tickPaint.setColor(tx < fillX ? Color.argb(170, 20, 14, 4) : HAIRLINE);
                canvas.drawLine(tx, channel.top + density, tx, channel.bottom - density, tickPaint);
            }

            borderPaint.setColor(enabled ? BORDER : BORDER_DISABLED);
            canvas.drawRoundRect(channel, r, r, borderPaint);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter colorFilter) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** Crisp vertical Pip-Boy meter reticle cursor for SeekBars. */
    private static final class SeekBarThumbDrawable extends Drawable {
        private final float density;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint notchPaint = new Paint();
        private final RectF rect = new RectF();
        private boolean enabled = true, pressed;

        SeekBarThumbDrawable(float density) {
            this.density = density;
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(Math.max(1f, density));
            notchPaint.setStrokeWidth(Math.max(1f, density));
        }

        @Override public boolean isStateful() { return true; }

        @Override
        protected boolean onStateChange(int[] state) {
            boolean ne = false, np = false;
            for (int s : state) {
                if (s == android.R.attr.state_enabled) ne = true;
                else if (s == android.R.attr.state_pressed) np = true;
            }
            if (ne == enabled && np == pressed) return false;
            enabled = ne;
            pressed = np;
            invalidateSelf();
            return true;
        }

        @Override public int getIntrinsicWidth() { return Math.round(10f * density); }
        @Override public int getIntrinsicHeight() { return Math.round(20f * density); }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.width() <= 0 || b.height() <= 0) return;
            float stroke = borderPaint.getStrokeWidth() * 0.5f;
            rect.set(b.left + stroke, b.top + stroke, b.right - stroke, b.bottom - stroke);
            float r = 1.5f * density;

            fillPaint.setColor(!enabled ? AMBER_DISABLED : pressed ? AMBER_BRIGHT : Color.rgb(255, 198, 86));
            borderPaint.setColor(!enabled ? BORDER_DISABLED : Color.rgb(255, 232, 165));
            canvas.drawRoundRect(rect, r, r, fillPaint);
            canvas.drawRoundRect(rect, r, r, borderPaint);

            notchPaint.setColor(!enabled ? Color.argb(90, 20, 14, 5) : Color.argb(175, 28, 18, 4));
            canvas.drawLine(rect.centerX(), rect.top + 4f * density, rect.centerX(), rect.bottom - 4f * density, notchPaint);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter colorFilter) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
