package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.view.Choreographer;
import io.github.nyzeep.orchestella.runtime.contract.DisplayControl;
import io.github.nyzeep.orchestella.runtime.contract.DisplayListener;
import io.github.nyzeep.orchestella.runtime.contract.DisplayMode;
import io.github.nyzeep.orchestella.runtime.contract.InputEvent;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public final class WaylandSurfaceViewLifecycleTest {

    private static final class FakeDisplayControl implements DisplayControl {
        DisplayMode mode = new DisplayMode(1280, 720, 1.0, 160, 60);
        final List<DisplayListener> listeners = new ArrayList<>();
        int lastResizeWidth = -1;
        int lastResizeHeight = -1;
        int resizeCallCount = 0;

        @Override
        public DisplayMode currentMode() {
            return mode;
        }

        @Override
        public boolean resizeDisplay(int width, int height) {
            this.lastResizeWidth = width;
            this.lastResizeHeight = height;
            this.resizeCallCount++;
            this.mode = mode.withDimensions(width, height);
            for (DisplayListener l : listeners) {
                l.onDisplayResized(width, height);
            }
            return true;
        }

        @Override
        public boolean updateScale(double scale) {
            this.mode = mode.withScale(scale);
            return true;
        }

        @Override
        public boolean updateTargetFps(int targetFps) {
            this.mode = mode.withFps(targetFps);
            return true;
        }

        @Override
        public void addDisplayListener(DisplayListener listener) {
            listeners.add(listener);
        }

        @Override
        public void removeDisplayListener(DisplayListener listener) {
            listeners.remove(listener);
        }
    }

    private static final class FakeDisplayChannel implements DisplayChannel {
        ConnectionState state = ConnectionState.CONNECTED;
        final List<StateListener> stateListeners = new ArrayList<>();
        final List<FrameListener> frameListeners = new ArrayList<>();
        boolean closed = false;

        @Override
        public ConnectionState state() {
            return state;
        }

        @Override
        public void addStateListener(StateListener listener) {
            stateListeners.add(listener);
        }

        @Override
        public void removeStateListener(StateListener listener) {
            stateListeners.remove(listener);
        }

        @Override
        public void registerFrameListener(FrameListener listener) {
            frameListeners.add(listener);
        }

        @Override
        public void unregisterFrameListener(FrameListener listener) {
            frameListeners.remove(listener);
        }

        @Override
        public boolean sendInputEvent(InputEvent event) {
            return true;
        }

        @Override
        public void close() {
            closed = true;
            state = ConnectionState.DISCONNECTED;
        }

        void notifyState(ConnectionState newState, String msg) {
            this.state = newState;
            for (StateListener l : stateListeners) {
                l.onStateChanged(newState, msg);
            }
        }
    }

    private static final class TestPresenter implements DoubleBufferedRenderer.SurfacePresenter {
        boolean ready = false;
        int presentCount = 0;

        @Override
        public boolean isReady() {
            return ready;
        }

        @Override
        public void setReady(boolean ready) {
            this.ready = ready;
        }

        @Override
        public void present(int[] pixels, int width, int height, ViewportAspectCalculator.ViewportMapping mapping) {
            presentCount++;
        }

        @Override
        public void clear(int color) {}

        @Override
        public void release() {
            ready = false;
        }
    }

    private static final class TestScheduler implements DisplayResizeDebounce.TaskScheduler {
        Runnable task;
        @Override
        public DisplayResizeDebounce.Cancellable schedule(long delayMs, Runnable task) {
            this.task = task;
            return () -> this.task = null;
        }
        void fire() {
            if (task != null) {
                Runnable t = task;
                task = null;
                t.run();
            }
        }
    }

    @Test
    public void vsyncCanBePostedByReaderAndCancelledAfterMainLoopDequeuesIt() throws Exception {
        List<Choreographer.FrameCallback> posted = new ArrayList<>();
        List<Choreographer.FrameCallback> removed = new ArrayList<>();
        List<String> delivered = new ArrayList<>();
        var scheduler = new WaylandSurfaceController.ChoreographerVsyncScheduler(posted::add, removed::add);
        Thread reader = new Thread(() -> scheduler.requestVsync(() -> delivered.add("old")));
        reader.start();
        reader.join(2000L);
        assertFalse(reader.isAlive());
        scheduler.requestVsync(() -> delivered.add("duplicate"));
        assertEquals(1, posted.size());
        Choreographer.FrameCallback dequeued = posted.remove(0);
        scheduler.cancel();
        assertEquals(List.of(dequeued), removed);

        scheduler.requestVsync(() -> {
            delivered.add("current");
            scheduler.requestVsync(() -> delivered.add("next"));
        });
        dequeued.doFrame(1L); // Already dequeued before cancel. Must not consume new work.
        assertTrue(delivered.isEmpty());
        var current = posted.remove(0);
        current.doFrame(2L);
        assertEquals(List.of("current"), delivered);
        assertEquals(List.of(current), posted);
        posted.remove(0).doFrame(3L);
        assertEquals(List.of("current", "next"), delivered);
        assertTrue(posted.isEmpty());
    }

    @Test
    public void surfaceHolderCallbackLifecycleTransitions() {
        TestPresenter presenter = new TestPresenter();
        TestScheduler debounceScheduler = new TestScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, (cb) -> {});
        WaylandSurfaceController controller = new WaylandSurfaceController(renderer, debounceScheduler);

        FakeSurfaceHolder holder = new FakeSurfaceHolder();

        // 1. Surface created
        controller.onSurfaceCreated(holder);
        assertTrue(presenter.ready);
        assertEquals(WaylandSurfaceController.SurfaceState.CREATED, controller.getSurfaceState());

        // 2. Surface changed (e.g. 1920x1080)
        controller.onSurfaceChanged(holder, 0, 1920, 1080);
        assertEquals(WaylandSurfaceController.SurfaceState.CHANGED, controller.getSurfaceState());
        assertEquals(1920, renderer.getViewportWidth());
        assertEquals(1080, renderer.getViewportHeight());

        // 3. Surface destroyed
        controller.onSurfaceDestroyed(holder);
        assertEquals(WaylandSurfaceController.SurfaceState.DESTROYED, controller.getSurfaceState());
        assertFalse(presenter.ready);
    }

    @Test
    public void dynamicBindingAndUnbindingOfDisplayChannelAndDisplayControl() {
        TestPresenter presenter = new TestPresenter();
        TestScheduler scheduler = new TestScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, (cb) -> {});
        WaylandSurfaceController controller = new WaylandSurfaceController(renderer, scheduler);

        FakeDisplayControl displayControl = new FakeDisplayControl();
        FakeDisplayChannel channel = new FakeDisplayChannel();

        assertFalse(controller.isBound());

        // Bind
        controller.bind(displayControl, channel);
        assertTrue(controller.isBound());
        assertEquals(1, channel.frameListeners.size());
        assertEquals(1, channel.stateListeners.size());

        // Unbind
        controller.unbind();
        assertFalse(controller.isBound());
        assertEquals(0, channel.frameListeners.size());
        assertEquals(0, channel.stateListeners.size());
    }

    @Test
    public void renegotiatesDisplayDimensionsOnSurfaceChanged() {
        TestPresenter presenter = new TestPresenter();
        TestScheduler scheduler = new TestScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, (cb) -> {});
        WaylandSurfaceController controller = new WaylandSurfaceController(renderer, scheduler);

        FakeDisplayControl displayControl = new FakeDisplayControl();
        FakeDisplayChannel channel = new FakeDisplayChannel();
        controller.bind(displayControl, channel);

        FakeSurfaceHolder holder = new FakeSurfaceHolder();
        controller.onSurfaceCreated(holder);

        // Screen rotation to 2400x1080
        controller.onSurfaceChanged(holder, 0, 2400, 1080);
        assertEquals(0, displayControl.resizeCallCount);

        // Debounce timer fires
        scheduler.fire();
        assertEquals(1, displayControl.resizeCallCount);
        assertEquals(2400, displayControl.lastResizeWidth);
        assertEquals(1080, displayControl.lastResizeHeight);
    }

    @Test
    public void appForegroundBackgroundLifecycle() {
        TestPresenter presenter = new TestPresenter();
        TestScheduler scheduler = new TestScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, (cb) -> {});
        WaylandSurfaceController controller = new WaylandSurfaceController(renderer, scheduler);

        FakeDisplayControl displayControl = new FakeDisplayControl();
        FakeDisplayChannel channel = new FakeDisplayChannel();
        controller.bind(displayControl, channel);

        FakeSurfaceHolder holder = new FakeSurfaceHolder();
        controller.onSurfaceCreated(holder);

        // Background: onPause / onStop
        controller.onPause();
        assertEquals(WaylandSurfaceController.LifecycleState.PAUSED, controller.getLifecycleState());
        assertFalse(controller.isRenderingActive());

        controller.onStop();
        assertEquals(WaylandSurfaceController.LifecycleState.STOPPED, controller.getLifecycleState());

        // Foreground: onResume
        controller.onResume();
        assertEquals(WaylandSurfaceController.LifecycleState.RESUMED, controller.getLifecycleState());
        assertTrue(controller.isRenderingActive());

        // Destroy
        controller.onDestroy();
        assertEquals(WaylandSurfaceController.LifecycleState.DESTROYED, controller.getLifecycleState());
        assertFalse(controller.isBound());
    }

    @Test
    public void hudBadgeReportsAccurateStateAndFps() {
        TestPresenter presenter = new TestPresenter();
        TestScheduler scheduler = new TestScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, (cb) -> {});
        WaylandSurfaceController controller = new WaylandSurfaceController(renderer, scheduler);

        FakeDisplayControl displayControl = new FakeDisplayControl();
        FakeDisplayChannel channel = new FakeDisplayChannel();
        controller.bind(displayControl, channel);

        FakeSurfaceHolder holder = new FakeSurfaceHolder();
        controller.onSurfaceCreated(holder);
        controller.onSurfaceChanged(holder, 0, 2400, 1080);

        WaylandSurfaceController.HudBadgeInfo badge = controller.getHudBadgeInfo();
        assertNotNull(badge);
        assertEquals(DisplayChannel.ConnectionState.CONNECTED, badge.connectionState());
        assertEquals(2400, badge.viewportWidth());
        assertEquals(1080, badge.viewportHeight());
        assertTrue(badge.toBadgeText().startsWith("RFB ["));
        assertFalse(badge.toBadgeText().contains("Wayland"));
        assertTrue(badge.toBadgeText().contains("CONNECTED"));
        assertTrue(badge.toBadgeText().contains("2400x1080"));

        // Disconnect channel
        channel.notifyState(DisplayChannel.ConnectionState.DISCONNECTED, "Socket closed");
        WaylandSurfaceController.HudBadgeInfo disconnectedBadge = controller.getHudBadgeInfo();
        assertEquals(DisplayChannel.ConnectionState.DISCONNECTED, disconnectedBadge.connectionState());
        assertTrue(disconnectedBadge.toBadgeText().startsWith("RFB ["));
        assertTrue(disconnectedBadge.toBadgeText().contains("DISCONNECTED"));
    }

    @Test
    public void pausedAndRetiredBindingsCannotPresentOrOverwriteCurrentState() {
        TestPresenter presenter = new TestPresenter();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, Runnable::run);
        WaylandSurfaceController controller = new WaylandSurfaceController(renderer, new TestScheduler());
        FakeDisplayChannel first = new FakeDisplayChannel();
        controller.bind(new FakeDisplayControl(), first);
        controller.onSurfaceCreated(new FakeSurfaceHolder());
        DisplayChannel.FrameListener retiredFrame = first.frameListeners.get(0);
        DisplayChannel.StateListener retiredState = first.stateListeners.get(0);
        DisplayChannel.FrameData frame = new DisplayChannel.FrameData(2, 2, 8, 1, new byte[16], 1, 1);
        retiredFrame.onFrameAvailable(frame);
        assertEquals(1, presenter.presentCount);
        controller.onPause();
        retiredFrame.onFrameAvailable(frame);
        assertEquals(1, presenter.presentCount);
        assertNull(renderer.getFrontBuffer());
        controller.onResume();
        assertEquals(1, first.frameListeners.size());
        retiredFrame.onFrameAvailable(frame);
        assertEquals(2, presenter.presentCount);
        FakeDisplayChannel current = new FakeDisplayChannel();
        controller.bind(new FakeDisplayControl(), current);
        retiredFrame.onFrameAvailable(frame);
        retiredState.onStateChanged(DisplayChannel.ConnectionState.ERROR, "late retired stream");
        assertEquals(2, presenter.presentCount);
        assertEquals(DisplayChannel.ConnectionState.CONNECTED, controller.getHudBadgeInfo().connectionState());
        current.frameListeners.get(0).onFrameAvailable(frame);
        assertEquals(3, presenter.presentCount);
        DisplayChannel.FrameListener lateAfterDestroy = current.frameListeners.get(0);
        controller.onDestroy();
        lateAfterDestroy.onFrameAvailable(frame);
        assertEquals(3, presenter.presentCount);
        assertNull(renderer.getFrontBuffer());
    }

    @Test
    public void rebindingAndDestroyCloseAndroidHeldImeConnections() {
        TestPresenter presenter = new TestPresenter();
        WaylandSurfaceController controller = new WaylandSurfaceController(
                new DoubleBufferedRenderer(presenter, Runnable::run), new TestScheduler());
        WaylandSurfaceView view = new WaylandSurfaceView(null, controller);
        FakeDisplayChannel first = new FakeDisplayChannel();
        view.bind(new FakeDisplayControl(), first);
        ImeBridgeInputConnection previous = view.getImeBridgeInputConnection();
        assertTrue(previous.commitText("first", 1));
        view.bind(new FakeDisplayControl(), new FakeDisplayChannel());
        assertFalse(previous.commitText("late input for the old instance", 1));
        ImeBridgeInputConnection current = view.getImeBridgeInputConnection();
        assertTrue(current.commitText("current", 1));
        view.bind(null, null);
        assertFalse(current.commitText("late input after unbind", 1));
        assertNull(view.getTouchGestureMapper());
        assertNull(view.getImeBridgeInputConnection());
        view.bind(new FakeDisplayControl(), new FakeDisplayChannel());
        ImeBridgeInputConnection destroyed = view.getImeBridgeInputConnection();
        view.onDestroy();
        assertFalse(destroyed.commitText("late input after destroy", 1));
        assertFalse(controller.isBound());
    }

    @Test
    public void waylandSurfaceViewDelegatesToController() {
        TestPresenter presenter = new TestPresenter();
        TestScheduler scheduler = new TestScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, (cb) -> {});
        WaylandSurfaceController controller = new WaylandSurfaceController(renderer, scheduler);

        WaylandSurfaceView view = new WaylandSurfaceView(null, controller);
        assertEquals(controller, view.getController());

        FakeSurfaceHolder holder = new FakeSurfaceHolder();
        view.surfaceCreated(holder);
        assertEquals(WaylandSurfaceController.SurfaceState.CREATED, controller.getSurfaceState());

        view.surfaceChanged(holder, 0, 1920, 1080);
        assertEquals(WaylandSurfaceController.SurfaceState.CHANGED, controller.getSurfaceState());

        view.surfaceDestroyed(holder);
        assertEquals(WaylandSurfaceController.SurfaceState.DESTROYED, controller.getSurfaceState());
    }

    @Test
    public void surfaceCallbacksFireExactlyOnceOnNativePresenterWithoutDoubleRegistration() {
        NativePresenterContractTest.NativeFixture fixture = new NativePresenterContractTest.NativeFixture();
        NativeGlesSurfacePresenter presenter = new NativeGlesSurfacePresenter(fixture.holder, fixture);
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, Runnable::run);
        TestScheduler scheduler = new TestScheduler();
        WaylandSurfaceController controller = new WaylandSurfaceController(renderer, scheduler);
        WaylandSurfaceView view = new WaylandSurfaceView(null, controller);

        assertFalse("presenter must not add a second SurfaceHolder.Callback",
                fixture.callbacks.callbacks.contains(presenter));

        view.surfaceCreated(fixture.holder);
        view.surfaceChanged(fixture.holder, 0, 1440, 3120);
        view.surfaceDestroyed(fixture.holder);

        assertEquals(1, fixture.initializeCalls);
        assertEquals(1, fixture.changeCalls);
        assertEquals(1, fixture.destroyCalls);

        // Controller keeps physical viewport 1440x3120 while resize debounce dispatches budgeted 1390x3014.
        assertEquals(1440, renderer.getViewportWidth());
        assertEquals(3120, renderer.getViewportHeight());
        FakeDisplayControl displayControl = new FakeDisplayControl();
        controller.bind(displayControl, new FakeDisplayChannel());
        view.surfaceChanged(fixture.holder, 0, 1440, 3120);
        scheduler.fire();
        assertEquals(1390, displayControl.lastResizeWidth);
        assertEquals(3014, displayControl.lastResizeHeight);

        view.onDestroy();
        assertTrue(controller.getResizeDebounce().isClosed());
    }

    @Test
    public void surfaceChangedPrefersArrivedFrameDimensionsOverStaleDisplayModeForTouchMapping() {
        TestPresenter presenter = new TestPresenter();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, Runnable::run);
        WaylandSurfaceController controller = new WaylandSurfaceController(renderer, new TestScheduler());
        WaylandSurfaceView view = new WaylandSurfaceView(null, controller);

        FakeDisplayControl displayControl = new FakeDisplayControl(); // starts at 1280x720
        FakeDisplayChannel channel = new FakeDisplayChannel();
        view.bind(displayControl, channel);
        FakeSurfaceHolder holder = new FakeSurfaceHolder();
        view.surfaceCreated(holder);

        // Deliver a portrait frame while displayControl.currentMode() still reports stale 1280x720.
        DisplayChannel.FrameData portraitFrame = DisplayChannel.FrameData.fromOwned(
                1080, 2400, 1080 * 4, DisplayChannel.FrameData.FORMAT_RGBA_8888,
                new byte[1080 * 2400 * 4], 1L, 100L);
        for (DisplayChannel.FrameListener listener : channel.frameListeners) {
            listener.onFrameAvailable(portraitFrame);
        }

        view.surfaceChanged(holder, 0, 1080, 2400);
        ViewportAspectCalculator.ViewportMapping mapping = view.getTouchGestureMapper().getViewportMapping();
        assertEquals(1080, mapping.contentWidth());
        assertEquals(2400, mapping.contentHeight());
        assertTrue(mapping.isExactFit());
        view.onDestroy();
    }

    @Test
    public void desktopSurfaceControllerProvidesBudgetNegotiationAndIdempotentTeardown() {
        TestPresenter presenter = new TestPresenter();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, Runnable::run);
        WaylandSurfaceController controller = new WaylandSurfaceController(renderer, new TestScheduler());
        WaylandSurfaceView view = new WaylandSurfaceView(null, controller);

        DesktopSurfaceController surfaceController =
                new DesktopSurfaceController(view, null, null, 2.0, null);
        assertEquals(1390, surfaceController.negotiatedViewport(1440, 3120).width());
        assertEquals(3014, surfaceController.negotiatedViewport(1440, 3120).height());

        surfaceController.onActivityDestroyed();
        surfaceController.onActivityDestroyed();
        assertTrue(controller.getResizeDebounce().isClosed());
    }

    @Test
    public void textEditorCheckAndInputConnectionRenewalFollowChannelState() {
        TestPresenter presenter = new TestPresenter();
        WaylandSurfaceController controller = new WaylandSurfaceController(
                new DoubleBufferedRenderer(presenter, Runnable::run), new TestScheduler());
        WaylandSurfaceView view = new WaylandSurfaceView(null, controller);
        assertFalse(view.onCheckIsTextEditor());

        FakeDisplayChannel channel = new FakeDisplayChannel();
        view.bind(new FakeDisplayControl(), channel);
        assertTrue(view.onCheckIsTextEditor());

        ImeBridgeInputConnection first = view.getImeBridgeInputConnection();
        ImeBridgeInputConnection renewed =
                (ImeBridgeInputConnection) view.onCreateInputConnection(new android.view.inputmethod.EditorInfo());
        assertNotNull(renewed);
        assertFalse(first.commitText("stale", 1));
        assertTrue(renewed.commitText("active", 1));

        channel.state = DisplayChannel.ConnectionState.DISCONNECTED;
        assertFalse(view.onCheckIsTextEditor());
        view.onDestroy();
    }

    @Test
    public void sameSurfaceWakeReplacesStaleModeAndFollowsImeWithoutSurfaceChanged() {
        TestScheduler scheduler = new TestScheduler();
        WaylandSurfaceController controller = new WaylandSurfaceController(
                new DoubleBufferedRenderer(new TestPresenter(), Runnable::run), scheduler);
        FakeDisplayControl display = new FakeDisplayControl();
        controller.bind(display, new FakeDisplayChannel());
        FakeSurfaceHolder holder = new FakeSurfaceHolder();
        controller.onSurfaceCreated(holder);
        controller.reconcileViewport(2200, 1080);
        scheduler.fire();
        for (int i = 0; i < 3; ++i) {
            controller.onPause();
            display.mode = display.mode.withDimensions(1080, 2200);
            controller.onSurfaceChanged(holder, 0, 1080, 2200);
            assertFalse(controller.getResizeDebounce().hasPendingResize());
            controller.onResume();
            controller.reconcileViewport(2200, 1080);
            scheduler.fire();
            assertEquals(2200, display.mode.width());
            assertEquals(1080, display.mode.height());
            controller.reconcileViewport(2200, 620);
            scheduler.fire();
            assertEquals(620, display.mode.height());
            assertEquals(620, controller.getRenderer().getViewportHeight());
            controller.reconcileViewport(2200, 1080);
            scheduler.fire();
            controller.reconcileViewport(2200, 1080);
            assertFalse(controller.getResizeDebounce().hasPendingResize());
        }
        assertEquals(10, display.resizeCallCount);
        controller.onDestroy();
    }

    @Test
    public void resumeReDispatchesCancelledPendingResizeWithoutWaitingForRotation() {
        TestPresenter presenter = new TestPresenter();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, Runnable::run);
        TestScheduler scheduler = new TestScheduler();
        WaylandSurfaceController controller = new WaylandSurfaceController(renderer, scheduler);
        FakeDisplayControl displayControl = new FakeDisplayControl(); // starts at 1280x720
        FakeDisplayChannel channel = new FakeDisplayChannel();
        controller.bind(displayControl, channel);
        FakeSurfaceHolder holder = new FakeSurfaceHolder();

        // Surface resized to landscape 2200x1080, then screen turned off before debounce fired.
        controller.onSurfaceCreated(holder);
        controller.onSurfaceChanged(holder, 0, 2200, 1080);
        assertTrue(controller.getResizeDebounce().hasPendingResize());
        controller.onPause();
        assertFalse(controller.getResizeDebounce().hasPendingResize());

        // Screen wakes up with the same 2200x1080 surface (Android does NOT re-emit surfaceChanged).
        controller.onResume();
        scheduler.fire();
        assertTrue("Wake resume must re-dispatch cancelled resize so guest exits stale mode",
                displayControl.lastResizeWidth > displayControl.lastResizeHeight
                        && displayControl.lastResizeWidth != 1280);
        controller.onDestroy();
    }
}
