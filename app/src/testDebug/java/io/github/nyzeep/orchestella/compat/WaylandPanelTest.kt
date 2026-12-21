package io.github.nyzeep.orchestella.compat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WaylandPanelTest {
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
