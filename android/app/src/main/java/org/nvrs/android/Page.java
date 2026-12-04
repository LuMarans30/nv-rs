package org.nvrs.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.*;

import java.util.Locale;

/**
 * New Vegas amber CRT launcher chrome built purely from platform views and
 * drawables.
 */
abstract class Page extends Activity {
    static final int BG = Color.rgb(11, 9, 5);
    static final int BG_SCAN = Color.rgb(16, 12, 6);
    static final int PANEL = Color.rgb(20, 16, 8);
    static final int INPUT_BG = Color.rgb(8, 6, 3);
    static final int BORDER = Color.rgb(107, 75, 24);
    static final int AMBER = Color.rgb(255, 182, 66);
    static final int AMBER_DIM = Color.rgb(184, 132, 46);
    static final int AMBER_DISABLED = Color.rgb(98, 72, 30);
    static final int ERROR_INK = Color.rgb(255, 118, 84);
    static final int DIALOG_THEME = android.R.style.Theme_Material_Dialog_Alert;

    LinearLayout body;
    private LinearLayout root;

    int dp(int size) {
        return dp(this, size);
    }

    static int dp(Activity activity, int size) {
        return Math.round(size * activity.getResources().getDisplayMetrics().density);
    }

    static void styleWindow(Activity activity) {
        Window window = activity.getWindow();
        window.setStatusBarColor(BG);
        window.setNavigationBarColor(BG);
        if (Build.VERSION.SDK_INT >= 26) {
            View decor = window.getDecorView();
            decor.setSystemUiVisibility(decor.getSystemUiVisibility()
                    & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
    }

    static Drawable crtBackground(Activity activity) {
        Bitmap stripe = Bitmap.createBitmap(1, 4, Bitmap.Config.ARGB_8888);
        stripe.setPixel(0, 0, BG);
        stripe.setPixel(0, 1, BG);
        stripe.setPixel(0, 2, BG_SCAN);
        stripe.setPixel(0, 3, BG_SCAN);
        BitmapDrawable drawable = new BitmapDrawable(activity.getResources(), stripe);
        drawable.setTileModeXY(Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
        return drawable;
    }

    static Drawable box(Activity activity, int fill, int stroke, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(activity, radiusDp));
        drawable.setStroke(dp(activity, 1), stroke);
        return drawable;
    }

    static void styleButton(Activity activity, Button btn, boolean primary) {
        int restFill = primary ? Color.argb(56, 255, 182, 66) : Color.argb(24, 255, 182, 66);
        int restBorder = primary ? AMBER : BORDER;
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] { -android.R.attr.state_enabled },
                box(activity, Color.TRANSPARENT, Color.rgb(58, 43, 18), 2));
        bg.addState(new int[] { android.R.attr.state_pressed }, box(activity, AMBER, AMBER, 2));
        bg.addState(new int[] { android.R.attr.state_focused }, box(activity, Color.argb(80, 255, 182, 66), AMBER, 2));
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
        btn.setMinimumHeight(dp(activity, 48));
        int h = dp(activity, 14);
        int v = dp(activity, 10);
        btn.setPadding(h, v, h, v);
    }

    static void styleInput(Activity activity, EditText input) {
        input.setBackground(box(activity, INPUT_BG, BORDER, 2));
        input.setTextColor(AMBER);
        input.setHintTextColor(AMBER_DISABLED);
        input.setHighlightColor(Color.argb(80, 255, 182, 66));
        input.setTypeface(Typeface.MONOSPACE);
        int p = dp(activity, 10);
        input.setPadding(p, p, p, p);
    }

    static void styleSwitch(Switch toggle) {
        toggle.setTextColor(AMBER);
        toggle.setTypeface(Typeface.MONOSPACE);
        toggle.setTextSize(14);
        toggle.setThumbTintList(new ColorStateList(
                new int[][] { new int[] { android.R.attr.state_checked }, new int[0] },
                new int[] { AMBER, AMBER_DIM }));
        toggle.setTrackTintList(new ColorStateList(
                new int[][] { new int[] { android.R.attr.state_checked }, new int[0] },
                new int[] { BORDER, Color.rgb(42, 32, 16) }));
    }

    void page(String title) {
        page(title, false);
    }

    void page(String title, boolean centered) {
        styleWindow(this);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackground(crtBackground(this));
        scroll.setFillViewport(true);
        root = body = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        if (centered)
            root.setGravity(Gravity.CENTER_VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);
        setContentView(scroll);
        setTitle(title);

        TextView tag = label("[ FALLOUT: NEW VEGAS ]");
        tag.setTextSize(13);
        tag.setTextColor(AMBER_DIM);
        tag.setTypeface(Typeface.MONOSPACE);
        tag.setLetterSpacing(0.12f);

        TextView heading = label(title.toUpperCase(Locale.ROOT));
        heading.setTextSize(28);
        heading.setTextColor(AMBER);
        heading.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        heading.setLetterSpacing(0.06f);
        if (Build.VERSION.SDK_INT >= 28)
            heading.setAccessibilityHeading(true);

        View rule = new View(this);
        rule.setBackgroundColor(AMBER);
        LinearLayout.LayoutParams ruleParams = new LinearLayout.LayoutParams(-1, dp(2));
        ruleParams.topMargin = dp(6);
        ruleParams.bottomMargin = dp(6);
        root.addView(rule, ruleParams);
    }

    void section(String title) {
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setBackground(box(this, PANEL, BORDER, 2));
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
        if (Build.VERSION.SDK_INT >= 28)
            heading.setAccessibilityHeading(true);
        heading.setPadding(0, 0, 0, dp(6));

        View divider = new View(this);
        divider.setBackgroundColor(BORDER);
        LinearLayout.LayoutParams divParams = new LinearLayout.LayoutParams(-1, dp(1));
        divParams.bottomMargin = dp(8);
        body.addView(divider, divParams);
    }

    TextView label(String text) {
        TextView value = new TextView(this);
        value.setText(text);
        value.setTextColor(AMBER_DIM);
        value.setTextSize(14);
        value.setLineSpacing(0f, 1.2f);
        body.addView(value);
        return value;
    }

    Button button(String text, Runnable click) {
        return addButton(text, click, false);
    }

    Button primaryButton(String text, Runnable click) {
        return addButton(text, click, true);
    }

    private Button addButton(String text, Runnable click, boolean primary) {
        Button btn = new Button(this);
        btn.setText(text);
        styleButton(this, btn, primary);
        btn.setOnClickListener(v -> click.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        body.addView(btn, lp);
        return btn;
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
        heading.setPadding(dp(activity, 20), dp(activity, 16), dp(activity, 20), dp(activity, 10));
        header.addView(heading);
        View divider = new View(activity);
        divider.setBackgroundColor(BORDER);
        LinearLayout.LayoutParams divParams = new LinearLayout.LayoutParams(-1, dp(activity, 1));
        divParams.leftMargin = dp(activity, 14);
        divParams.rightMargin = dp(activity, 14);
        header.addView(divider, divParams);
        return new AlertDialog.Builder(activity, DIALOG_THEME).setCustomTitle(header);
    }

    static AlertDialog showDialog(Activity activity, AlertDialog.Builder builder) {
        AlertDialog dialog = builder.create();
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(box(activity, PANEL, AMBER, 2));
        }
        View message = dialog.findViewById(android.R.id.message);
        if (message instanceof TextView) {
            TextView tv = (TextView) message;
            tv.setTextColor(AMBER_DIM);
            tv.setTextSize(13);
            tv.setLineSpacing(0f, 1.2f);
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
}
