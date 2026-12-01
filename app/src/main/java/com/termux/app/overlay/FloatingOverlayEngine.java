package com.termux.app.overlay;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure, framework-independent state machine, safe-viewport docking geometry, long-press drag
 * gesture controller, and multi-session breathing pulse coordinator for the floating vroot icon.
 */
public final class FloatingOverlayEngine {

    public static final int PERMILLE_MAX = 1000;
    public static final int DEFAULT_X_PERMILLE = 1000;
    public static final int DEFAULT_Y_PERMILLE = 320;

    /** Duration of one smooth raised-cosine breath cycle (0 -> 1 -> 0). */
    public static final long BREATH_PERIOD_MS = 3200L;
    /** How long a session stays eligible for breathing after its latest output event. */
    public static final long SESSION_ACTIVE_HOLD_MS = 3400L;

    /** Canonical 108x108 adaptive-icon viewport coordinates matching res/drawable/ic_foreground.xml. */
    public static final float ICON_VIEWPORT_SIZE = 108f;
    public static final float[][] CHEVRON_POINTS = {
        {34f, 38f},
        {40f, 38f},
        {52f, 54f},
        {40f, 70f},
        {34f, 70f},
        {46f, 54f}
    };
    public static final float UNDERSCORE_LEFT = 56f;
    public static final float UNDERSCORE_TOP = 66f;
    public static final float UNDERSCORE_RIGHT = 74f;
    public static final float UNDERSCORE_BOTTOM = 70f;

    /** Immutable state snapshot derived atomically from all orthogonal inputs. */
    public static final class Snapshot {
        public final long generation;
        public final boolean serviceRunning;
        public final int activeWorkCount;
        public final boolean userEnabled;
        public final boolean overlayPermissionGranted;
        public final boolean hasActiveWork;
        public final boolean effectiveEnabled;
        public final boolean shouldShowOverlay;

        Snapshot(long generation,
                 boolean serviceRunning,
                 int activeWorkCount,
                 boolean userEnabled,
                 boolean overlayPermissionGranted) {
            if (activeWorkCount < 0) throw new IllegalArgumentException("activeWorkCount < 0");
            this.generation = generation;
            this.serviceRunning = serviceRunning;
            this.activeWorkCount = activeWorkCount;
            this.userEnabled = userEnabled;
            this.overlayPermissionGranted = overlayPermissionGranted;
            this.hasActiveWork = serviceRunning && activeWorkCount > 0;
            this.effectiveEnabled = userEnabled && overlayPermissionGranted;
            this.shouldShowOverlay = this.hasActiveWork && this.effectiveEnabled;
        }

        public boolean hasSameDecision(Snapshot other) {
            if (other == null) return false;
            return serviceRunning == other.serviceRunning
                && activeWorkCount == other.activeWorkCount
                && userEnabled == other.userEnabled
                && overlayPermissionGranted == other.overlayPermissionGranted
                && shouldShowOverlay == other.shouldShowOverlay;
        }

        @Override
        public String toString() {
            return "Snapshot{gen=" + generation
                + ", service=" + serviceRunning
                + ", work=" + activeWorkCount
                + ", enabled=" + userEnabled
                + ", perm=" + overlayPermissionGranted
                + ", show=" + shouldShowOverlay + '}';
        }
    }

    /** Clamped safe movement box for the top-left corner of the floating icon window. */
    public static final class SafeBounds {
        public final int minX;
        public final int maxX;
        public final int minY;
        public final int maxY;

        public SafeBounds(int minX, int maxX, int minY, int maxY) {
            this.minX = minX;
            this.maxX = Math.max(minX, maxX);
            this.minY = minY;
            this.maxY = Math.max(minY, maxY);
        }

        public int widthSpan() {
            return maxX - minX;
        }

        public int heightSpan() {
            return maxY - minY;
        }
    }

    /** Window top-left coordinate pair. */
    public static final class Position {
        public final int x;
        public final int y;

