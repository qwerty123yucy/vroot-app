package com.termux.app.overlay;

import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Resources;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.SparseLongArray;
import android.view.Choreographer;
import android.view.Display;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.TermuxActivity;
import com.termux.app.TermuxService;
import com.termux.shared.logger.Logger;
import com.termux.shared.packages.PermissionUtils;
import com.termux.shared.settings.preferences.TermuxAppSharedPreferences;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Process-wide coordinator bridging Android lifecycle/WindowManager side effects with the pure
 * {@link FloatingOverlayEngine}. Completely decoupled from {@code TermuxService}'s WakeLock.
 */
public final class TermuxFloatingOverlayManager implements Application.ActivityLifecycleCallbacks {

    private static final String LOG_TAG = "TermuxFloatingOverlay";
    private static final long SESSION_PULSE_DEBOUNCE_MS = 120L;

    private static volatile TermuxFloatingOverlayManager sInstance;

    private final Context mAppContext;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final FloatingOverlayEngine mEngine = new FloatingOverlayEngine();
    private final AtomicBoolean mReconcileScheduled = new AtomicBoolean(false);
    private final SparseLongArray mLastPulseMsBySession = new SparseLongArray();

    @Nullable
    private TermuxService mActiveService;
    @Nullable
    private TermuxFloatingIconView mAttachedView;
    @Nullable
    private WindowManager.LayoutParams mLayoutParams;
    private int mPendingWindowX = 0;
    private int mPendingWindowY = 0;
    private boolean mFrameUpdateScheduled = false;
    private boolean mScreenReceiverRegistered = false;
    private boolean mScreenInteractive = true;

    private final Choreographer.FrameCallback mPositionFrameCallback = frameTimeNanos -> {
        mFrameUpdateScheduled = false;
        applyWindowLayoutOnMainThread(mPendingWindowX, mPendingWindowY, false);
    };

