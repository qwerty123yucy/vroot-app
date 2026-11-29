package com.termux.app.overlay;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.LinearInterpolator;

import androidx.annotation.NonNull;

/**
 * Compact floating Termux app-icon view hosted in {@code WindowManager} while Termux runs in the
 * background. Supports free 2D placement anywhere within display-global safe bounds (no forced
 * horizontal edge snapping), tap-to-return, and smooth 30fps-capped breathing session indicators.
 */
public final class TermuxFloatingIconView extends View {

    public interface HostCallbacks {
        void onFloatingIconClicked();
        void onPositionUpdated(int x, int y);
        void onPositionSettled(int xPermille, int yPermille, int targetX, int targetY);
        void onRefreshDragBounds();
        void onViewportReconfigured();
    }

    /** 31dp total window (~28dp visual squircle body + 1.5dp ambient shadow padding). */
    public static final float SIZE_DP = 31f;
    public static final float EDGE_MARGIN_DP = 5f;
    public static final float TOP_MARGIN_DP = 4f;
    public static final float BOTTOM_MARGIN_DP = 12f;
    private static final long MIN_BREATH_FRAME_INTERVAL_MS = 33L;

    private final TermuxAppIconDrawable mIconDrawable;
    private final HostCallbacks mCallbacks;
    private final FloatingOverlayEngine.SessionPulseController mPulseController =
        new FloatingOverlayEngine.SessionPulseController();
    private final int mSizePx;
    private final int mTouchSlop;

    private int mLastOrientation;
    private int mLastScreenWidthDp;
    private int mLastScreenHeightDp;

    private int mWindowX = 0;
    private int mWindowY = 0;
    private float mDownRawX = 0f;
    private float mDownRawY = 0f;
    private int mDownStartX = 0;
    private int mDownStartY = 0;
    private boolean mDragging = false;
    private long mLastBreathDrawMs = 0L;
    private FloatingOverlayEngine.SafeBounds mActiveDragBounds;
    private ValueAnimator mBreathAnimator;

    public TermuxFloatingIconView(@NonNull Context context, @NonNull HostCallbacks callbacks) {
        super(context);
        mCallbacks = callbacks;
        Configuration cfg = context.getResources().getConfiguration();
        mLastOrientation = cfg.orientation;
        mLastScreenWidthDp = cfg.screenWidthDp;
        mLastScreenHeightDp = cfg.screenHeightDp;

        float density = context.getResources().getDisplayMetrics().density;
        mSizePx = Math.max(22, Math.round(SIZE_DP * density));
        mTouchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        mIconDrawable = new TermuxAppIconDrawable(context);
        mIconDrawable.setCallback(this);
        setContentDescription("Return to vroot");
        setClickable(true);
    }

    public int getIconSizePx() {
        return mSizePx;
    }

    public boolean isDragging() {
        return mDragging;
    }

    public void setWindowPosition(int x, int y) {
        mWindowX = x;
        mWindowY = y;
    }

    public int getWindowX() {
        return mWindowX;
    }

    public int getWindowY() {
        return mWindowY;
    }

    public void beginDragSession(@NonNull FloatingOverlayEngine.SafeBounds bounds) {
        mActiveDragBounds = bounds;
    }

    /** Records activity in 1-based {@code sessionNumber} and starts/extends smooth breathing. */
    public void notifySessionActivity(int sessionNumber) {
        if (sessionNumber <= 0 || !isAttachedToWindow()) return;
        long now = SystemClock.uptimeMillis();
        mPulseController.onSessionActivity(sessionNumber, now);
        ensureBreathAnimatorRunning();
    }

    public void stopBreathingImmediately() {
        mPulseController.reset();
        cancelBreathAnimator();
        mIconDrawable.setPulseState(0, 0f);
    }

