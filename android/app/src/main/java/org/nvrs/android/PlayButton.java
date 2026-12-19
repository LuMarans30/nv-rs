package org.nvrs.android;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Build;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.widget.Button;

/**
 * Centerpiece Home launch trigger in the Pip-Boy 3000 amber CRT style.
 * Visual state is driven directly by {@link State} so status updates live
 * inside the button without shifting footer layout.
 */
final class PlayButton extends View {
    enum State { READY, BUSY, DISABLED }

    private final float density;
    private final int minHeightPx;
    private final float cornerRadius;
    private final float padH;

    private final Paint wellPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scanPaint = new Paint();
    private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sweepPaint = new Paint(Paint.DITHER_FLAG);
    private final Paint innerRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint triPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final RectF frame = new RectF();
    private final RectF well = new RectF();
    private final Path wellClip = new Path();
    private final Path triangle = new Path();

    private final ValueAnimator breath = ValueAnimator.ofFloat(0f, (float) (Math.PI * 2.0));
    private final ValueAnimator sweep = ValueAnimator.ofFloat(0f, 1f);

    private Shader readyRestShader;
    private Shader readyFocusedShader;
    private float innerRadius;

    private State state = State.DISABLED;
    private CharSequence label = "PLAY";
    private float breathLevel = 1f;
    private float sweepProgress = -1f;
    private float sweepWidth;
    private boolean animating;

    PlayButton(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        minHeightPx = Math.round(58f * density);
        cornerRadius = 4f * density;
        padH = 18f * density;

        setClickable(true);
        setFocusable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        setContentDescription(label);
        setEnabled(false);

        scanPaint.setShader(createScanlineShader(density));

        sheenPaint.setStyle(Paint.Style.STROKE);
        sheenPaint.setStrokeWidth(Math.max(1f, density));

        innerRimPaint.setStyle(Paint.Style.STROKE);
        innerRimPaint.setStrokeWidth(Math.max(1f, density));

        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(Math.max(1.2f, 1.3f * density));

        glowPaint.setStyle(Paint.Style.STROKE);
        glowPaint.setStrokeWidth(Math.max(2.5f, 3.4f * density));

        textPaint.setTypeface(Page.condensedTypeface(true));
        textPaint.setTextSize(17.5f * getResources().getDisplayMetrics().scaledDensity);
        textPaint.setLetterSpacing(0.12f);
        textPaint.setTextAlign(Paint.Align.LEFT);

        breath.setDuration(3200L);
        breath.setRepeatCount(ValueAnimator.INFINITE);
        breath.setInterpolator(new LinearInterpolator());
        breath.addUpdateListener(a -> {
            float phase = (float) a.getAnimatedValue();
            // Subtle 6% brightness drift so it feels like a live CRT element, not a blinking ad.
            breathLevel = 0.94f + 0.06f * (float) Math.sin(phase);
            invalidate();
        });

        sweep.setDuration(1500L);
        sweep.setRepeatCount(ValueAnimator.INFINITE);
        sweep.setRepeatMode(ValueAnimator.RESTART);
        sweep.setInterpolator(new LinearInterpolator());
        sweep.addUpdateListener(a -> {
            sweepProgress = (float) a.getAnimatedValue();
            invalidate();
        });
    }

    private static BitmapShader createScanlineShader(float density) {
        int pitch = Math.max(3, Math.round(density * 1.8f));
        Bitmap tile = Bitmap.createBitmap(1, pitch, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < pitch; y++) {
            tile.setPixel(0, y, y < pitch / 2
                    ? Color.argb(10, 255, 196, 86)
                    : Color.argb(26, 0, 0, 0));
        }
        return new BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
    }

    void setState(State next, CharSequence text) {
        boolean changed = state != next || !TextUtils.equals(label, text);
        state = next;
        label = text == null ? "" : text;
        setEnabled(next == State.READY);
        setContentDescription(label);
        if (changed) {
            updateAnimators();
            invalidate();
        }
    }

    CharSequence getText() {
        return label;
    }

