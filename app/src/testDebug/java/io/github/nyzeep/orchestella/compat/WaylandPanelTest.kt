package io.github.nyzeep.orchestella.compat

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
}
