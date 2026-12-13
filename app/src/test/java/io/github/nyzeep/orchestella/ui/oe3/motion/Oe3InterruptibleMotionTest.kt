package io.github.nyzeep.orchestella.ui.oe3.motion

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.oe3.tokens.OeSpring
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w360dp-h480dp-mdpi")
class Oe3InterruptibleMotionTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var motion: Oe3InterruptibleTransitionState

    private fun mount() {
        compose.mainClock.autoAdvance = false
        compose.setContent { motion = rememberOe3Transition(0f, OeSpring.SheetSettle) }
    }

    @Test fun fiveProgressBandsReverseFromDisplayedPositionAndVelocity() {
        mount()
        for (fraction in listOf(.25f, .30f, .50f, .70f, .75f)) {
            for (opening in listOf(true, false)) {
                val start = if (opening) 0f else 1f
                val end = 1f - start
                compose.runOnIdle { motion.moveTo(start, reduced = true); motion.moveTo(end) }
                compose.mainClock.advanceTimeUntil(800) { abs(motion.value - start) >= fraction }
                var before = 0f
                compose.runOnIdle {
                    before = motion.value
                    val velocity = motion.velocity
                    assertTrue(before in .05f.. .95f)
                    motion.moveTo(start)
                    assertEquals(before, motion.value, 0f)
                    assertEquals(velocity, motion.velocity, 0f)
                    assertEquals(start, motion.target, 0f)
                }
                repeat(4) {
                    compose.mainClock.advanceTimeByFrame()
                    compose.runOnIdle {
                        assertTrue("unphysical jump on post-interruption frame", abs(motion.value - before) < .28f)
                        before = motion.value
                    }
                }
                compose.mainClock.advanceTimeBy(1000)
                compose.runOnIdle { assertEquals(start, motion.value, 0f) }
            }
        }
    }

    @Test fun sameTargetDoesNotRestartAndZeroScaleSettlesWithoutAClockTick() {
        mount()
        compose.runOnIdle { motion.moveTo(1f) }
        compose.mainClock.advanceTimeUntil(800) { motion.value > .2f }
        compose.runOnIdle {
            val v = motion.velocity
            assertFalse(motion.moveTo(1f))
            assertEquals(v, motion.velocity, 0f)
            motion.moveTo(1f, reduced = true)
            assertEquals(1f, motion.value, 0f)
            assertEquals(0f, motion.velocity, 0f)
            repeat(5) { motion.moveTo(if (it % 2 == 0) 0f else 1f, reduced = true) }
            assertEquals(0f, motion.value, 0f)
        }
    }
}
