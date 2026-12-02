package io.github.nyzeep.orchestella.terminal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Looper;
import android.provider.Settings;
import android.view.HapticFeedbackConstants;
import android.view.View;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowLooper;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
public final class TerminalBellFeedbackTest {
    private static final String BELL = "\u0007";

    private ActivityController<Activity> controller;
    private FeedbackView host;
    private TerminalBellFeedback feedback;
    private TerminalScreenModel active;

    @Before public void setUp() {
        controller = Robolectric.buildActivity(Activity.class).setup();
        Activity activity = controller.get();
        host = new FeedbackView(activity);
        activity.setContentView(host);
        controller.windowFocusChanged(true);
        feedback = new TerminalBellFeedback(host);
        active = new TerminalScreenModel(80, 24);
        feedback.setActiveScreen(active);
        setAnimatorScale(1f);
    }

    @After public void tearDown() {
        feedback.setActiveScreen(null);
        controller.pause().stop().destroy();
    }

    @Test public void activeBellFloodCoalescesAndBackgroundBellsStaySilent() throws InterruptedException {
        feedback.setEnabled(true, false);
        ShadowLooper main = shadowOf(Looper.getMainLooper());
        main.idle();
        TerminalScreenModel inactive = new TerminalScreenModel(80, 24);
        inactive.append(BELL.repeat(100));
        assertTrue(main.isIdle());
        assertTrue(host.haptics.isEmpty());

        Thread pump = new Thread(() -> active.append(BELL.repeat(100)));
        pump.start();
        pump.join(5000);
        assertFalse(pump.isAlive());
        assertTrue(host.haptics.isEmpty());
        main.runOneTask();
        assertTrue("A BEL flood leaves no second dispatch to run", main.isIdle());
        assertEquals(List.of(HapticFeedbackConstants.CLOCK_TICK), host.haptics);

        feedback.setActiveScreen(inactive);
        main.idleFor(Duration.ofMillis(249));
        inactive.append(BELL.repeat(100));
        assertTrue(main.isIdle());
        assertEquals(1, host.haptics.size());

        main.idleFor(Duration.ofMillis(1));
        inactive.append(BELL);
        main.idle();
        assertEquals(2, host.haptics.size());
    }

    @Test public void queuedBellCannotFollowASessionSwitchOrEscapeMute() {
        active.append(BELL);
        TerminalScreenModel next = new TerminalScreenModel(80, 24);
        feedback.setActiveScreen(next);
        active.append(BELL);
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(host.haptics.isEmpty());

        next.append(BELL);
        feedback.setEnabled(false, false);
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(host.haptics.isEmpty());

        feedback.setEnabled(true, true);
        next.append(BELL);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(List.of(HapticFeedbackConstants.CLOCK_TICK), host.haptics);
    }

