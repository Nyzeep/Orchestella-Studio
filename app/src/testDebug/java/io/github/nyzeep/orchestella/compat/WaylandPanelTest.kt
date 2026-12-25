package io.github.nyzeep.orchestella.compat

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.IntOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaylandPanelTest {
    @Test fun draggingMapsTheScaledFrameAndClampsToItsLastPixel() {
        assertEquals(IntOffset(240, 150), waylandPoint(360f, 225f, 720, 450))
        assertEquals(IntOffset(479, 0), waylandPoint(721f, -30f, 720, 450))
        assertEquals(IntOffset(0, 299), waylandPoint(-4f, 160f, 240, 150))
        assertNull(waylandPoint(0f, 0f, 0, 1))
        assertNull(waylandPoint(Float.NaN, 0f, 1, 1))
    }

    @Test fun landscapeKeepsImageAndActionsWithinSafeArea() {
        for ((width, height) in listOf(738f to 314f, 448f to 230f, 1050f to 650f, 790f to 147f)) {
            val frame = landscapeFrameWidth(width, height)
            assertTrue(frame > 0f && frame <= 720f)
            assertTrue(frame * 300f / 480f <= height + 0.01f)
            assertTrue(width - frame >= 224f)
        }
    }

    @Test fun portraitAndTinySplitScreenRetainScrollableLayout() {
        assertEquals(0f, landscapeFrameWidth(346f, 770f), 0f)
        assertEquals(0f, landscapeFrameWidth(425f, 278f), 0f)
        assertEquals(0f, landscapeFrameWidth(620f, 110f), 0f)
    }

    @Test fun themeColorsAndEvdevKeycodesMatchWaylandClientContract() {
        assertEquals("#0D1321", waylandHexColor(0xFF0D1321.toInt()))
        assertEquals("#4CC9F0", waylandHexColor(0x804CC9F0.toInt()))
        assertEquals("#000000", waylandHexColor(0xFF000000.toInt()))
        assertEquals(105, waylandEvdevKey(Key.DirectionLeft))
        assertEquals(106, waylandEvdevKey(Key.DirectionRight))
        assertEquals(103, waylandEvdevKey(Key.DirectionUp))
        assertEquals(108, waylandEvdevKey(Key.DirectionDown))
        assertEquals(15, waylandEvdevKey(Key.Tab))
        assertEquals(57, waylandEvdevKey(Key.Spacebar))
        assertEquals(19, waylandEvdevKey(Key.R))
        assertEquals(1, waylandEvdevKey(Key.Escape))
        assertNull(waylandEvdevKey(Key.VolumeUp))
        assertEquals("wlclient", WaylandMode.LINUX_CLIENT.command)
        assertEquals("wlview", WaylandMode.HOST_SAMPLE.command)
    }
}