    @Override
    public CharSequence getAccessibilityClassName() {
        return Button.class.getName();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN && isEnabled()) {
            int haptic = Build.VERSION.SDK_INT >= 30
                    ? HapticFeedbackConstants.CONFIRM
                    : HapticFeedbackConstants.KEYBOARD_TAP;
            performHapticFeedback(haptic);
        }
        return super.onTouchEvent(event);
    }

    @Override
    protected void drawableStateChanged() {
        super.drawableStateChanged();
        float targetScale = isPressed() && isEnabled() ? 0.985f : 1f;
        if (getScaleX() != targetScale) {
            animate().cancel();
            animate().scaleX(targetScale).scaleY(targetScale)
                    .setDuration(isPressed() ? 55L : 110L)
                    .start();
        }
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int height = resolveSize(minHeightPx, heightMeasureSpec);
        int width = resolveSize(Math.round(180f * density), widthMeasureSpec);
        setMeasuredDimension(width, height);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0) return;

        float outerInset = glowPaint.getStrokeWidth() * 0.5f;
        frame.set(outerInset, outerInset, w - outerInset, h - outerInset);

        float gap = 2.2f * density;
        float wellInset = outerInset + gap;
        well.set(wellInset, wellInset, w - wellInset, h - wellInset);
        innerRadius = Math.max(0f, cornerRadius - gap);

        wellClip.reset();
        wellClip.addRoundRect(well, innerRadius, innerRadius, Path.Direction.CW);

        // Gradients depend on the well bounds; build them once here instead of every frame.
        readyRestShader = new LinearGradient(
                0f, well.top, 0f, well.bottom,
                Color.argb(68, 255, 182, 66),
                Color.argb(24, 255, 148, 36),
                Shader.TileMode.CLAMP);
        readyFocusedShader = new LinearGradient(
                0f, well.top, 0f, well.bottom,
                Color.argb(96, 255, 198, 96),
                Color.argb(42, 255, 156, 42),
                Shader.TileMode.CLAMP);

        sweepWidth = Math.max(80f * density, well.width() * 0.34f);
        sweepPaint.setShader(new LinearGradient(
                0f, 0f, sweepWidth, 0f,
                new int[] {
                        Color.TRANSPARENT,
                        Color.argb(24, 255, 182, 66),
                        Color.argb(68, 255, 206, 108),
                        Color.argb(24, 255, 182, 66),
                        Color.TRANSPARENT
                },
                new float[] { 0f, 0.25f, 0.5f, 0.75f, 1f },
                Shader.TileMode.CLAMP));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        updateAnimators();
    }

    @Override
    protected void onDetachedFromWindow() {
        stopAnimators();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        updateAnimators();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (breath != null) updateAnimators();
    }

    private boolean animationsAllowed() {
        if (!isAttachedToWindow() || getWindowVisibility() != VISIBLE || !isShown()) return false;
        if (Build.VERSION.SDK_INT >= 26) return ValueAnimator.areAnimatorsEnabled();
        return Settings.Global.getFloat(getContext().getContentResolver(),
                Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f;
    }

    private void updateAnimators() {
        if (!animationsAllowed() || state == State.DISABLED) {
            stopAnimators();
            return;
        }
        animating = true;
        if (state == State.READY) {
            if (sweep.isRunning()) sweep.cancel();
            sweepProgress = -1f;
            if (!breath.isRunning()) breath.start();
        } else {
            if (breath.isRunning()) breath.cancel();
            breathLevel = 1f;
            if (!sweep.isRunning()) sweep.start();
        }
    }

    private void stopAnimators() {
        if (!animating && !breath.isRunning() && !sweep.isRunning()) return;
        animating = false;
        breath.cancel();
        sweep.cancel();
        breathLevel = 1f;
        sweepProgress = -1f;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (frame.width() <= 0 || frame.height() <= 0) return;

        boolean pressed = isPressed() && state == State.READY;
        boolean focused = isFocused() && state == State.READY;

        // 1. Well fill
        if (pressed) {
            wellPaint.setShader(null);
            wellPaint.setAlpha(255);
            wellPaint.setColor(Page.AMBER);
        } else if (state == State.READY) {
            wellPaint.setShader(focused ? readyFocusedShader : readyRestShader);
            wellPaint.setAlpha(Math.min(255, Math.round(255 * breathLevel)));
        } else if (state == State.BUSY) {
            wellPaint.setShader(null);
            wellPaint.setAlpha(255);
            wellPaint.setColor(Color.argb(26, 255, 182, 66));
        } else {
            wellPaint.setShader(null);
            wellPaint.setAlpha(255);
            wellPaint.setColor(Color.argb(85, 8, 6, 3));
        }
        canvas.drawPath(wellClip, wellPaint);

        // 2. Scanlines inside the well (and busy sweep)
        if (!pressed) {
            canvas.save();
            canvas.clipPath(wellClip);
            canvas.drawRect(well, scanPaint);
            if (state == State.READY) {
                sheenPaint.setColor(Color.argb(Math.round(52 * breathLevel), 255, 224, 150));
                float y = well.top + density * 0.5f;
                canvas.drawLine(well.left + innerRadius, y, well.right - innerRadius, y, sheenPaint);
            } else if (state == State.BUSY && sweepProgress >= 0f && sweepWidth > 0f) {
                float x = well.left - sweepWidth + sweepProgress * (well.width() + sweepWidth);
                canvas.translate(x, 0f);
                canvas.drawRect(0f, well.top, sweepWidth, well.bottom, sweepPaint);
            }
            canvas.restore();
        }

        // 3. Continuous illuminated rim around the inset face.
        if (state == State.READY) {
            glowPaint.setColor(Color.argb(Math.round((pressed ? 110 : 48) * breathLevel), 255, 172, 48));
            canvas.drawRoundRect(frame, cornerRadius, cornerRadius, glowPaint);

            borderPaint.setColor(pressed || focused ? Page.AMBER_BRIGHT : Page.AMBER);
            canvas.drawRoundRect(frame, cornerRadius, cornerRadius, borderPaint);

            if (!pressed) {
                innerRimPaint.setColor(Color.argb(Math.round(78 * breathLevel), 255, 198, 96));
                canvas.drawRoundRect(well, innerRadius, innerRadius, innerRimPaint);
            }
        } else if (state == State.BUSY) {
            borderPaint.setColor(Page.BORDER);
            canvas.drawRoundRect(frame, cornerRadius, cornerRadius, borderPaint);
            innerRimPaint.setColor(Color.argb(46, 255, 182, 66));
            canvas.drawRoundRect(well, innerRadius, innerRadius, innerRimPaint);
        } else {
            borderPaint.setColor(Page.BORDER_DISABLED);
            canvas.drawRoundRect(frame, cornerRadius, cornerRadius, borderPaint);
        }

        // 4. Centered play triangle + label
        String shown = label.toString();
        boolean showTri = state != State.BUSY;
        float triHalfH = textPaint.getTextSize() * 0.30f;
        float triW = triHalfH * 1.65f;
        float triGap = 9f * density;
        float maxTextW = Math.max(0f, well.width() - padH * 2f - (showTri ? triW + triGap : 0f));

        if (textPaint.measureText(shown) > maxTextW) {
            // Keep long phase strings inside the face.
            int count = textPaint.breakText(shown, true, Math.max(0f, maxTextW - textPaint.measureText("…")), null);
            shown = count > 0 ? shown.substring(0, count).trim() + "…" : "";
        }

        float textW = textPaint.measureText(shown);
        float groupW = textW + (showTri ? triW + triGap : 0f);
        float startX = (getWidth() - groupW) * 0.5f;
        float cy = getHeight() * 0.5f;
        float baseline = cy - (textPaint.ascent() + textPaint.descent()) * 0.5f;

        int ink = pressed ? Page.BG
                : state == State.READY ? Page.AMBER_BRIGHT
                : state == State.BUSY ? Page.AMBER
                : Page.AMBER_DISABLED;

        if (state == State.READY && !pressed) {
            textPaint.setShadowLayer(2.6f * density, 0f, 0f, Color.argb(120, 255, 165, 30));
        } else {
            textPaint.clearShadowLayer();
        }
        textPaint.setColor(ink);

        if (showTri) {
            triangle.reset();
            triangle.moveTo(startX, cy - triHalfH);
            triangle.lineTo(startX + triW, cy);
            triangle.lineTo(startX, cy + triHalfH);
            triangle.close();

            triPaint.setColor(ink);
            if (state == State.DISABLED) {
                triPaint.setStyle(Paint.Style.STROKE);
                triPaint.setStrokeWidth(Math.max(1.2f, 1.3f * density));
            } else {
                triPaint.setStyle(Paint.Style.FILL);
            }
            if (state == State.READY && !pressed) {
                triPaint.setShadowLayer(2.2f * density, 0f, 0f, Color.argb(110, 255, 165, 30));
            } else {
                triPaint.clearShadowLayer();
            }
            canvas.drawPath(triangle, triPaint);
            startX += triW + triGap;
        }
        canvas.drawText(shown, startX, baseline, textPaint);
    }
}