        public Position(int x, int y) {
            this.x = x;
            this.y = y;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Position)) return false;
            Position position = (Position) o;
            return x == position.x && y == position.y;
        }

        @Override
        public int hashCode() {
            return Objects.hash(x, y);
        }
    }

    /** Result of releasing a dragged floating icon at an arbitrary 2D position within safe bounds. */
    public static final class FreeSettlement {
        public final int xPermille;
        public final int yPermille;
        public final int targetX;
        public final int targetY;

        public FreeSettlement(int xPermille, int yPermille, int targetX, int targetY) {
            this.xPermille = clampPermille(xPermille);
            this.yPermille = clampPermille(yPermille);
            this.targetX = targetX;
            this.targetY = targetY;
        }
    }

    /**
     * Pure frame state of the synchronized session-number & opacity breathing animation.
     * Both opacity boost and session-digit cross-fade share {@link #wave} in [0, 1].
     */
    public static final class PulseFrame {
        public final boolean active;
        public final int sessionNumber;
        public final float wave;

        public PulseFrame(boolean active, int sessionNumber, float wave) {
            this.active = active;
            this.sessionNumber = active ? Math.max(1, sessionNumber) : 0;
            this.wave = active ? Math.max(0f, Math.min(1f, wave)) : 0f;
        }
    }

    /**
     * Deterministic C1-continuous raised-cosine breathing coordinator across 1..N concurrent sessions.
     * Session digits only switch at cycle troughs (wave == 0), preventing mid-fade pops.
     */
    public static final class SessionPulseController {
        private final Map<Integer, Long> mLastActivityBySession = new HashMap<>();
        private boolean mBreathing = false;
        private long mCycleStartMs = 0L;
        private int mCurrentSessionNumber = 0;

        public void onSessionActivity(int sessionNumber, long nowMs) {
            if (sessionNumber <= 0) return;
            mLastActivityBySession.put(sessionNumber, nowMs);
            if (!mBreathing) {
                mBreathing = true;
                mCycleStartMs = nowMs;
                mCurrentSessionNumber = sessionNumber;
            }
        }

        public void reset() {
            mLastActivityBySession.clear();
            mBreathing = false;
            mCycleStartMs = 0L;
            mCurrentSessionNumber = 0;
        }

        public boolean isBreathing() {
            return mBreathing;
        }

        public PulseFrame sample(long nowMs) {
            if (!mBreathing) {
                return new PulseFrame(false, 0, 0f);
            }

            long elapsed = Math.max(0L, nowMs - mCycleStartMs);
            if (elapsed >= BREATH_PERIOD_MS) {
                long completedCycles = elapsed / BREATH_PERIOD_MS;
                mCycleStartMs += completedCycles * BREATH_PERIOD_MS;
                elapsed = nowMs - mCycleStartMs;
                pruneExpired(nowMs);
                if (mLastActivityBySession.isEmpty()) {
                    reset();
                    return new PulseFrame(false, 0, 0f);
                }
                mCurrentSessionNumber = pickNextSessionRoundRobin(mCurrentSessionNumber);
            }

            float phase = (float) elapsed / (float) BREATH_PERIOD_MS;
            float wave = computeRaisedCosineWave(phase);
            return new PulseFrame(true, mCurrentSessionNumber, wave);
        }

        private void pruneExpired(long nowMs) {
            List<Integer> expired = null;
            for (Map.Entry<Integer, Long> entry : mLastActivityBySession.entrySet()) {
                if (nowMs - entry.getValue() > SESSION_ACTIVE_HOLD_MS) {
                    if (expired == null) expired = new ArrayList<>();
                    expired.add(entry.getKey());
                }
            }
            if (expired != null) {
                for (int i = 0; i < expired.size(); i++) {
                    mLastActivityBySession.remove(expired.get(i));
                }
            }
        }

        private int pickNextSessionRoundRobin(int previousSession) {
            List<Integer> active = new ArrayList<>(mLastActivityBySession.keySet());
            Collections.sort(active);
            for (int i = 0; i < active.size(); i++) {
                int candidate = active.get(i);
                if (candidate > previousSession) {
                    return candidate;
                }
            }
            return active.get(0);
        }
    }

    /** Smooth C1-continuous wave in [0, 1] with zero derivative at phase = 0 and phase = 1. */
    public static float computeRaisedCosineWave(float phase) {
        float clamped = Math.max(0f, Math.min(1f, phase));
        return (float) (0.5d * (1.0d - Math.cos(2.0d * Math.PI * clamped)));
    }

    /** Mutually exclusive phases of a touch interaction on the floating overlay icon. */
    public enum GesturePhase {
        IDLE,
        PENDING_LONG_PRESS,
        DRAGGING,
        CANCELLED
    }

    /** Pure side-effect decision returned when a touch gesture ends or is cancelled. */
    public enum ReleaseAction {
        NONE,
        CLICK,
        SETTLE_DRAG
    }

    /**
     * Pure, framework-independent state machine for system-timed long-press-to-drag:
     * <ul>
     *   <li>{@link GesturePhase#PENDING_LONG_PRESS}: entered on {@code ACTION_DOWN}; early release
     *       emits {@link ReleaseAction#CLICK}, whereas movement past {@code touchSlopPx} before the
     *       long-press timeout transitions to {@link GesturePhase#CANCELLED} (neither drags nor clicks).</li>
     *   <li>{@link GesturePhase#DRAGGING}: unlocked only when {@link #onLongPressTimeout(int, int)}
     *       fires while still in {@link GesturePhase#PENDING_LONG_PRESS}, re-anchoring drag origin
     *       to the latest pointer position so sub-slop hold drift causes zero position jump.</li>
     * </ul>
     */
    public static final class DragGestureController {
        private GesturePhase mPhase = GesturePhase.IDLE;
        private float mDownRawX = 0f;
        private float mDownRawY = 0f;
        private float mLatestRawX = 0f;
        private float mLatestRawY = 0f;
        private float mDragAnchorRawX = 0f;
        private float mDragAnchorRawY = 0f;
        private int mDragStartWindowX = 0;
        private int mDragStartWindowY = 0;

        public GesturePhase getPhase() {
            return mPhase;
        }

        public boolean isPendingLongPress() {
            return mPhase == GesturePhase.PENDING_LONG_PRESS;
        }

        public boolean isDragging() {
            return mPhase == GesturePhase.DRAGGING;
        }

        public void onDown(float rawX, float rawY) {
            mPhase = GesturePhase.PENDING_LONG_PRESS;
            mDownRawX = rawX;
            mDownRawY = rawY;
            mLatestRawX = rawX;
            mLatestRawY = rawY;
        }

        public Position onMove(float rawX, float rawY, int touchSlopPx, SafeBounds bounds) {
            if (mPhase == GesturePhase.PENDING_LONG_PRESS) {
                mLatestRawX = rawX;
                mLatestRawY = rawY;
                float dx = rawX - mDownRawX;
                float dy = rawY - mDownRawY;
                long slop = Math.max(0, touchSlopPx);
                if ((dx * dx + dy * dy) > (float) (slop * slop)) {
                    mPhase = GesturePhase.CANCELLED;
                }
                return null;
            }
            if (mPhase == GesturePhase.DRAGGING && bounds != null) {
                int candidateX = mDragStartWindowX + Math.round(rawX - mDragAnchorRawX);
                int candidateY = mDragStartWindowY + Math.round(rawY - mDragAnchorRawY);
                return clampDragPosition(bounds, candidateX, candidateY);
            }
            return null;
        }

        public boolean onLongPressTimeout(int currentWindowX, int currentWindowY) {
            if (mPhase != GesturePhase.PENDING_LONG_PRESS) {
                return false;
            }
            mPhase = GesturePhase.DRAGGING;
            mDragAnchorRawX = mLatestRawX;
            mDragAnchorRawY = mLatestRawY;
            mDragStartWindowX = currentWindowX;
            mDragStartWindowY = currentWindowY;
            return true;
        }

        public ReleaseAction onUp() {
            GesturePhase prev = mPhase;
            mPhase = GesturePhase.IDLE;
            if (prev == GesturePhase.PENDING_LONG_PRESS) {
                return ReleaseAction.CLICK;
            }
            if (prev == GesturePhase.DRAGGING) {
                return ReleaseAction.SETTLE_DRAG;
            }
            return ReleaseAction.NONE;
        }

        public ReleaseAction onCancel() {
            GesturePhase prev = mPhase;
            mPhase = GesturePhase.IDLE;
            return prev == GesturePhase.DRAGGING ? ReleaseAction.SETTLE_DRAG : ReleaseAction.NONE;
        }
    }

    private final Object mLock = new Object();

    private boolean mServiceRunning = false;
    private int mActiveWorkCount = 0;
    private boolean mUserEnabled = false;
    private boolean mOverlayPermissionGranted = false;
    private long mGeneration = 0L;
    private Snapshot mCurrentSnapshot = new Snapshot(0L, false, 0, false, false);
    private volatile Runnable mInvalidationListener;

    public void setInvalidationListener(Runnable listener) {
        mInvalidationListener = listener;
    }

    public Snapshot getSnapshot() {
        synchronized (mLock) {
            return mCurrentSnapshot;
        }
    }

    public void onServiceStateChanged(boolean serviceRunning, int activeWorkCount) {
        int clampedWork = Math.max(0, serviceRunning ? activeWorkCount : 0);
        boolean changed;
        synchronized (mLock) {
            boolean mutated = (mServiceRunning != serviceRunning) || (mActiveWorkCount != clampedWork);
            mServiceRunning = serviceRunning;
            mActiveWorkCount = clampedWork;
            changed = recomputeLocked(mutated);
        }
        if (changed) notifyInvalidated();
    }

    public void onPreferenceOrPermissionChanged(boolean userEnabled, boolean overlayPermissionGranted) {
        boolean changed;
        synchronized (mLock) {
            boolean mutated = (mUserEnabled != userEnabled)
                || (mOverlayPermissionGranted != overlayPermissionGranted);
            mUserEnabled = userEnabled;
            mOverlayPermissionGranted = overlayPermissionGranted;
            changed = recomputeLocked(mutated);
        }
        if (changed) notifyInvalidated();
    }

    private boolean recomputeLocked(boolean inputMutated) {
        Snapshot next = new Snapshot(
            mGeneration + 1L,
            mServiceRunning,
            mActiveWorkCount,
            mUserEnabled,
            mOverlayPermissionGranted
        );
        if (!inputMutated && next.hasSameDecision(mCurrentSnapshot)) {
            return false;
        }
        mGeneration = next.generation;
        boolean decisionChanged = !next.hasSameDecision(mCurrentSnapshot);
        mCurrentSnapshot = next;
        return decisionChanged;
    }

    private void notifyInvalidated() {
        Runnable listener = mInvalidationListener;
        if (listener != null) {
            listener.run();
        }
    }

    public static int clampPermille(int yPermille) {
        if (yPermille < 0) return 0;
        if (yPermille > PERMILLE_MAX) return PERMILLE_MAX;
        return yPermille;
    }

    public static SafeBounds computeSafeBounds(int displayWidth,
                                               int displayHeight,
                                               int insetLeft,
                                               int insetTop,
                                               int insetRight,
                                               int insetBottom,
                                               int iconSizePx,
                                               int edgeMarginPx,
                                               int verticalMarginPx) {
        return computeSafeBounds(
            displayWidth, displayHeight,
            insetLeft, insetTop, insetRight, insetBottom,
            iconSizePx, edgeMarginPx, verticalMarginPx, verticalMarginPx
        );
    }

    public static SafeBounds computeSafeBounds(int displayWidth,
                                               int displayHeight,
                                               int insetLeft,
                                               int insetTop,
                                               int insetRight,
                                               int insetBottom,
                                               int iconSizePx,
                                               int edgeMarginPx,
                                               int topMarginPx,
                                               int bottomMarginPx) {
        int w = Math.max(1, displayWidth);
        int h = Math.max(1, displayHeight);
        int size = Math.max(1, iconSizePx);
        int safeLeft = Math.max(0, insetLeft) + Math.max(0, edgeMarginPx);
        int safeRight = Math.max(0, insetRight) + Math.max(0, edgeMarginPx);
        int safeTop = Math.max(0, insetTop) + Math.max(0, topMarginPx);
        int safeBottom = Math.max(0, insetBottom) + Math.max(0, bottomMarginPx);

        int maxX = w - safeRight - size;
        int minX = safeLeft;
        if (maxX < minX) {
            int center = Math.max(0, (w - size) / 2);
            minX = center;
            maxX = center;
        }

        int maxY = h - safeBottom - size;
        int minY = safeTop;
        if (maxY < minY) {
            int center = Math.max(0, (h - size) / 2);
            minY = center;
            maxY = center;
        }

        return new SafeBounds(minX, maxX, minY, maxY);
    }

    public static Position computePositionFromPermille(SafeBounds bounds, int xPermille, int yPermille) {
        int clampedX = clampPermille(xPermille);
        int clampedY = clampPermille(yPermille);
        int spanX = bounds.widthSpan();
        int spanY = bounds.heightSpan();
        int x = bounds.minX + Math.round((spanX * (float) clampedX) / PERMILLE_MAX);
        int y = bounds.minY + Math.round((spanY * (float) clampedY) / PERMILLE_MAX);
        if (x < bounds.minX) x = bounds.minX;
        if (x > bounds.maxX) x = bounds.maxX;
        if (y < bounds.minY) y = bounds.minY;
        if (y > bounds.maxY) y = bounds.maxY;
        return new Position(x, y);
    }

    public static Position clampDragPosition(SafeBounds bounds, int candidateX, int candidateY) {
        int x = Math.max(bounds.minX, Math.min(bounds.maxX, candidateX));
        int y = Math.max(bounds.minY, Math.min(bounds.maxY, candidateY));
        return new Position(x, y);
    }

    public static FreeSettlement settleFreePosition(SafeBounds bounds, int currentX, int currentY) {
        Position clamped = clampDragPosition(bounds, currentX, currentY);
        int spanX = bounds.widthSpan();
        int spanY = bounds.heightSpan();
        int xPermille = spanX <= 0
            ? DEFAULT_X_PERMILLE
            : clampPermille(Math.round(((clamped.x - bounds.minX) * (float) PERMILLE_MAX) / spanX));
        int yPermille = spanY <= 0
            ? DEFAULT_Y_PERMILLE
            : clampPermille(Math.round(((clamped.y - bounds.minY) * (float) PERMILLE_MAX) / spanY));
        return new FreeSettlement(xPermille, yPermille, clamped.x, clamped.y);
    }
}
