package com.termux.app.overlay;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.media.AudioAttributes;
import android.os.Build;
import android.os.SystemClock;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.LinearInterpolator;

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
    private int mActivePointerId = MotionEvent.INVALID_POINTER_ID;
    private final FloatingOverlayEngine.DragGestureController mGestureController =
        new FloatingOverlayEngine.DragGestureController();
    private long mLastBreathDrawMs = 0L;
    private FloatingOverlayEngine.SafeBounds mActiveDragBounds;
    private ValueAnimator mBreathAnimator;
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

    private static final long DRAG_UNLOCK_VIBRATE_MS = 32L;

    private void onLongPressTimeoutReached() {
        mCallbacks.onRefreshDragBounds();
        if (mGestureController.onLongPressTimeout(mWindowX, mWindowY)) {
            mIconDrawable.setTouching(true);
            mCallbacks.onDragStateChanged(true);
            triggerDragUnlockVibration();
        }
    }

    @SuppressWarnings("deprecation")
    private void triggerDragUnlockVibration() {
        try {
            Context ctx = getContext().getApplicationContext();
            Vibrator vibrator;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager vm = (VibratorManager) ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                vibrator = vm != null ? vm.getDefaultVibrator() : null;
            } else {
                vibrator = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (vibrator == null || !vibrator.hasVibrator()) {
                performHapticFeedback(
                    HapticFeedbackConstants.LONG_PRESS,
                    HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                vibrator.vibrate(
                    VibrationEffect.createOneShot(DRAG_UNLOCK_VIBRATE_MS, VibrationEffect.DEFAULT_AMPLITUDE),
                    VibrationAttributes.createForUsage(VibrationAttributes.USAGE_HARDWARE_FEEDBACK));
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                vibrator.vibrate(
                    VibrationEffect.createOneShot(DRAG_UNLOCK_VIBRATE_MS, VibrationEffect.DEFAULT_AMPLITUDE),
                    new VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_HARDWARE_FEEDBACK)
                        .build());
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(
                    VibrationEffect.createOneShot(DRAG_UNLOCK_VIBRATE_MS, VibrationEffect.DEFAULT_AMPLITUDE),
                    new AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .build());
            } else {
                vibrator.vibrate(DRAG_UNLOCK_VIBRATE_MS);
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
                    mWindowX = next.x;
                    mWindowY = next.y;
                    mCallbacks.onPositionUpdated(mWindowX, mWindowY);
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

    private void cancelBreathAnimator() {
        if (mBreathAnimator != null) {
            mBreathAnimator.cancel();
            mBreathAnimator = null;
        }
    }
}
