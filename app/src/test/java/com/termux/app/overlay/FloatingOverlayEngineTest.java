package com.termux.app.overlay;

import junit.framework.TestCase;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class FloatingOverlayEngineTest extends TestCase {

    private static void assertInvariants(FloatingOverlayEngine.Snapshot s) {
        assertNotNull(s);
        assertTrue(s.activeWorkCount >= 0);
        assertEquals(s.serviceRunning && s.activeWorkCount > 0, s.hasActiveWork);
        assertEquals(s.userEnabled && s.overlayPermissionGranted, s.effectiveEnabled);
        assertEquals(s.hasActiveWork && s.effectiveEnabled, s.shouldShowOverlay);

        if (!s.serviceRunning) assertFalse(s.shouldShowOverlay);
        if (s.activeWorkCount == 0) assertFalse(s.shouldShowOverlay);
        if (!s.userEnabled || !s.overlayPermissionGranted) assertFalse(s.shouldShowOverlay);
    }

    public void testServiceAndPreferenceVisibilityLifecycle() {
        FloatingOverlayEngine engine = new FloatingOverlayEngine();
        assertInvariants(engine.getSnapshot());
        assertFalse(engine.getSnapshot().shouldShowOverlay);

        // Service starts with 1 active session, overlay enabled + permitted -> visible across foreground & background
        engine.onServiceStateChanged(true, 1);
        engine.onPreferenceOrPermissionChanged(true, true);
        assertInvariants(engine.getSnapshot());
        assertTrue("Must show whenever active session exists and overlay is enabled + permitted",
            engine.getSnapshot().shouldShowOverlay);

        // Last session exits (activeWorkCount == 0) -> hides
        engine.onServiceStateChanged(true, 0);
        assertInvariants(engine.getSnapshot());
        assertFalse(engine.getSnapshot().shouldShowOverlay);

        // New session opens -> shows again
        engine.onServiceStateChanged(true, 2);
        assertInvariants(engine.getSnapshot());
        assertTrue(engine.getSnapshot().shouldShowOverlay);

        // Service exits -> detaches immediately
        engine.onServiceStateChanged(false, 2);
        assertInvariants(engine.getSnapshot());
        assertEquals(0, engine.getSnapshot().activeWorkCount);
        assertFalse("Must detach when service stops", engine.getSnapshot().shouldShowOverlay);
    }

    public void testPermissionRevocationAndIdempotentDuplicateEvents() {
        FloatingOverlayEngine engine = new FloatingOverlayEngine();
        AtomicInteger invalidations = new AtomicInteger(0);
        engine.setInvalidationListener(invalidations::incrementAndGet);

        engine.onServiceStateChanged(true, 1);
        engine.onPreferenceOrPermissionChanged(true, true);
        assertTrue(engine.getSnapshot().shouldShowOverlay);
        int countAfterEnable = invalidations.get();

        // Duplicate identical calls must not spam invalidations
        engine.onPreferenceOrPermissionChanged(true, true);
        engine.onServiceStateChanged(true, 1);
        assertEquals(countAfterEnable, invalidations.get());

        // Revoking overlay permission while enabled hides overlay immediately
        engine.onPreferenceOrPermissionChanged(true, false);
        assertInvariants(engine.getSnapshot());
        assertFalse(engine.getSnapshot().shouldShowOverlay);

        // Disabling preference while permission granted also hides immediately
        engine.onPreferenceOrPermissionChanged(false, true);
        assertInvariants(engine.getSnapshot());
        assertFalse(engine.getSnapshot().shouldShowOverlay);
    }

    public void testLongPressToDragStateMachineAndZeroJumpAnchor() {
        FloatingOverlayEngine.SafeBounds bounds = FloatingOverlayEngine.computeSafeBounds(
            1080, 2400, 0, 96, 0, 64, 93, 15, 12, 36);
        final int slop = 24;
        FloatingOverlayEngine.DragGestureController gesture = new FloatingOverlayEngine.DragGestureController();
        assertEquals(FloatingOverlayEngine.GesturePhase.IDLE, gesture.getPhase());

        // 1. Quick tap with minor sub-slop finger roll -> CLICK, never drags, stale timeout is no-op
        gesture.onDown(900f, 600f);
        assertEquals(FloatingOverlayEngine.GesturePhase.PENDING_LONG_PRESS, gesture.getPhase());
        assertNull(gesture.onMove(912f, 610f, slop, bounds));
        assertTrue(gesture.isPendingLongPress());
        assertEquals(FloatingOverlayEngine.ReleaseAction.CLICK, gesture.onUp());
        assertEquals(FloatingOverlayEngine.GesturePhase.IDLE, gesture.getPhase());
        assertFalse("Stale timer after UP must be ignored", gesture.onLongPressTimeout(972, 600));

        // 2. Accidental swipe / scroll past icon before long-press timeout -> CANCELLED (neither drags nor clicks!)
        gesture.onDown(900f, 600f);
        assertNull(gesture.onMove(900f - 40f, 600f + 15f, slop, bounds));
        assertEquals(FloatingOverlayEngine.GesturePhase.CANCELLED, gesture.getPhase());
        assertFalse(gesture.isPendingLongPress());
        assertFalse("Timer firing after slop cancellation must be ignored", gesture.onLongPressTimeout(972, 600));
        assertNull("Further movement while cancelled must not drag", gesture.onMove(500f, 800f, slop, bounds));
        assertEquals("Releasing after accidental swipe must NOT trigger click",
            FloatingOverlayEngine.ReleaseAction.NONE, gesture.onUp());
        assertEquals(FloatingOverlayEngine.GesturePhase.IDLE, gesture.getPhase());

        // 3. Genuine hold within slop -> long-press unlocks DRAGGING with zero jump from sub-slop drift
        gesture.onDown(900f, 600f);
        // Finger drifts slightly within slop (+10, -8) during hold
        assertNull(gesture.onMove(910f, 592f, slop, bounds));
        assertTrue(gesture.isPendingLongPress());
        assertTrue("Long-press timeout while still pending must unlock drag",
            gesture.onLongPressTimeout(950, 580));
        assertTrue(gesture.isDragging());

        // Zero-jump check: moving 0px from the hold coordinate (910, 592) keeps exact window (950, 580)
        FloatingOverlayEngine.Position zeroDelta = gesture.onMove(910f, 592f, slop, bounds);
        assertNotNull(zeroDelta);
        assertEquals(950, zeroDelta.x);
        assertEquals(580, zeroDelta.y);

        // Subsequent drag moves smoothly and clamps to safe bounds
        FloatingOverlayEngine.Position dragged = gesture.onMove(510f, 792f, slop, bounds);
        assertNotNull(dragged);
        assertEquals(550, dragged.x);
        assertEquals(780, dragged.y);

        FloatingOverlayEngine.Position clampedEdge = gesture.onMove(-500f, -500f, slop, bounds);
        assertNotNull(clampedEdge);
        assertEquals(bounds.minX, clampedEdge.x);
        assertEquals(bounds.minY, clampedEdge.y);

        assertEquals(FloatingOverlayEngine.ReleaseAction.SETTLE_DRAG, gesture.onUp());
        assertFalse(gesture.isDragging());
        assertEquals(FloatingOverlayEngine.GesturePhase.IDLE, gesture.getPhase());

        // 4. ACTION_CANCEL during PENDING_LONG_PRESS vs DRAGGING
        gesture.onDown(400f, 400f);
        assertEquals(FloatingOverlayEngine.ReleaseAction.NONE, gesture.onCancel());
        gesture.onDown(400f, 400f);
        assertTrue(gesture.onLongPressTimeout(400, 400));
        assertEquals(FloatingOverlayEngine.ReleaseAction.SETTLE_DRAG, gesture.onCancel());
        assertEquals(FloatingOverlayEngine.GesturePhase.IDLE, gesture.getPhase());
    }

    public void testSafeBoundsFreePlacementAndUltrawideCutoutRotation() {
        // Portrait 1080x2400 with status bar 96px, gesture nav 64px, icon 120px, margins 18/84
        FloatingOverlayEngine.SafeBounds portrait = FloatingOverlayEngine.computeSafeBounds(
            1080, 2400, 0, 96, 0, 64, 120, 18, 84);
        assertEquals(18, portrait.minX);
        assertEquals(1080 - 18 - 120, portrait.maxX);
        assertEquals(96 + 84, portrait.minY);
        assertEquals(2400 - 64 - 84 - 120, portrait.maxY);

        FloatingOverlayEngine.Position rightDefault = FloatingOverlayEngine.computePositionFromPermille(
            portrait, FloatingOverlayEngine.DEFAULT_X_PERMILLE, FloatingOverlayEngine.DEFAULT_Y_PERMILLE);
        assertEquals(portrait.maxX, rightDefault.x);
        assertTrue(rightDefault.y >= portrait.minY && rightDefault.y <= portrait.maxY);

        // Arbitrary mid-screen release (e.g. top-center x=480) stays right at x=480 without snapping to edges!
        int midY = (portrait.minY + portrait.maxY) / 2;
        FloatingOverlayEngine.FreeSettlement midSettle =
            FloatingOverlayEngine.settleFreePosition(portrait, 480, midY);
        assertEquals("Must stay at exact released X without snapping to screen edge", 480, midSettle.targetX);
        assertEquals(midY, midSettle.targetY);
        assertTrue(midSettle.xPermille > 400 && midSettle.xPermille < 600);
        assertTrue(Math.abs(midSettle.yPermille - 500) <= 1);

        // Rotate to 2.2:1 landscape (2400x1080) with left punch-hole cutout safe inset = 112px
        FloatingOverlayEngine.SafeBounds landscape = FloatingOverlayEngine.computeSafeBounds(
            2400, 1080, 112, 0, 0, 48, 120, 18, 84);
        assertEquals(112 + 18, landscape.minX);
        FloatingOverlayEngine.Position leftRotated =
            FloatingOverlayEngine.computePositionFromPermille(landscape, 0, midSettle.yPermille);
        assertEquals("Must clear left punch-hole cutout", 130, leftRotated.x);
        assertTrue(leftRotated.y >= landscape.minY && leftRotated.y <= landscape.maxY);

        // Degenerate tiny viewport never throws or inverts min/max
        FloatingOverlayEngine.SafeBounds tiny = FloatingOverlayEngine.computeSafeBounds(
            80, 80, 50, 50, 50, 50, 120, 18, 84);
        assertEquals(tiny.minX, tiny.maxX);
        assertEquals(tiny.minY, tiny.maxY);
        FloatingOverlayEngine.FreeSettlement tinySettle = FloatingOverlayEngine.settleFreePosition(tiny, -500, 9999);
        assertEquals(tiny.maxX, tinySettle.targetX);
        assertEquals(tiny.minY, tinySettle.targetY);
    }

    public void testTopStatusBarDockingFixedPointStability() {
        // Asymmetric margins: statusBar=114px, topMargin=12px (4dp@3x), bottomInset=48px, bottomMargin=36px (12dp@3x), icon=84px (28dp@3x)
        FloatingOverlayEngine.SafeBounds bounds = FloatingOverlayEngine.computeSafeBounds(
            1080, 2400, 0, 114, 0, 48, 84, 15, 12, 36);
        assertEquals("Top bound sits cleanly 4dp below status bar", 126, bounds.minY);
        assertEquals(2400 - 48 - 36 - 84, bounds.maxY);

        // User drags to top-center (x = 500, y = 0) and releases
        FloatingOverlayEngine.FreeSettlement topSettle =
            FloatingOverlayEngine.settleFreePosition(bounds, 500, 0);
        assertEquals(500, topSettle.targetX);
        assertEquals(0, topSettle.yPermille);
        assertEquals(bounds.minY, topSettle.targetY);

        // Repeatedly recomputing position from permille is stable (zero oscillation)
        for (int i = 0; i < 20; i++) {
            FloatingOverlayEngine.Position recomputed =
                FloatingOverlayEngine.computePositionFromPermille(bounds, topSettle.xPermille, topSettle.yPermille);
            assertTrue(Math.abs(topSettle.targetX - recomputed.x) <= 1);
            assertEquals(topSettle.targetY, recomputed.y);
        }
    }

    public void testSessionPulseBreathingContinuityAndRoundRobin() {
        FloatingOverlayEngine.SessionPulseController pulse = new FloatingOverlayEngine.SessionPulseController();
        assertFalse(pulse.isBreathing());
        assertFalse(pulse.sample(1000L).active);

        final long period = FloatingOverlayEngine.BREATH_PERIOD_MS;
        final long half = period / 2L;
        final long t0 = 1000L;

        // Session 2 emits output at t0 -> starts at wave=0 (zero pop), peaks at t0 + half (wave=1)
        pulse.onSessionActivity(2, t0);
        assertTrue(pulse.isBreathing());
        FloatingOverlayEngine.PulseFrame fStart = pulse.sample(t0);
        assertTrue(fStart.active);
        assertEquals(2, fStart.sessionNumber);
        assertEquals(0.0, fStart.wave, 1e-4);

        // Session 3 ALSO emits output mid-breath -> MUST NOT pop digit mid-breath!
        pulse.onSessionActivity(3, t0 + half - 200L);
        FloatingOverlayEngine.PulseFrame fMid = pulse.sample(t0 + half); // exact crest
        assertEquals("Digit must stay on session 2 until trough", 2, fMid.sessionNumber);
        assertEquals(1.0, fMid.wave, 1e-4);

        // Keep session 2 alive too so both {2, 3} are active at the trough t0 + period
        pulse.onSessionActivity(2, t0 + period - 600L);
        FloatingOverlayEngine.PulseFrame fCycle2Start = pulse.sample(t0 + period);
        assertTrue(fCycle2Start.active);
        assertEquals("Must round-robin to session 3 right at trough wave=0", 3, fCycle2Start.sessionNumber);
        assertEquals(0.0, fCycle2Start.wave, 1e-4);

        FloatingOverlayEngine.PulseFrame fCycle2Crest = pulse.sample(t0 + period + half);
        assertEquals(3, fCycle2Crest.sessionNumber);
        assertEquals(1.0, fCycle2Crest.wave, 1e-4);

        // Next trough at t0 + 2*period: both session 2 (t0+period-600) and session 3 expired (>hold) -> stops cleanly!
        FloatingOverlayEngine.PulseFrame fStopped = pulse.sample(t0 + 2L * period);
        assertFalse("Must stop cleanly at trough once sessions go quiet", fStopped.active);
        assertEquals(0, fStopped.sessionNumber);
        assertEquals(0.0, fStopped.wave, 1e-4);
        assertFalse(pulse.isBreathing());

        // Verify no mid-fade digit discontinuity under arbitrary multi-session burst schedule
        Random rng = new Random(42L);
        int lastObservedSession = 0;
        float lastObservedWave = 0f;
        for (long t = 10_000L; t <= 40_000L; t += 20L) {
            if (rng.nextInt(25) == 0) {
                pulse.onSessionActivity(1 + rng.nextInt(5), t);
            }
            FloatingOverlayEngine.PulseFrame frame = pulse.sample(t);
            if (frame.active && lastObservedSession != 0 && frame.sessionNumber != lastObservedSession) {
                assertTrue("Session digit changed mid-breath when wave=" + lastObservedWave,
                    lastObservedWave < 0.05f && frame.wave < 0.05f);
            }
            lastObservedSession = frame.active ? frame.sessionNumber : 0;
            lastObservedWave = frame.wave;
        }
    }

    public void testRandomizedEventTrajectoryInvariants() {
        FloatingOverlayEngine engine = new FloatingOverlayEngine();
        FloatingOverlayEngine.DragGestureController gesture = new FloatingOverlayEngine.DragGestureController();
        Random rng = new Random(0x5EED2026L);
        long prevGen = -1L;

        for (int step = 0; step < 5000; step++) {
            int op = rng.nextInt(4);
            switch (op) {
                case 0:
                    engine.onServiceStateChanged(rng.nextBoolean(), rng.nextInt(5) - 1);
                    break;
                case 1:
                    engine.onPreferenceOrPermissionChanged(rng.nextBoolean(), rng.nextBoolean());
                    break;
                case 2: {
                    int w = 50 + rng.nextInt(2600);
                    int h = 50 + rng.nextInt(2600);
                    FloatingOverlayEngine.SafeBounds b = FloatingOverlayEngine.computeSafeBounds(
                        w, h, rng.nextInt(140), rng.nextInt(140), rng.nextInt(140), rng.nextInt(140),
                        120, 18, 84);
                    assertTrue(b.minX <= b.maxX);
                    assertTrue(b.minY <= b.maxY);
                    FloatingOverlayEngine.FreeSettlement s = FloatingOverlayEngine.settleFreePosition(
                        b, rng.nextInt(3000) - 200, rng.nextInt(3000) - 200);
                    assertTrue(s.targetX >= b.minX && s.targetX <= b.maxX);
                    assertTrue(s.targetY >= b.minY && s.targetY <= b.maxY);
                    assertTrue(s.xPermille >= 0 && s.xPermille <= FloatingOverlayEngine.PERMILLE_MAX);
                    assertTrue(s.yPermille >= 0 && s.yPermille <= FloatingOverlayEngine.PERMILLE_MAX);
                    break;
                }
                case 3: {
                    FloatingOverlayEngine.SafeBounds b = FloatingOverlayEngine.computeSafeBounds(
                        1080, 2400, 0, 96, 0, 64, 93, 15, 12, 36);
                    switch (rng.nextInt(5)) {
                        case 0:
                            gesture.onDown(rng.nextInt(1080), rng.nextInt(2400));
                            break;
                        case 1: {
                            FloatingOverlayEngine.Position p = gesture.onMove(
                                rng.nextInt(1200) - 60, rng.nextInt(2600) - 100, 24, b);
                            if (p != null) {
                                assertTrue(gesture.isDragging());
                                assertTrue(p.x >= b.minX && p.x <= b.maxX);
                                assertTrue(p.y >= b.minY && p.y <= b.maxY);
                            }
                            break;
                        }
                        case 2:
                            gesture.onLongPressTimeout(b.minX + 100, b.minY + 100);
                            break;
                        case 3:
                            gesture.onUp();
                            assertEquals(FloatingOverlayEngine.GesturePhase.IDLE, gesture.getPhase());
                            break;
                        case 4:
                            gesture.onCancel();
                            assertEquals(FloatingOverlayEngine.GesturePhase.IDLE, gesture.getPhase());
                            break;
                    }
                    break;
                }
            }
            FloatingOverlayEngine.Snapshot snap = engine.getSnapshot();
            assertInvariants(snap);
            assertTrue("Generation must be monotonic", snap.generation >= prevGen);
            prevGen = snap.generation;
        }
    }

    public void testMultithreadedPullInvalidationConsistency() throws Exception {
        final FloatingOverlayEngine engine = new FloatingOverlayEngine();
        final AtomicReference<FloatingOverlayEngine.Snapshot> observerPulled =
            new AtomicReference<>(engine.getSnapshot());
        final AtomicBoolean dirty = new AtomicBoolean(false);

        // Lock-free parameterless invalidation + single-reference pull (mirrors TermuxFloatingOverlayManager)
        engine.setInvalidationListener(() -> {
            dirty.set(true);
            while (dirty.getAndSet(false)) {
                FloatingOverlayEngine.Snapshot latest = engine.getSnapshot();
                assertInvariants(latest);
                observerPulled.set(latest);
            }
        });

        int threads = 6;
        final int iterations = 1500;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CountDownLatch startGate = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            futures.add(pool.submit(() -> {
                Random rng = new Random(1000L + tid);
                startGate.await();
                for (int i = 0; i < iterations; i++) {
                    if (rng.nextBoolean()) {
                        engine.onServiceStateChanged(rng.nextBoolean(), rng.nextInt(4));
                    } else {
                        engine.onPreferenceOrPermissionChanged(rng.nextBoolean(), rng.nextBoolean());
                    }
                }
                return null;
            }));
        }

        startGate.countDown();
        for (Future<?> f : futures) {
            f.get(15, TimeUnit.SECONDS);
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));

        // Deterministic final state after contention settles: active session + enabled + permitted -> true
        engine.onServiceStateChanged(true, 1);
        engine.onPreferenceOrPermissionChanged(true, true);

        FloatingOverlayEngine.Snapshot expected = engine.getSnapshot();
        FloatingOverlayEngine.Snapshot pulled = observerPulled.get();
        assertInvariants(expected);
        assertTrue(expected.shouldShowOverlay);
        assertTrue("Observer pulled state must converge to latest engine snapshot without stale overwrite",
            expected.hasSameDecision(pulled));
    }
}