    private void ensureBreathAnimatorRunning() {
        if (mBreathAnimator != null && mBreathAnimator.isRunning()) {
            return;
        }
        mLastBreathDrawMs = 0L;
        mBreathAnimator = ValueAnimator.ofFloat(0f, 1f);
        mBreathAnimator.setDuration(FloatingOverlayEngine.BREATH_PERIOD_MS);
        mBreathAnimator.setRepeatCount(ValueAnimator.INFINITE);
        mBreathAnimator.setInterpolator(new LinearInterpolator());
        mBreathAnimator.addUpdateListener(anim -> {
            long now = SystemClock.uptimeMillis();
            FloatingOverlayEngine.PulseFrame frame = mPulseController.sample(now);
            if (!frame.active) {
                mIconDrawable.setPulseState(0, 0f);
                cancelBreathAnimator();
                return;
            }
            if (now - mLastBreathDrawMs < MIN_BREATH_FRAME_INTERVAL_MS && frame.wave > 0.02f) {
                return;
            }
            mLastBreathDrawMs = now;
            mIconDrawable.setPulseState(frame.sessionNumber, frame.wave);
        });
        mBreathAnimator.start();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility != View.VISIBLE) {
            stopBreathingImmediately();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        mIconDrawable.setTouching(false);
        stopBreathingImmediately();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(mSizePx, mSizePx);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        mIconDrawable.setBounds(0, 0, w, h);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        mIconDrawable.draw(canvas);
    }

    @Override
    protected boolean verifyDrawable(@NonNull android.graphics.drawable.Drawable who) {
        return who == mIconDrawable || super.verifyDrawable(who);
    }

    @Override
    protected void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (newConfig == null) return;
        boolean displayGeometryChanged = newConfig.orientation != mLastOrientation
            || newConfig.screenWidthDp != mLastScreenWidthDp
            || newConfig.screenHeightDp != mLastScreenHeightDp;
        if (displayGeometryChanged) {
            mLastOrientation = newConfig.orientation;
            mLastScreenWidthDp = newConfig.screenWidthDp;
            mLastScreenHeightDp = newConfig.screenHeightDp;
            mCallbacks.onViewportReconfigured();
        }
    }

    @Override
    @SuppressLint("ClickableViewAccessibility")
    public boolean onTouchEvent(MotionEvent event) {
        if (event == null) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mIconDrawable.setTouching(true);
                mDragging = false;
                mDownRawX = event.getRawX();
                mDownRawY = event.getRawY();
                mCallbacks.onRefreshDragBounds();
                mDownStartX = mWindowX;
                mDownStartY = mWindowY;
                return true;

            case MotionEvent.ACTION_MOVE: {
                float dx = event.getRawX() - mDownRawX;
                float dy = event.getRawY() - mDownRawY;
                if (!mDragging && (dx * dx + dy * dy) > (float) (mTouchSlop * mTouchSlop)) {
                    mDragging = true;
                }
                if (mDragging && mActiveDragBounds != null) {
                    int candidateX = mDownStartX + Math.round(dx);
                    int candidateY = mDownStartY + Math.round(dy);
                    FloatingOverlayEngine.Position clamped =
                        FloatingOverlayEngine.clampDragPosition(mActiveDragBounds, candidateX, candidateY);
                    mWindowX = clamped.x;
                    mWindowY = clamped.y;
                    mCallbacks.onPositionUpdated(mWindowX, mWindowY);
                }
                return true;
            }

            case MotionEvent.ACTION_UP:
                mIconDrawable.setTouching(false);
                if (!mDragging) {
                    performClick();
                } else {
                    settleFreePositionOnRelease();
                }
                mDragging = false;
                return true;

            case MotionEvent.ACTION_CANCEL:
                mIconDrawable.setTouching(false);
                if (mDragging) {
                    settleFreePositionOnRelease();
                }
                mDragging = false;
                return true;

            default:
                return super.onTouchEvent(event);
        }
    }

    @Override
    public boolean performClick() {
        super.performClick();
        mCallbacks.onFloatingIconClicked();
        return true;
    }

    private void settleFreePositionOnRelease() {
        if (mActiveDragBounds == null) {
            return;
        }
        FloatingOverlayEngine.FreeSettlement settlement =
            FloatingOverlayEngine.settleFreePosition(mActiveDragBounds, mWindowX, mWindowY);
        mWindowX = settlement.targetX;
        mWindowY = settlement.targetY;
        mCallbacks.onPositionUpdated(settlement.targetX, settlement.targetY);
        mCallbacks.onPositionSettled(
            settlement.xPermille, settlement.yPermille, settlement.targetX, settlement.targetY);
    }

    private void cancelBreathAnimator() {
        if (mBreathAnimator != null) {
            mBreathAnimator.cancel();
            mBreathAnimator = null;
        }
    }
}
