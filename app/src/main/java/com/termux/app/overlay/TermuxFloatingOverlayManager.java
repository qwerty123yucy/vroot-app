package com.termux.app.overlay;

import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.SparseLongArray;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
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

import java.lang.ref.WeakReference;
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
    @Nullable
    private WeakReference<Activity> mResumedActivityRef;
    private boolean mScreenReceiverRegistered = false;
    private boolean mScreenInteractive = true;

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

    /** Main thread only: whether {@link #onSessionActivity} would do anything right now. */
    public boolean wantsSessionActivity() {
        return mAttachedView != null && mScreenInteractive;
    }

    /**
     * Called on the main thread when a terminal session emits text, title, bell, or notification output.
     * Fast-exits in O(1) whenever the floating icon is not currently shown or the screen is off.
     */
    public void onSessionActivity(int oneBasedSessionNumber) {
        TermuxFloatingIconView view = mAttachedView;
        if (!wantsSessionActivity() || oneBasedSessionNumber <= 0) {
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

    private void attachOverlayIfNeededOnMainThread() {
        if (mAttachedView != null) return;

        WindowManager wm = mAppContext.getSystemService(WindowManager.class);
        if (wm == null) return;

        PowerManager pm = mAppContext.getSystemService(PowerManager.class);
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
                applyWindowLayoutOnMainThread(x, y, false);
            }

            @Override
            public void onPositionSettled(int xPermille, int yPermille, int targetX, int targetY) {
                boolean rateChanged = applyOverlayHighRefreshRateFields(false);
                applyFocusedActivityHighRefreshRate(false);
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
                WindowManager curWm = mAppContext.getSystemService(WindowManager.class);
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
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
            sizePx, sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.alpha = 1.0f;
        lp.setTitle("VRootFloatingIcon");
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;

        FloatingOverlayEngine.SafeBounds bounds = computeCurrentSafeBounds(wm, view);
        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(mAppContext);
        int xPermille = prefs != null ? prefs.getFloatingOverlayXPermille() : FloatingOverlayEngine.DEFAULT_X_PERMILLE;
        int yPermille = prefs != null ? prefs.getFloatingOverlayYPermille() : FloatingOverlayEngine.DEFAULT_Y_PERMILLE;
        FloatingOverlayEngine.Position pos = FloatingOverlayEngine.computePositionFromPermille(bounds, xPermille, yPermille);
        lp.x = pos.x;
        lp.y = pos.y;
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
        applyFocusedActivityHighRefreshRate(false);
        unregisterScreenReceiverIfNeeded();
        mLastPulseMsBySession.clear();
        if (mAttachedView == null) return;
        WindowManager wm = mAppContext.getSystemService(WindowManager.class);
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

    private void registerScreenReceiverIfNeeded() {
        if (mScreenReceiverRegistered) return;
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        try {
            mAppContext.registerReceiver(mScreenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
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

    @Nullable
    private Display.Mode resolvePeakSameResolutionMode() {
        DisplayManager dm = mAppContext.getSystemService(DisplayManager.class);
        Display display = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
        if (display == null) return null;
        Display.Mode active = display.getMode();
        if (active == null) return null;
        int activeW = active.getPhysicalWidth();
        int activeH = active.getPhysicalHeight();
        Display.Mode best = active;
        for (Display.Mode m : display.getSupportedModes()) {
            if (m.getPhysicalWidth() == activeW
                && m.getPhysicalHeight() == activeH
                && m.getRefreshRate() >= best.getRefreshRate()) {
                best = m;
            }
        }
        return best;
    }

    private boolean applyOverlayHighRefreshRateFields(boolean dragging) {
        if (mAttachedView == null || mLayoutParams == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            mAttachedView.setRequestedFrameRate(dragging
                ? View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
                : View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT);
        }
        int targetModeId = 0;
        float targetHz = 0f;
        if (dragging) {
            Display.Mode peak = resolvePeakSameResolutionMode();
            if (peak != null) {
                targetModeId = peak.getModeId();
                targetHz = peak.getRefreshRate();
            }
        }
        boolean changed = false;
        if (mLayoutParams.preferredDisplayModeId != targetModeId) {
            mLayoutParams.preferredDisplayModeId = targetModeId;
            changed = true;
        }
        if (Math.abs(mLayoutParams.preferredRefreshRate - targetHz) > 0.01f) {
            mLayoutParams.preferredRefreshRate = targetHz;
            changed = true;
        }
        return changed;
    }

    private void applyFocusedActivityHighRefreshRate(boolean dragging) {
        Activity resumed = mResumedActivityRef != null ? mResumedActivityRef.get() : null;
        if (resumed == null || resumed.isFinishing() || resumed.isDestroyed()) return;
        Window window = resumed.getWindow();
        if (window == null) return;
        WindowManager.LayoutParams wlp = window.getAttributes();
        if (wlp == null) return;

        int targetModeId = 0;
        float targetHz = 0f;
        if (dragging) {
            Display.Mode peak = resolvePeakSameResolutionMode();
            if (peak != null) {
                targetModeId = peak.getModeId();
                targetHz = peak.getRefreshRate();
            }
        }
        if (wlp.preferredDisplayModeId != targetModeId
            || Math.abs(wlp.preferredRefreshRate - targetHz) > 0.01f) {
            wlp.preferredDisplayModeId = targetModeId;
            wlp.preferredRefreshRate = targetHz;
            window.setAttributes(wlp);
        }
    }

    private void setDragHighRefreshRateOnMainThread(boolean dragging) {
        applyFocusedActivityHighRefreshRate(dragging);
        if (mAttachedView == null || mLayoutParams == null) return;
        if (applyOverlayHighRefreshRateFields(dragging)) {
            applyWindowLayoutOnMainThread(mLayoutParams.x, mLayoutParams.y, true);
        }
    }

    private void applyWindowLayoutOnMainThread(int x, int y, boolean forceUpdate) {
        if (mAttachedView == null || mLayoutParams == null) return;
        if (!forceUpdate && mLayoutParams.x == x && mLayoutParams.y == y) return;
        mLayoutParams.x = x;
        mLayoutParams.y = y;
        WindowManager wm = mAppContext.getSystemService(WindowManager.class);
        if (wm == null) return;
        try {
            wm.updateViewLayout(mAttachedView, mLayoutParams);
        } catch (IllegalArgumentException e) {
            Logger.logWarn(LOG_TAG, "Failed to update floating overlay layout: " + e.getMessage());
        }
    }

    private void recomputeAndApplyDockedBoundsOnMainThread() {
        if (mAttachedView == null || mLayoutParams == null) return;
        WindowManager wm = mAppContext.getSystemService(WindowManager.class);
        if (wm == null) return;

        FloatingOverlayEngine.SafeBounds bounds = computeCurrentSafeBounds(wm, mAttachedView);
        mAttachedView.beginDragSession(bounds);

        if (mAttachedView.isDragging()) {
            FloatingOverlayEngine.Position clamped = FloatingOverlayEngine.clampDragPosition(
                bounds, mAttachedView.getWindowX(), mAttachedView.getWindowY());
            mAttachedView.setWindowPosition(clamped.x, clamped.y);
            applyFocusedActivityHighRefreshRate(true);
            boolean rateChanged = applyOverlayHighRefreshRateFields(true);
            applyWindowLayoutOnMainThread(clamped.x, clamped.y, rateChanged);
            return;
        }

        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(mAppContext);
        int xPermille = prefs != null ? prefs.getFloatingOverlayXPermille() : FloatingOverlayEngine.DEFAULT_X_PERMILLE;
        int yPermille = prefs != null ? prefs.getFloatingOverlayYPermille() : FloatingOverlayEngine.DEFAULT_Y_PERMILLE;
        FloatingOverlayEngine.Position restored = FloatingOverlayEngine.computePositionFromPermille(bounds, xPermille, yPermille);
        mAttachedView.setWindowPosition(restored.x, restored.y);
        applyWindowLayoutOnMainThread(restored.x, restored.y, false);
    }

    /**
     * Computes safe bounds strictly from display-global {@link WindowMetrics} (full display size +
     * system bars + physical cutout), completely independent of the floating window's own (x, y).
     */
    private FloatingOverlayEngine.SafeBounds computeCurrentSafeBounds(@NonNull WindowManager wm,
                                                                      @NonNull TermuxFloatingIconView view) {
        WindowMetrics maxMetrics = wm.getMaximumWindowMetrics();
        Rect b = maxMetrics.getBounds();
        Insets sysInsets = maxMetrics.getWindowInsets().getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());

        float density = mAppContext.getResources().getDisplayMetrics().density;
        int edgeMarginPx = Math.round(TermuxFloatingIconView.EDGE_MARGIN_DP * density);
        int topMarginPx = Math.round(TermuxFloatingIconView.TOP_MARGIN_DP * density);
        int bottomMarginPx = Math.round(TermuxFloatingIconView.BOTTOM_MARGIN_DP * density);
        return FloatingOverlayEngine.computeSafeBounds(
            b.width(), b.height(),
            sysInsets.left, sysInsets.top, sysInsets.right, sysInsets.bottom,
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
        mResumedActivityRef = new WeakReference<>(activity);
        syncPreferenceAndPermission(activity);
        if (mAttachedView != null && mAttachedView.isDragging()) {
            applyFocusedActivityHighRefreshRate(true);
        }
    }

    @Override
    public void onActivityPaused(@NonNull Activity activity) {
        Activity cur = mResumedActivityRef != null ? mResumedActivityRef.get() : null;
        if (cur == activity) {
            applyFocusedActivityHighRefreshRate(false);
            mResumedActivityRef = null;
        }
    }

    @Override
    public void onActivityStopped(@NonNull Activity activity) {
    }

    @Override
    public void onActivitySaveInstanceState(@NonNull Activity activity, @Nullable Bundle outState) {
    }

    @Override
    public void onActivityDestroyed(@NonNull Activity activity) {
        Activity cur = mResumedActivityRef != null ? mResumedActivityRef.get() : null;
        if (cur == activity) {
            mResumedActivityRef = null;
        }
    }
}
