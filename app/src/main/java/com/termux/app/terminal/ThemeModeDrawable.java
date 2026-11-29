package com.termux.app.terminal;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.theme.TermuxThemeUtils;

/**
 * Crisp vector-drawn icon for the drawer theme toggle button:
 * - {@link TermuxThemeUtils#NIGHT_MODE_SYSTEM}: half-filled contrast circle (Auto)
 * - {@link TermuxThemeUtils#NIGHT_MODE_LIGHT}: sun (Day / Warm Paper)
 * - {@link TermuxThemeUtils#NIGHT_MODE_DARK}: crescent moon (Night)
 */
public final class ThemeModeDrawable extends Drawable {

    private final Paint mStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mArcRect = new RectF();
    private final Path mMoonPath = new Path();
    private final Path mCutoutPath = new Path();

    private String mMode = TermuxThemeUtils.NIGHT_MODE_SYSTEM;
    private int mColor = 0xFFFFFFFF;
    private int mLastMoonWidth = -1;
    private int mLastMoonHeight = -1;

    public ThemeModeDrawable() {
        mStrokePaint.setStyle(Paint.Style.STROKE);
        mStrokePaint.setStrokeCap(Paint.Cap.ROUND);
        mStrokePaint.setStrokeJoin(Paint.Join.ROUND);
        mFillPaint.setStyle(Paint.Style.FILL);
        setTintColor(mColor);
    }

    public void setMode(@Nullable String mode) {
        String normalized = TermuxThemeUtils.normalizeNightMode(mode);
        if (normalized == null) normalized = TermuxThemeUtils.NIGHT_MODE_SYSTEM;
        if (!normalized.equals(mMode)) {
            mMode = normalized;
            invalidateSelf();
        }
    }

    public void setTintColor(int color) {
        if (mColor != color) {
            mColor = color;
            mStrokePaint.setColor(color);
            mFillPaint.setColor(color);
            invalidateSelf();
        } else {
            mStrokePaint.setColor(color);
            mFillPaint.setColor(color);
        }
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        super.onBoundsChange(bounds);
        mLastMoonWidth = -1;
        mLastMoonHeight = -1;
    }

    @Override
    public void draw(@NonNull Canvas canvas) {
        Rect bounds = getBounds();
        int w = bounds.width();
        int h = bounds.height();
        if (w <= 0 || h <= 0) return;

        float size = Math.min(w, h) * 0.56f;
        float cx = bounds.exactCenterX();
        float cy = bounds.exactCenterY();
        float stroke = Math.max(1.5f, size * 0.085f);
        mStrokePaint.setStrokeWidth(stroke);

        if (TermuxThemeUtils.NIGHT_MODE_LIGHT.equals(mMode)) {
            drawSun(canvas, cx, cy, size);
        } else if (TermuxThemeUtils.NIGHT_MODE_DARK.equals(mMode)) {
            drawMoon(canvas, cx, cy, size, w, h);
        } else {
            drawAutoContrast(canvas, cx, cy, size);
        }
    }

    private void drawAutoContrast(Canvas canvas, float cx, float cy, float size) {
        float r = size * 0.39f;
        canvas.drawCircle(cx, cy, r, mStrokePaint);
        mArcRect.set(cx - r, cy - r, cx + r, cy + r);
        canvas.drawArc(mArcRect, 90f, 180f, true, mFillPaint);
    }

    private void drawSun(Canvas canvas, float cx, float cy, float size) {
        float coreR = size * 0.21f;
        canvas.drawCircle(cx, cy, coreR, mFillPaint);

        float inner = size * 0.32f;
        float outer = size * 0.44f;
        for (int i = 0; i < 8; i++) {
            double rad = Math.toRadians(i * 45.0);
            float cos = (float) Math.cos(rad);
            float sin = (float) Math.sin(rad);
            canvas.drawLine(cx + cos * inner, cy + sin * inner, cx + cos * outer, cy + sin * outer, mStrokePaint);
        }
    }

    private void drawMoon(Canvas canvas, float cx, float cy, float size, int w, int h) {
        if (mLastMoonWidth != w || mLastMoonHeight != h) {
            mLastMoonWidth = w;
            mLastMoonHeight = h;
            float r = size * 0.40f;
            mMoonPath.reset();
            mMoonPath.addCircle(cx, cy, r, Path.Direction.CW);
            mCutoutPath.reset();
            mCutoutPath.addCircle(cx + r * 0.42f, cy - r * 0.28f, r * 0.82f, Path.Direction.CW);
            mMoonPath.op(mCutoutPath, Path.Op.DIFFERENCE);
        }
        canvas.drawPath(mMoonPath, mFillPaint);
    }

    @Override
    public void setAlpha(int alpha) {
        mStrokePaint.setAlpha(alpha);
        mFillPaint.setAlpha(alpha);
    }

    @Override
    public void setColorFilter(@Nullable ColorFilter colorFilter) {
        mStrokePaint.setColorFilter(colorFilter);
        mFillPaint.setColorFilter(colorFilter);
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

}