    private final BroadcastReceiver mScreenStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                mScreenInteractive = false;
                if (mAttachedView != null) {
                    mAttachedView.stopBreathingImmediately();
                }
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                mScreenInteractive = true;
            }
        }
    };

    private TermuxFloatingOverlayManager(@NonNull Context context) {
        mAppContext = context.getApplicationContext();
        mEngine.setInvalidationListener(this::scheduleReconcile);
        syncPreferenceAndPermission(mAppContext);
    }

    public static TermuxFloatingOverlayManager getInstance(@NonNull Context context) {
        if (sInstance == null) {
            synchronized (TermuxFloatingOverlayManager.class) {
                if (sInstance == null) {
                    sInstance = new TermuxFloatingOverlayManager(context);
                }
            }
        }
        return sInstance;
    }

    public static void init(@NonNull Application application) {
        TermuxFloatingOverlayManager manager = getInstance(application);
        application.registerActivityLifecycleCallbacks(manager);
    }

    public void syncPreferenceAndPermission(@NonNull Context context) {
        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(context);
        boolean userEnabled = prefs != null && prefs.isFloatingOverlayEnabled();
        boolean permGranted = PermissionUtils.checkDisplayOverOtherAppsPermission(context);
        mEngine.onPreferenceOrPermissionChanged(userEnabled, permGranted);
        notifyServiceNotificationChanged();
    }

    public boolean isEffectiveOverlayEnabled(@NonNull Context context) {
        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(context);
        return prefs != null
            && prefs.isFloatingOverlayEnabled()
            && PermissionUtils.checkDisplayOverOtherAppsPermission(context);
    }

    /**
     * Called on the main thread when a terminal session emits text, title, or bell output.
     * Fast-exits in O(1) whenever the floating icon is not currently shown or the screen is off.
     */
    public void onSessionActivity(int oneBasedSessionNumber) {
        TermuxFloatingIconView view = mAttachedView;
        if (view == null || !mScreenInteractive || oneBasedSessionNumber <= 0) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        long last = mLastPulseMsBySession.get(oneBasedSessionNumber, -1000L);
        if (now - last < SESSION_PULSE_DEBOUNCE_MS) {
            return;
        }
        mLastPulseMsBySession.put(oneBasedSessionNumber, now);
        view.notifySessionActivity(oneBasedSessionNumber);
    }

    public void onServiceStateChanged(@Nullable TermuxService service, boolean serviceRunning, int activeWorkCount) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            mActiveService = serviceRunning ? service : null;
        } else {
            mMainHandler.post(() -> mActiveService = serviceRunning ? service : null);
        }
        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(mAppContext);
        boolean userEnabled = prefs != null && prefs.isFloatingOverlayEnabled();
        boolean permGranted = PermissionUtils.checkDisplayOverOtherAppsPermission(mAppContext);
        mEngine.onPreferenceOrPermissionChanged(userEnabled, permGranted);
        mEngine.onServiceStateChanged(serviceRunning, activeWorkCount);
    }

    public void onServiceDestroyed(@NonNull TermuxService service) {
        if (mActiveService == service) {
            mActiveService = null;
        }
        mEngine.onServiceStateChanged(false, 0);
        if (Looper.myLooper() == Looper.getMainLooper()) {
            reconcileOnMainThread();
        }
    }

    private void notifyServiceNotificationChanged() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mMainHandler.post(this::notifyServiceNotificationChanged);
            return;
        }
        if (mActiveService != null) {
            mActiveService.refreshNotificationFromOverlayState();
        }
    }

    private void scheduleReconcile() {
        if (mReconcileScheduled.compareAndSet(false, true)) {
            mMainHandler.post(this::runScheduledReconcile);
        }
    }

    private void runScheduledReconcile() {
        mReconcileScheduled.set(false);
        reconcileOnMainThread();
    }

    private void reconcileOnMainThread() {
        FloatingOverlayEngine.Snapshot snapshot = mEngine.getSnapshot();
        if (snapshot.shouldShowOverlay) {
            if (!PermissionUtils.checkDisplayOverOtherAppsPermission(mAppContext)) {
                mEngine.onPreferenceOrPermissionChanged(snapshot.userEnabled, false);
                detachOverlayOnMainThread();
                notifyServiceNotificationChanged();
                return;
            }
            attachOverlayIfNeededOnMainThread();
        } else {
            detachOverlayOnMainThread();
        }
    }

    @SuppressWarnings("deprecation")
    private void attachOverlayIfNeededOnMainThread() {
        if (mAttachedView != null) return;

        WindowManager wm = (WindowManager) mAppContext.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) return;

        PowerManager pm = (PowerManager) mAppContext.getSystemService(Context.POWER_SERVICE);
        mScreenInteractive = pm == null || pm.isInteractive();
        registerScreenReceiverIfNeeded();
        mLastPulseMsBySession.clear();

        TermuxFloatingIconView view = new TermuxFloatingIconView(mAppContext, new TermuxFloatingIconView.HostCallbacks() {
            @Override
            public void onFloatingIconClicked() {
                TermuxActivity.startTermuxActivity(mAppContext);
            }

            @Override
            public void onDragStateChanged(boolean dragging) {
                setDragHighRefreshRateOnMainThread(dragging);
            }

            @Override
            public void onPositionUpdated(int x, int y) {
                scheduleWindowPositionOnMainThread(x, y);
            }

            @Override
            public void onPositionSettled(int xPermille, int yPermille, int targetX, int targetY) {
                cancelPendingFrameUpdate();
                boolean rateChanged = applyHighRefreshRateFields(false);
                applyWindowLayoutOnMainThread(targetX, targetY, rateChanged);
                TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(mAppContext);
                if (prefs != null) {
                    prefs.setFloatingOverlayXPermille(xPermille);
                    prefs.setFloatingOverlayYPermille(yPermille);
                }
            }

            @Override
            public void onRefreshDragBounds() {
                if (mAttachedView == null) return;
                WindowManager curWm = (WindowManager) mAppContext.getSystemService(Context.WINDOW_SERVICE);
                if (curWm != null) {
                    mAttachedView.beginDragSession(computeCurrentSafeBounds(curWm, mAttachedView));
                }
            }

            @Override
            public void onViewportReconfigured() {
                recomputeAndApplyDockedBoundsOnMainThread();
            }
        });

        int sizePx = view.getIconSizePx();
        int windowType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            : WindowManager.LayoutParams.TYPE_PHONE;
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
            sizePx, sizePx, windowType, flags, PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.alpha = 1.0f;
        lp.setTitle("VRootFloatingIcon");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }

        FloatingOverlayEngine.SafeBounds bounds = computeCurrentSafeBounds(wm, view);
        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(mAppContext);
        int xPermille = prefs != null ? prefs.getFloatingOverlayXPermille() : FloatingOverlayEngine.DEFAULT_X_PERMILLE;
        int yPermille = prefs != null ? prefs.getFloatingOverlayYPermille() : FloatingOverlayEngine.DEFAULT_Y_PERMILLE;
        FloatingOverlayEngine.Position pos = FloatingOverlayEngine.computePositionFromPermille(bounds, xPermille, yPermille);
        lp.x = pos.x;
        lp.y = pos.y;
        mPendingWindowX = pos.x;
        mPendingWindowY = pos.y;
        view.setWindowPosition(pos.x, pos.y);
        view.beginDragSession(bounds);

        try {
            wm.addView(view, lp);
            mAttachedView = view;
            mLayoutParams = lp;
            Logger.logDebug(LOG_TAG, "Attached floating vroot icon at (" + lp.x + ", " + lp.y + ")");
        } catch (WindowManager.BadTokenException | SecurityException | IllegalArgumentException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to attach floating overlay window", e);
            mAttachedView = null;
            mLayoutParams = null;
            unregisterScreenReceiverIfNeeded();
        }
    }

    private void detachOverlayOnMainThread() {
        cancelPendingFrameUpdate();
        unregisterScreenReceiverIfNeeded();
        mLastPulseMsBySession.clear();
        if (mAttachedView == null) return;
        WindowManager wm = (WindowManager) mAppContext.getSystemService(Context.WINDOW_SERVICE);
        if (wm != null) {
            try {
                wm.removeViewImmediate(mAttachedView);
            } catch (IllegalArgumentException e) {
                Logger.logWarn(LOG_TAG, "Overlay view already detached: " + e.getMessage());
            }
        }
        mAttachedView = null;
        mLayoutParams = null;
        Logger.logDebug(LOG_TAG, "Detached floating vroot icon");
    }

    private static final int RECEIVER_NOT_EXPORTED_FLAG = 0x4;

    private void registerScreenReceiverIfNeeded() {
        if (mScreenReceiverRegistered) return;
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                mAppContext.registerReceiver(mScreenStateReceiver, filter, RECEIVER_NOT_EXPORTED_FLAG);
            } else {
                mAppContext.registerReceiver(mScreenStateReceiver, filter);
            }
            mScreenReceiverRegistered = true;
        } catch (Exception e) {
            Logger.logWarn(LOG_TAG, "Failed to register screen state receiver: " + e.getMessage());
        }
    }

    private void unregisterScreenReceiverIfNeeded() {
        if (!mScreenReceiverRegistered) return;
        mScreenReceiverRegistered = false;
        try {
            mAppContext.unregisterReceiver(mScreenStateReceiver);
        } catch (IllegalArgumentException ignored) {
        }
    }

    private void cancelPendingFrameUpdate() {
        if (mFrameUpdateScheduled) {
            mFrameUpdateScheduled = false;
            Choreographer.getInstance().removeFrameCallback(mPositionFrameCallback);
        }
    }

    private void scheduleWindowPositionOnMainThread(int x, int y) {
        if (mAttachedView == null || mLayoutParams == null) return;
        mPendingWindowX = x;
        mPendingWindowY = y;
        if (!mFrameUpdateScheduled) {
            mFrameUpdateScheduled = true;
            Choreographer.getInstance().postFrameCallback(mPositionFrameCallback);
        }
    }

    @SuppressWarnings("deprecation")
    private boolean applyHighRefreshRateFields(boolean dragging) {
        if (mAttachedView == null || mLayoutParams == null) return false;
        if (Build.VERSION.SDK_INT >= 35) {
            mAttachedView.setRequestedFrameRate(dragging
                ? View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
                : View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT);
        }
        int targetModeId = 0;
        float targetHz = 0f;
        if (dragging && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            WindowManager wm = (WindowManager) mAppContext.getSystemService(Context.WINDOW_SERVICE);
            Display display = wm != null ? wm.getDefaultDisplay() : null;
            if (display != null) {
                Display.Mode active = display.getMode();
                if (active != null) {
                    int activeW = active.getPhysicalWidth();
                    int activeH = active.getPhysicalHeight();
                    targetHz = active.getRefreshRate();
                    for (Display.Mode m : display.getSupportedModes()) {
                        if (m.getPhysicalWidth() == activeW
                            && m.getPhysicalHeight() == activeH
                            && m.getRefreshRate() >= targetHz) {
                            targetHz = m.getRefreshRate();
                            targetModeId = m.getModeId();
                        }
                    }
                }
            }
        }
        boolean changed = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && mLayoutParams.preferredDisplayModeId != targetModeId) {
            mLayoutParams.preferredDisplayModeId = targetModeId;
            changed = true;
        }
        if (Math.abs(mLayoutParams.preferredRefreshRate - targetHz) > 0.01f) {
            mLayoutParams.preferredRefreshRate = targetHz;
            changed = true;
        }
        return changed;
    }

    private void setDragHighRefreshRateOnMainThread(boolean dragging) {
        if (mAttachedView == null || mLayoutParams == null) return;
        if (applyHighRefreshRateFields(dragging)) {
            applyWindowLayoutOnMainThread(mLayoutParams.x, mLayoutParams.y, true);
        }
    }

    private void applyWindowLayoutOnMainThread(int x, int y, boolean forceUpdate) {
        if (mAttachedView == null || mLayoutParams == null) return;
        if (!forceUpdate && mLayoutParams.x == x && mLayoutParams.y == y) return;
        mLayoutParams.x = x;
        mLayoutParams.y = y;
        WindowManager wm = (WindowManager) mAppContext.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) return;
        try {
            wm.updateViewLayout(mAttachedView, mLayoutParams);
        } catch (IllegalArgumentException e) {
            Logger.logWarn(LOG_TAG, "Failed to update floating overlay layout: " + e.getMessage());
        }
    }

    private void recomputeAndApplyDockedBoundsOnMainThread() {
        if (mAttachedView == null || mLayoutParams == null) return;
        WindowManager wm = (WindowManager) mAppContext.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) return;

        cancelPendingFrameUpdate();
        FloatingOverlayEngine.SafeBounds bounds = computeCurrentSafeBounds(wm, mAttachedView);
        mAttachedView.beginDragSession(bounds);

        if (mAttachedView.isDragging()) {
            FloatingOverlayEngine.Position clamped = FloatingOverlayEngine.clampDragPosition(
                bounds, mAttachedView.getWindowX(), mAttachedView.getWindowY());
            mAttachedView.setWindowPosition(clamped.x, clamped.y);
            mPendingWindowX = clamped.x;
            mPendingWindowY = clamped.y;
            boolean rateChanged = applyHighRefreshRateFields(true);
            applyWindowLayoutOnMainThread(clamped.x, clamped.y, rateChanged);
            return;
        }

        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(mAppContext);
        int xPermille = prefs != null ? prefs.getFloatingOverlayXPermille() : FloatingOverlayEngine.DEFAULT_X_PERMILLE;
        int yPermille = prefs != null ? prefs.getFloatingOverlayYPermille() : FloatingOverlayEngine.DEFAULT_Y_PERMILLE;
        FloatingOverlayEngine.Position restored = FloatingOverlayEngine.computePositionFromPermille(bounds, xPermille, yPermille);
        mAttachedView.setWindowPosition(restored.x, restored.y);
        mPendingWindowX = restored.x;
        mPendingWindowY = restored.y;
        applyWindowLayoutOnMainThread(restored.x, restored.y, false);
    }

    /**
     * Computes safe bounds strictly from display-global metrics (full display size + system bars +
     * physical {@link DisplayCutout}), completely independent of the floating window's own (x, y).
     */
    @SuppressWarnings("deprecation")
    private FloatingOverlayEngine.SafeBounds computeCurrentSafeBounds(@NonNull WindowManager wm,
                                                                      @NonNull TermuxFloatingIconView view) {
        int width = 0;
        int height = 0;
        int insetLeft = 0;
        int insetTop = 0;
        int insetRight = 0;
        int insetBottom = 0;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                WindowMetrics maxMetrics = wm.getMaximumWindowMetrics();
                Rect b = maxMetrics.getBounds();
                width = b.width();
                height = b.height();
                Insets sysInsets = maxMetrics.getWindowInsets().getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                insetLeft = Math.max(insetLeft, sysInsets.left);
                insetTop = Math.max(insetTop, sysInsets.top);
                insetRight = Math.max(insetRight, sysInsets.right);
                insetBottom = Math.max(insetBottom, sysInsets.bottom);
            } catch (Throwable ignored) {
            }
        }

        Display display = wm.getDefaultDisplay();
        if (display != null) {
            if (width <= 0 || height <= 0) {
                Point size = new Point();
                display.getRealSize(size);
                width = size.x;
                height = size.y;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                DisplayCutout cutout = display.getCutout();
                if (cutout != null) {
                    insetLeft = Math.max(insetLeft, cutout.getSafeInsetLeft());
                    insetTop = Math.max(insetTop, cutout.getSafeInsetTop());
                    insetRight = Math.max(insetRight, cutout.getSafeInsetRight());
                    insetBottom = Math.max(insetBottom, cutout.getSafeInsetBottom());
                }
            }
        }

        if (width <= 0 || height <= 0) {
            width = mAppContext.getResources().getDisplayMetrics().widthPixels;
            height = mAppContext.getResources().getDisplayMetrics().heightPixels;
        }

        int statusBarResId = Resources.getSystem().getIdentifier("status_bar_height", "dimen", "android");
        if (statusBarResId > 0) {
            insetTop = Math.max(insetTop, Resources.getSystem().getDimensionPixelSize(statusBarResId));
        }

        float density = mAppContext.getResources().getDisplayMetrics().density;
        int edgeMarginPx = Math.round(TermuxFloatingIconView.EDGE_MARGIN_DP * density);
        int topMarginPx = Math.round(TermuxFloatingIconView.TOP_MARGIN_DP * density);
        int bottomMarginPx = Math.round(TermuxFloatingIconView.BOTTOM_MARGIN_DP * density);
        return FloatingOverlayEngine.computeSafeBounds(
            width, height,
            insetLeft, insetTop, insetRight, insetBottom,
            view.getIconSizePx(), edgeMarginPx, topMarginPx, bottomMarginPx
        );
    }

    @Override
    public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {
    }

    @Override
    public void onActivityStarted(@NonNull Activity activity) {
        syncPreferenceAndPermission(activity);
    }

    @Override
    public void onActivityResumed(@NonNull Activity activity) {
        syncPreferenceAndPermission(activity);
    }

    @Override
    public void onActivityPaused(@NonNull Activity activity) {
    }

    @Override
    public void onActivityStopped(@NonNull Activity activity) {
    }

    @Override
    public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) {
    }

    @Override
    public void onActivityDestroyed(@NonNull Activity activity) {
    }
}
