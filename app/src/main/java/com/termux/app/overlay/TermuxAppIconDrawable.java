package com.termux.app.overlay;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Clean, borderless vector drawable rendering Termux's native launcher icon ({@code >_} on a
 * rounded squircle) with restrained idle translucency and synchronized breathing cross-fade
 * ({@code >_} &harr; {@code >1}..{@code >N}) when background terminal sessions emit output.
 */
public final class TermuxAppIconDrawable extends Drawable {

    private static final int BODY_RGB = 0x000B1114;
    private static final int CHEVRON_RGB = 0x005EEAD4;
    private static final int GLYPH_RGB = 0x00FFFFFF;

    // Restrained high-transparency idle state (~33% body opacity) vs crisp pulse/touch peak (~87-92%)
    private static final int IDLE_BODY_ALPHA = 0x54;
    private static final int PEAK_BODY_ALPHA = 0xDE;
    private static final int TOUCH_BODY_ALPHA = 0xEC;

    private static final int IDLE_GLYPH_ALPHA = 0x86;
    private static final int PEAK_GLYPH_ALPHA = 0xFF;

    private static final int IDLE_SHADOW_ALPHA = 0x10;
    private static final int PEAK_SHADOW_ALPHA = 0x30;

    private static volatile Typeface sDigitTypeface;