    @Test public void foregroundReleaseDropsPendingAndInFlightBackgroundOutput() throws Exception {
        feedback.setEnabled(true, false);
        CountDownLatch parserPaused = new CountDownLatch(1);
        CountDownLatch finishParsing = new CountDownLatch(1);
        active.setResponseSink(ignored -> {
            parserPaused.countDown();
            try {
                assertTrue("Foreground release must not wait for the parser", finishParsing.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        });

        ExecutorService pump = Executors.newSingleThreadExecutor();
        try {
            Future<?> output = pump.submit(() -> active.append(BELL + "\u001b[6n" + BELL));
            assertTrue(parserPaused.await(5, TimeUnit.SECONDS));
            feedback.setActiveScreen(null);
            finishParsing.countDown();
            output.get(5, TimeUnit.SECONDS);

            feedback.setActiveScreen(active);
            shadowOf(Looper.getMainLooper()).idle();
            assertTrue(host.haptics.isEmpty());
            active.append(BELL);
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(List.of(HapticFeedbackConstants.CLOCK_TICK), host.haptics);
        } finally {
            finishParsing.countDown();
            pump.shutdownNow();
        }
    }

    @Test public void unbindingAReplacedOwnerDoesNotDropTheNewOwnersListener() {
        TerminalBellFeedback nextOwner = new TerminalBellFeedback(host);
        nextOwner.setActiveScreen(active);
        feedback.setActiveScreen(null);

        active.append(BELL);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(List.of(HapticFeedbackConstants.CLOCK_TICK), host.haptics);
        nextOwner.setActiveScreen(null);
    }

    @Test public void queuedBellFromAReplacedOwnerIsDiscarded() {
        active.append(BELL);
        TerminalBellFeedback replacement = new TerminalBellFeedback(host);
        replacement.setActiveScreen(active);
        try {
            shadowOf(Looper.getMainLooper()).idle();
            assertTrue(host.haptics.isEmpty());

            active.append(BELL);
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(List.of(HapticFeedbackConstants.CLOCK_TICK), host.haptics);
        } finally {
            replacement.setActiveScreen(null);
        }
    }

    @Test public void newlyEnabledChannelDoesNotPlayAnAlreadyQueuedBell() {
        feedback.setEnabled(false, true);
        active.append(BELL);
        feedback.setEnabled(true, true);
        shadowOf(Looper.getMainLooper()).idle();

        assertTrue(host.haptics.isEmpty());
        assertTrue(Color.alpha(render().getPixel(0, 12)) > 0);
    }

    @Test public void reducedMotionSuppressesOnlyTheEdgeFlash() {
        setAnimatorScale(0f);
        active.append(BELL);
        shadowOf(Looper.getMainLooper()).idle();

        assertEquals(List.of(HapticFeedbackConstants.CLOCK_TICK), host.haptics);
        assertEquals(Color.TRANSPARENT, render().getPixel(0, 12));
    }

    @Test public void silentFlashChecksAreThrottledButDoNotDelayNewHaptics() {
        feedback.setEnabled(false, true);
        setAnimatorScale(0f);
        active.append(BELL);
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(host.haptics.isEmpty());
        assertEquals(Color.TRANSPARENT, render().getPixel(0, 12));

        active.append(BELL.repeat(100));
        assertTrue(shadowOf(Looper.getMainLooper()).isIdle());

        feedback.setEnabled(true, true);
        active.append(BELL);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(List.of(HapticFeedbackConstants.CLOCK_TICK), host.haptics);
        assertEquals(Color.TRANSPARENT, render().getPixel(0, 12));
    }

    @Test public void reduceMotionClearsAFlashAlreadyInProgress() {
        active.append(BELL);
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(Color.alpha(render().getPixel(0, 12)) > 0);

        setAnimatorScale(0f);
        assertEquals(Color.TRANSPARENT, render().getPixel(0, 12));
        setAnimatorScale(1f);
        assertEquals(Color.TRANSPARENT, render().getPixel(0, 12));
    }

    @Test public void anUnfocusedTerminalWindowDoesNotPlayFeedback() {
        controller.windowFocusChanged(false);
        active.append(BELL);
        shadowOf(Looper.getMainLooper()).idle();
        controller.windowFocusChanged(true);

        assertTrue(host.haptics.isEmpty());
        assertEquals(Color.TRANSPARENT, render().getPixel(0, 12));
    }

    @Test public void edgeFlashCanStayOnWithHapticsOffAndClearsOnItsOwn() {
        feedback.setEnabled(false, true);
        active.append(BELL);
        shadowOf(Looper.getMainLooper()).idle();

        Bitmap flashing = render();
        assertTrue(Color.alpha(flashing.getPixel(0, 12)) > 0);
        assertEquals(Color.TRANSPARENT, flashing.getPixel(16, 12));
        assertTrue(host.haptics.isEmpty());

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(120));
        assertEquals(Color.TRANSPARENT, render().getPixel(0, 12));
    }

    private void setAnimatorScale(float scale) {
        Settings.Global.putFloat(host.getContext().getContentResolver(),
                Settings.Global.ANIMATOR_DURATION_SCALE, scale);
    }

    private Bitmap render() {
        Bitmap bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888);
        feedback.draw(new Canvas(bitmap), 0, 0, bitmap.getWidth(), bitmap.getHeight(), Color.WHITE);
        return bitmap;
    }

    private static final class FeedbackView extends View {
        private final List<Integer> haptics = new ArrayList<>();

        FeedbackView(Activity activity) {
            super(activity);
        }

        @Override public boolean performHapticFeedback(int feedbackConstant) {
            haptics.add(feedbackConstant);
            return true;
        }
    }
}
