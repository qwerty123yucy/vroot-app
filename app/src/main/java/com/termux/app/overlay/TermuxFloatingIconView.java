package com.termux.app.overlay;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.os.SystemClock;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import androidx.annotation.NonNull;

/**
 * Compact floating vroot icon view hosted in {@code WindowManager} across foreground and
 * background. Supports system-timed long-press-to-drag within display-global safe bounds,
 * tap-to-return, and smooth 30fps-capped breathing indicators for background session activity.
 */
public final class TermuxFloatingIconView extends View {

    public interface HostCallbacks {
        void onFloatingIconClicked();
        void onDragStateChanged(boolean dragging);
        void onPositionUpdated(int x, int y);
        void onPositionSettled(int xPermille, int yPermille, int targetX, int targetY);
        void onRefreshDragBounds();
        void onViewportReconfigured();
    }

    /** 28dp borderless, shadowless squircle window. */
    public static final float SIZE_DP = 28f;
    public static final float EDGE_MARGIN_DP = 5f;
    public static final float TOP_MARGIN_DP = 4f;
    public static final float BOTTOM_MARGIN_DP = 12f;
    private static final long BREATH_FRAME_INTERVAL_MS = 33L;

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
    private int mActivePointerId = MotionEvent.INVALID_POINTER_ID;
    private final FloatingOverlayEngine.DragGestureController mGestureController =
        new FloatingOverlayEngine.DragGestureController();
    private FloatingOverlayEngine.SafeBounds mActiveDragBounds;
    private final Runnable mBreathStep = this::onBreathStep;
    private boolean mBreathStepScheduled = false;
    private final Runnable mLongPressRunnable;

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
        mLongPressRunnable = this::onLongPressTimeoutReached;
        setContentDescription("Return to vroot");
        setClickable(true);
        setLongClickable(true);
    }

    private void onLongPressTimeoutReached() {
        mCallbacks.onRefreshDragBounds();
        if (mGestureController.onLongPressTimeout(mWindowX, mWindowY)) {
            mIconDrawable.setTouching(true);
            mCallbacks.onDragStateChanged(true);
            triggerDragUnlockVibration();
        }
    }

    private void triggerDragUnlockVibration() {
        try {
            VibratorManager vm = getContext().getSystemService(VibratorManager.class);
            Vibrator vibrator = vm != null ? vm.getDefaultVibrator() : null;
            if (vibrator != null && vibrator.hasVibrator()) {
                vibrator.vibrate(
                    VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK),
                    VibrationAttributes.createForUsage(VibrationAttributes.USAGE_HARDWARE_FEEDBACK));
            }
        } catch (Throwable ignored) {
        }
    }

    public int getIconSizePx() {
        return mSizePx;
    }

    public boolean isDragging() {
        return mGestureController.isDragging();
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
        if (!mBreathStepScheduled) {
            mBreathStepScheduled = true;
            postOnAnimation(mBreathStep);
        }
    }

    public void stopBreathingImmediately() {
        mPulseController.reset();
        removeCallbacks(mBreathStep);
        mBreathStepScheduled = false;
        mIconDrawable.setPulseState(0, 0f);
    }

    private void onBreathStep() {
        FloatingOverlayEngine.PulseFrame frame = mPulseController.sample(SystemClock.uptimeMillis());
        if (!frame.active) {
            mBreathStepScheduled = false;
            mIconDrawable.setPulseState(0, 0f);
            return;
        }
        mIconDrawable.setPulseState(frame.sessionNumber, frame.wave);
        postOnAnimationDelayed(mBreathStep, BREATH_FRAME_INTERVAL_MS);
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility != View.VISIBLE) {
            abortTouchGesture(false);
            stopBreathingImmediately();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        abortTouchGesture(false);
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
            case MotionEvent.ACTION_DOWN: {
                removeCallbacks(mLongPressRunnable);
                mIconDrawable.setTouching(false);
                mActivePointerId = event.getPointerId(0);
                mCallbacks.onRefreshDragBounds();
                mGestureController.onDown(event.getRawX(), event.getRawY());
                long timeoutMs = Math.max(100L, (long) ViewConfiguration.getLongPressTimeout());
                postDelayed(mLongPressRunnable, timeoutMs);
                return true;
            }

            case MotionEvent.ACTION_MOVE: {
                if (mActivePointerId == MotionEvent.INVALID_POINTER_ID
                    || event.findPointerIndex(mActivePointerId) != 0) {
                    return true;
                }
                FloatingOverlayEngine.Position next = mGestureController.onMove(
                    event.getRawX(), event.getRawY(), mTouchSlop, mActiveDragBounds);
                if (!mGestureController.isPendingLongPress()) {
                    removeCallbacks(mLongPressRunnable);
                }
                if (next != null) {
                    boolean moved = (next.x != mWindowX) || (next.y != mWindowY);
                    mWindowX = next.x;
                    mWindowY = next.y;
                    if (moved) {
                        invalidate();
                        mCallbacks.onPositionUpdated(mWindowX, mWindowY);
                    }
                }
                return true;
            }

            case MotionEvent.ACTION_POINTER_UP: {
                int actionIndex = event.getActionIndex();
                if (event.getPointerId(actionIndex) == mActivePointerId) {
                    finishTouchUp();
                }
                return true;
            }

            case MotionEvent.ACTION_UP:
                finishTouchUp();
                return true;

            case MotionEvent.ACTION_CANCEL:
                abortTouchGesture(true);
                return true;

            default:
                return super.onTouchEvent(event);
        }
    }

    private void finishTouchUp() {
        removeCallbacks(mLongPressRunnable);
        mActivePointerId = MotionEvent.INVALID_POINTER_ID;
        mIconDrawable.setTouching(false);
        FloatingOverlayEngine.ReleaseAction action = mGestureController.onUp();
        if (action == FloatingOverlayEngine.ReleaseAction.CLICK) {
            performClick();
        } else if (action == FloatingOverlayEngine.ReleaseAction.SETTLE_DRAG) {
            settleFreePositionOnRelease();
        }
    }

    private void abortTouchGesture(boolean settleIfDragging) {
        removeCallbacks(mLongPressRunnable);
        mActivePointerId = MotionEvent.INVALID_POINTER_ID;
        mIconDrawable.setTouching(false);
        FloatingOverlayEngine.ReleaseAction action = mGestureController.onCancel();
        if (action == FloatingOverlayEngine.ReleaseAction.SETTLE_DRAG) {
            if (settleIfDragging) {
                settleFreePositionOnRelease();
            } else {
                mCallbacks.onDragStateChanged(false);
            }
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
            mCallbacks.onDragStateChanged(false);
            return;
        }
        FloatingOverlayEngine.FreeSettlement settlement =
            FloatingOverlayEngine.settleFreePosition(mActiveDragBounds, mWindowX, mWindowY);
        mWindowX = settlement.targetX;
        mWindowY = settlement.targetY;
        mCallbacks.onPositionSettled(
            settlement.xPermille, settlement.yPermille, settlement.targetX, settlement.targetY);
    }
}
