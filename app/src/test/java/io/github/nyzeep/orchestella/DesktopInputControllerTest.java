package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import io.github.nyzeep.orchestella.ModifierKeyStateMachine.ModifierKey;
import io.github.nyzeep.orchestella.ModifierKeyStateMachine.ModifierState;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.InputEvent;
import io.github.nyzeep.orchestella.runtime.contract.KeyEvent;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/**
 * G-03: the pure input logic split out of DesktopActivity — modifier key labels
 * (* latched, # locked) and the touch-sensitivity option index — keeps its exact
 * pre-split behavior.
 */
public final class DesktopInputControllerTest {

    @Test
    public void releasedModifierShowsBareLabel() {
        assertEquals("CTRL", DesktopInputController.modifierLabel("CTRL", ModifierState.RELEASED));
        assertEquals("SUPER", DesktopInputController.modifierLabel("SUPER", ModifierState.RELEASED));
    }

    @Test
    public void latchedModifierShowsStarSuffix() {
        assertEquals("ALT*", DesktopInputController.modifierLabel("ALT", ModifierState.LATCHED));
        assertEquals("SHIFT*", DesktopInputController.modifierLabel("SHIFT", ModifierState.LATCHED));
    }

    @Test
    public void lockedModifierShowsHashSuffix() {
        assertEquals("CTRL#", DesktopInputController.modifierLabel("CTRL", ModifierState.LOCKED));
        assertEquals("SUPER#", DesktopInputController.modifierLabel("SUPER", ModifierState.LOCKED));
    }

    @Test
    public void sensitivityIndexMatchesExactFactors() {
        assertEquals(0, DesktopInputController.sensitivityIndexFor(0.6));
        assertEquals(1, DesktopInputController.sensitivityIndexFor(0.8));
        assertEquals(2, DesktopInputController.sensitivityIndexFor(1.0));
        assertEquals(3, DesktopInputController.sensitivityIndexFor(1.3));
        assertEquals(4, DesktopInputController.sensitivityIndexFor(1.6));
    }

    @Test
    public void sensitivityIndexSnapsToNearestOptionWithinOneTenth() {
        assertEquals(1, DesktopInputController.sensitivityIndexFor(0.85));
        assertEquals(2, DesktopInputController.sensitivityIndexFor(0.95));
        assertEquals(2, DesktopInputController.sensitivityIndexFor(1.05));
        assertEquals(3, DesktopInputController.sensitivityIndexFor(1.35));
    }

    @Test
    public void sensitivityIndexDefaultsToBalancedWhenNothingMatches() {
        // 0.7 lands on 0.6 in binary double (0.09999... < 0.1) — the pre-split formula's
        // own behavior; only factors beyond every option fall through to the default.
        assertEquals(0, DesktopInputController.sensitivityIndexFor(0.7));
        assertEquals(2, DesktopInputController.sensitivityIndexFor(5.0));
        assertEquals(2, DesktopInputController.sensitivityIndexFor(0.0));
    }

    @Test
    public void sensitivityFactorTableKeepsItsDialogCopyOrder() {
        double[] factors = DesktopInputController.SENSITIVITY_FACTORS;
        assertEquals(5, factors.length);
        assertEquals(0.6, factors[0], 1e-9);
        assertEquals(1.0, factors[2], 1e-9);
        assertEquals(1.6, factors[4], 1e-9);
    }

    @Test
    public void dispatchKeyMergesPhysicalAndVirtualModifiersAndConsumesLatch() {
        final List<InputEvent> events = new ArrayList<>();
        DisplayChannel fakeChannel = new DisplayChannel() {
            @Override public ConnectionState state() { return ConnectionState.CONNECTED; }
            @Override public void addStateListener(StateListener l) {}
            @Override public void removeStateListener(StateListener l) {}
            @Override public void registerFrameListener(FrameListener l) {}
            @Override public void unregisterFrameListener(FrameListener l) {}
            @Override public boolean sendInputEvent(InputEvent e) { events.add(e); return true; }
            @Override public void close() {}
        };
        DesktopInputController controller = new DesktopInputController(null, fakeChannel, () -> fakeChannel, null);
        controller.virtualKeyBar().pressModifier(ModifierKey.CTRL, 100L);

        // Android KEYCODE_C = 31 -> Linux KEY_C (46), combined with physical Shift
        Boolean downResult = controller.dispatchKey(
                31, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.META_SHIFT_ON);
        Boolean upResult = controller.dispatchKey(
                31, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.META_SHIFT_ON);

        assertEquals(Boolean.TRUE, downResult);
        assertEquals(Boolean.TRUE, upResult);
        assertEquals(2, events.size());
        KeyEvent press = (KeyEvent) events.get(0);
        KeyEvent release = (KeyEvent) events.get(1);
        assertEquals(KeyEvent.KEY_C, press.keyCode());
        assertEquals(KeyEvent.MOD_CTRL | KeyEvent.MOD_SHIFT, press.modifiers());
        assertEquals(KeyEvent.MOD_SHIFT, release.modifiers());
        assertEquals(ModifierState.RELEASED,
                controller.virtualKeyBar().getStateMachine().getState(ModifierKey.CTRL));
    }

    @Test
    public void setChannelSynchronizesVirtualKeyBarChannel() {
        DisplayChannel first = new DisplayChannel() {
            @Override public ConnectionState state() { return ConnectionState.CONNECTED; }
            @Override public void addStateListener(StateListener l) {}
            @Override public void removeStateListener(StateListener l) {}
            @Override public void registerFrameListener(FrameListener l) {}
            @Override public void unregisterFrameListener(FrameListener l) {}
            @Override public boolean sendInputEvent(InputEvent e) { return true; }
            @Override public void close() {}
        };
        DisplayChannel second = new DisplayChannel() {
            @Override public ConnectionState state() { return ConnectionState.CONNECTED; }
            @Override public void addStateListener(StateListener l) {}
            @Override public void removeStateListener(StateListener l) {}
            @Override public void registerFrameListener(FrameListener l) {}
            @Override public void unregisterFrameListener(FrameListener l) {}
            @Override public boolean sendInputEvent(InputEvent e) { return true; }
            @Override public void close() {}
        };
        DesktopInputController controller = new DesktopInputController(null, first, () -> second, null);
        controller.setChannel(second);
        assertEquals(second, controller.virtualKeyBar().getChannel());
    }

    @Test
    public void touchModeLabelsMatchTrackpadAndDirectTouchCopy() {
        assertEquals("触控板", DesktopInputController.touchModeLabel(TouchGestureMapper.TouchMode.TRACKPAD));
        assertEquals("直触", DesktopInputController.touchModeLabel(TouchGestureMapper.TouchMode.TOUCHSCREEN));
        assertNotNull(DesktopInputController.touchModeLabel(null));
    }
}
