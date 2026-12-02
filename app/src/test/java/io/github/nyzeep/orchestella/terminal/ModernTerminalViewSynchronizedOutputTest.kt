package io.github.nyzeep.orchestella.terminal

import android.graphics.Canvas
import android.os.Looper
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ModernTerminalView
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ModernTerminalViewSynchronizedOutputTest {
    @Test
    fun directRenderHoldsTheFrameAndPresentsOnceAfterTimeout() {
        var monotonicNanos = 0L
        val screen = TerminalScreenModel(40, 12)
        screen.setNanoClock { monotonicNanos }
        val view = ModernTerminalView(ApplicationProvider.getApplicationContext())
        view.setSessionScreen(screen)
        var presentations = 0
        view.setPresentProbe { presentations++ }
        view.appendSessionOutput("base\r\n")
        val transcript = view.getChildAt(0) as TextView
        transcript.draw(Canvas())

        view.appendSessionOutput("\u001b[?2026hhalf-frame")
        transcript.draw(Canvas())
        assertFalse(transcript.text.contains("half-frame"))
        assertEquals(1, presentations)

        monotonicNanos = Duration.ofMillis(201).toNanos()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
        transcript.draw(Canvas())
        transcript.draw(Canvas())
        assertTrue(transcript.text.contains("half-frame"))
        assertEquals(2, presentations)

        view.appendOutput("late render notification")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(64))
        transcript.draw(Canvas())
        assertEquals(2, presentations)
    }

    @Test
    fun idleSynchronizedOutputWaitsForOneDeadlineInsteadOfPollingForFrames() {
        var monotonicNanos = 0L
        var clockReads = 0
        val screen = TerminalScreenModel(40, 12)
        screen.setNanoClock {
            clockReads++
            monotonicNanos
        }
        val view = ModernTerminalView(ApplicationProvider.getApplicationContext())
        screen.append("base\u001b[?2026hnext")
        monotonicNanos = 500_000L
        view.setSessionScreen(screen)
        val main = shadowOf(Looper.getMainLooper())
        val readsAtDeferral = clockReads

        monotonicNanos += Duration.ofMillis(199).toNanos()
        main.idleFor(Duration.ofMillis(199))
        assertEquals(readsAtDeferral, clockReads)
        assertEquals("", view.transcriptView.text.toString())

        monotonicNanos += Duration.ofMillis(1).toNanos()
        main.idleFor(Duration.ofMillis(1))
        assertEquals("basenext", view.transcriptView.text.toString().trimEnd())
        assertEquals(readsAtDeferral + 1, clockReads)
    }

    @Test
    fun guestCloseReleasesAtTheNextOutputTickAndDisarmsTheDeadline() {
        var clockReads = 0
        val screen = TerminalScreenModel(40, 12)
        screen.setNanoClock {
            clockReads++
            0L
        }
        val view = ModernTerminalView(ApplicationProvider.getApplicationContext())
        view.setSessionScreen(screen)
        view.appendSessionOutput("base")
        val transcript = view.transcriptView
        var presentations = 0
        view.setPresentProbe { presentations++ }
        transcript.draw(Canvas())
        val main = shadowOf(Looper.getMainLooper())

        screen.append("\u001b[?2026h-next")
        view.appendOutput("open render notification")
        main.idleFor(Duration.ofMillis(32))
        assertEquals("base", transcript.text.toString().trimEnd())

        screen.append("\u001b[?2026l")
        view.appendOutput("close render notification")
        main.idleFor(Duration.ofMillis(32))
        transcript.draw(Canvas())
        assertEquals("base-next", transcript.text.toString().trimEnd())
        assertEquals(2, presentations)

        val readsAtClose = clockReads
        main.idleFor(Duration.ofMillis(250))
        transcript.draw(Canvas())
        assertEquals(readsAtClose, clockReads)
        assertEquals(2, presentations)
    }

    @Test
    fun closingAndReopeningInOneChunkPresentsOnlyTheCompleteFrame() {
        for (shellIntegration in listOf(false, true)) {
            val screen = TerminalScreenModel(40, 12)
            screen.setNanoClock { 0L }
            val view = ModernTerminalView(ApplicationProvider.getApplicationContext())
            view.setSessionScreen(screen)
            val transcript = view.transcriptView
            if (shellIntegration) view.appendSessionOutput("\u001b]133;A;orchestella=1\u0007\u001b]133;B\u0007")
            view.appendSessionOutput("base")

            view.appendSessionOutput("\u001b[?2026h-frame1\u001b[?2026l\u001b[?2026h-frame2")
            assertEquals("base-frame1", transcript.text.toString().trimEnd())
            view.appendSessionOutput("-done\u001b[?2026l\u001b[?2026h-frame3")
            assertEquals("base-frame1-frame2-done", transcript.text.toString().trimEnd())
            view.appendSessionOutput("\u001b[?2026l")
            assertEquals("base-frame1-frame2-done-frame3", transcript.text.toString().trimEnd())
        }
    }

    @Test
    fun queryingAnExpiredBlockAndReopeningCannotHideTheExpiredFrame() {
        var monotonicNanos = 0L
        val screen = TerminalScreenModel(40, 12)
        screen.setNanoClock { monotonicNanos }
        val view = ModernTerminalView(ApplicationProvider.getApplicationContext())
        view.setSessionScreen(screen)
        view.appendSessionOutput("base")
        view.appendSessionOutput("\u001b[?2026h-expired")
        assertEquals("base", view.transcriptView.text.toString().trimEnd())

        monotonicNanos = Duration.ofMillis(200).toNanos()
        view.appendSessionOutput("\u001b[?2026${'$'}p\u001b[?2026h-next")
        assertEquals("base-expired", view.transcriptView.text.toString().trimEnd())
        view.appendSessionOutput("\u001b[?2026l")
        assertEquals("base-expired-next", view.transcriptView.text.toString().trimEnd())
    }

    @Test
    fun switchingToASessionWithAnOpenBlockDoesNotKeepThePreviousSessionsFrame() {
        val view = ModernTerminalView(ApplicationProvider.getApplicationContext())
        view.setSessionScreen(TerminalScreenModel(40, 12))
        view.appendSessionOutput("old session")
        assertTrue(view.transcriptView.text.contains("old session"))

        val next = TerminalScreenModel(40, 12)
        next.setNanoClock { 0L }
        next.append("\u001b[?2026hnew session")
        view.setSessionScreen(next)
        assertEquals("", view.transcriptView.text.toString())

        view.appendSessionOutput("\u001b[?2026l")
        assertEquals("new session", view.transcriptView.text.toString().trimEnd())
    }

    @Test
    fun rendererSwitchKeepsTheLastAcceptedFrameUntilTheGuestClosesTheBlock() {
        val screen = TerminalScreenModel(40, 12)
        screen.setNanoClock { 0L }
        val view = ModernTerminalView(ApplicationProvider.getApplicationContext())
        view.setSessionScreen(screen)
        view.setCanvasRenderingEnabled(true)
        view.appendSessionOutput("base")
        view.appendSessionOutput("\u001b[?2026h-next")

        view.setCanvasRenderingEnabled(false)
        val transcript = view.getChildAt(0) as TextView
        assertEquals("base", transcript.text.toString().trimEnd())

        view.appendSessionOutput("\u001b[?2026l")
        assertEquals("base-next", transcript.text.toString().trimEnd())
    }
}