    private final Paint mShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBodyPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mChevronPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mUnderscorePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mDigitPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);

    private final RectF mShadowRect = new RectF();
    private final RectF mBodyRect = new RectF();
    private final RectF mUnderscoreRect = new RectF();
    private final Path mChevronPath = new Path();

    private final float mDensity;
    private boolean mTouching = false;
    private int mPulseSessionNumber = 0;
    private float mPulseWave = 0f;
    private int mMasterAlpha = 255;

    private float mDigitCenterX = 0f;
    private float mDigitBaselineOne = 0f;
    private float mDigitBaselineTwo = 0f;
    private float mDigitSizeOne = 12f;
    private float mDigitSizeTwo = 10f;

    private int mCachedLeft = Integer.MIN_VALUE;
    private int mCachedTop = Integer.MIN_VALUE;
    private int mCachedRight = Integer.MIN_VALUE;
    private int mCachedBottom = Integer.MIN_VALUE;

    public TermuxAppIconDrawable(@NonNull Context context) {
        float density = context.getResources().getDisplayMetrics().density;
        mDensity = density > 0f ? density : 1f;
        mShadowPaint.setStyle(Paint.Style.FILL);
        mBodyPaint.setStyle(Paint.Style.FILL);
        mChevronPaint.setStyle(Paint.Style.FILL);
        mUnderscorePaint.setStyle(Paint.Style.FILL);
        mDigitPaint.setStyle(Paint.Style.FILL);
        mDigitPaint.setTextAlign(Paint.Align.CENTER);
        mDigitPaint.setTypeface(resolveDigitTypeface(context));
        syncColors();
    }

    private static Typeface resolveDigitTypeface(@NonNull Context context) {
        Typeface cached = sDigitTypeface;
        if (cached != null) return cached;
        try {
            cached = Typeface.createFromAsset(context.getAssets(), "fonts/JetBrainsMonoNL-Bold.ttf");
        } catch (Throwable ignored) {
            cached = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD);
        }
        sDigitTypeface = cached;
        return cached;
    }

    public void setTouching(boolean touching) {
        if (mTouching != touching) {
            mTouching = touching;
            syncColors();
            invalidateSelf();
        }
    }

    public void setPulseState(int sessionNumber, float wave) {
        int normSession = sessionNumber > 0 ? sessionNumber : 0;
        float normWave = normSession > 0 ? Math.max(0f, Math.min(1f, wave)) : 0f;
        if (mPulseSessionNumber != normSession || Math.abs(mPulseWave - normWave) > 0.002f) {
            mPulseSessionNumber = normSession;
            mPulseWave = normWave;
            syncColors();
            invalidateSelf();
        }
    }

    private static int lerpInt(int a, int b, float t) {
        return Math.round(a + (b - a) * t);
    }

    private void syncColors() {
        float emphasis = mTouching ? 1f : mPulseWave;
        int targetBodyPeak = mTouching ? TOUCH_BODY_ALPHA : PEAK_BODY_ALPHA;

        int bodyA = scaleAlpha(lerpInt(IDLE_BODY_ALPHA, targetBodyPeak, emphasis));
        int chevronA = scaleAlpha(lerpInt(IDLE_GLYPH_ALPHA, PEAK_GLYPH_ALPHA, emphasis));
        int shadowA = scaleAlpha(lerpInt(IDLE_SHADOW_ALPHA, PEAK_SHADOW_ALPHA, emphasis));

        float labelMix = (mPulseSessionNumber > 0) ? mPulseWave : 0f;
        final float split = 0.32f;
        int underscoreA;
        int digitA;
        if (labelMix <= 0f) {
            underscoreA = chevronA;
            digitA = 0;
        } else if (labelMix < split) {
            float u = 1f - (labelMix / split);
            underscoreA = Math.round(chevronA * u);
            digitA = 0;
        } else {
            underscoreA = 0;
            float d = (labelMix - split) / (1f - split);
            digitA = scaleAlpha(Math.round(PEAK_GLYPH_ALPHA * d));
        }

        mShadowPaint.setColor(shadowA << 24);
        mBodyPaint.setColor((bodyA << 24) | BODY_RGB);
        mChevronPaint.setColor((chevronA << 24) | CHEVRON_RGB);
        mUnderscorePaint.setColor((underscoreA << 24) | GLYPH_RGB);
        mDigitPaint.setColor((digitA << 24) | GLYPH_RGB);
    }

    private int scaleAlpha(int baseAlpha) {
        return Math.max(0, Math.min(255, (baseAlpha * mMasterAlpha + 127) / 255));
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        super.onBoundsChange(bounds);
        rebuildGeometry(bounds);
    }

    private void rebuildGeometry(Rect b) {
        if (b == null) return;
        if (b.left == mCachedLeft && b.top == mCachedTop && b.right == mCachedRight && b.bottom == mCachedBottom) {
            return;
        }
        mCachedLeft = b.left;
        mCachedTop = b.top;
        mCachedRight = b.right;
        mCachedBottom = b.bottom;

        float w = b.width();
        float h = b.height();
        if (w <= 0f || h <= 0f) return;

        float inset = Math.min(Math.min(w, h) * 0.05f, 1.5f * mDensity);
        float shadowDy = Math.min(inset, 0.85f * mDensity);

        float side = Math.min(w - inset * 2f, h - inset * 2f);
        float left = b.exactCenterX() - side * 0.5f;
        float top = b.exactCenterY() - side * 0.5f;
        mBodyRect.set(left, top, left + side, top + side);
        mShadowRect.set(left, top + shadowDy, left + side, top + side + shadowDy);

        float safeStart = 18f;
        float safeSpan = 72f;
        float scale = side / safeSpan;

        mChevronPath.reset();
        float[][] pts = FloatingOverlayEngine.CHEVRON_POINTS;
        for (int i = 0; i < pts.length; i++) {
            float px = left + (pts[i][0] - safeStart) * scale;
            float py = top + (pts[i][1] - safeStart) * scale;
            if (i == 0) {
                mChevronPath.moveTo(px, py);
            } else {
                mChevronPath.lineTo(px, py);
            }
        }
        mChevronPath.close();

        mUnderscoreRect.set(
            left + (FloatingOverlayEngine.UNDERSCORE_LEFT - safeStart) * scale,
            top + (FloatingOverlayEngine.UNDERSCORE_TOP - safeStart) * scale,
            left + (FloatingOverlayEngine.UNDERSCORE_RIGHT - safeStart) * scale,
            top + (FloatingOverlayEngine.UNDERSCORE_BOTTOM - safeStart) * scale
        );

        mDigitCenterX = left + (67.0f - safeStart) * scale;
        float chevronCenterY = top + (54f - safeStart) * scale;
        Rect capBounds = new Rect();

        mDigitSizeOne = 34f * scale;
        mDigitPaint.setTextSize(mDigitSizeOne);
        mDigitPaint.getTextBounds("8", 0, 1, capBounds);
        mDigitBaselineOne = chevronCenterY - (capBounds.top + capBounds.bottom) * 0.5f;

        mDigitSizeTwo = 24f * scale;
        mDigitPaint.setTextSize(mDigitSizeTwo);
        mDigitPaint.getTextBounds("10", 0, 2, capBounds);
        mDigitBaselineTwo = chevronCenterY - (capBounds.top + capBounds.bottom) * 0.5f;
    }

    @Override
    public void draw(@NonNull Canvas canvas) {
        Rect b = getBounds();
        if (b.isEmpty()) return;
        rebuildGeometry(b);

        float cornerRadius = mBodyRect.width() * 0.24f;
        if ((mShadowPaint.getColor() >>> 24) > 0) {
            canvas.drawRoundRect(mShadowRect, cornerRadius, cornerRadius, mShadowPaint);
        }
        canvas.drawRoundRect(mBodyRect, cornerRadius, cornerRadius, mBodyPaint);
        canvas.drawPath(mChevronPath, mChevronPaint);

        if ((mUnderscorePaint.getColor() >>> 24) > 0) {
            canvas.drawRect(mUnderscoreRect, mUnderscorePaint);
        }
        if (mPulseSessionNumber > 0 && (mDigitPaint.getColor() >>> 24) > 0) {
            String label = Integer.toString(mPulseSessionNumber);
            if (label.length() == 1) {
                mDigitPaint.setTextSize(mDigitSizeOne);
                canvas.drawText(label, mDigitCenterX, mDigitBaselineOne, mDigitPaint);
            } else {
                mDigitPaint.setTextSize(mDigitSizeTwo);
                canvas.drawText(label, mDigitCenterX, mDigitBaselineTwo, mDigitPaint);
            }
        }
    }

    @Override
    public void setAlpha(int alpha) {
        int clamped = Math.max(0, Math.min(255, alpha));
        if (mMasterAlpha != clamped) {
            mMasterAlpha = clamped;
            syncColors();
            invalidateSelf();
        }
    }

    @Override
    public void setColorFilter(@Nullable ColorFilter colorFilter) {
        mBodyPaint.setColorFilter(colorFilter);
        mChevronPaint.setColorFilter(colorFilter);
        mUnderscorePaint.setColorFilter(colorFilter);
        mDigitPaint.setColorFilter(colorFilter);
        invalidateSelf();
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
