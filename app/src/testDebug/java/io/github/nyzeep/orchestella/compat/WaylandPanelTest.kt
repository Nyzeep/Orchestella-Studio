package io.github.nyzeep.orchestella.compat

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.IntOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    private class FakeClientHandle(
        private val frameCountOnClose: Int = 3,
        private val reaped: Boolean = true,
    ) : WaylandClientHandle {
        val closeCalls = AtomicInteger(0)
        override fun step(timeoutMs: Int): Int = 0
        override fun movePointer(x: Int, y: Int): Boolean = true
        override fun buttonPointer(x: Int, y: Int, down: Boolean): Boolean = true
        override fun sendKey(evdevCode: Int, down: Boolean): Boolean = true
        override fun closeWithStats(): WaylandCloseStats {
            closeCalls.incrementAndGet()
            return WaylandCloseStats(
                hadSession = true,
                reaped = reaped,
                sessionZeroed = true,
                drained = true,
                exitCode = 0,
                frameCount = frameCountOnClose,
            )
        }
    }

    @Test fun sessionOwnerClosesHandleReturnedAfterCancellationAndIsIdempotent() {
        val owner = WaylandSessionOwner<FakeClientHandle>()
        val started = CountDownLatch(1)
        val allowReturn = CountDownLatch(1)
        val handle = FakeClientHandle(frameCountOnClose = 4)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val startFuture = pool.submit<FakeClientHandle?> {
                owner.start {
                    started.countDown()
                    assertTrue(allowReturn.await(2, TimeUnit.SECONDS))
                    handle
                }
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val closeFuture = pool.submit<WaylandCloseStats?> { owner.closeAwait(2000) }
            Thread.sleep(20)
            allowReturn.countDown()
            assertNull(startFuture.get(2, TimeUnit.SECONDS))
            val closeStats = closeFuture.get(2, TimeUnit.SECONDS)
            assertNotNull(closeStats)
            assertTrue(closeStats!!.reaped)
            assertTrue(closeStats.sessionZeroed)
            assertEquals(1, handle.closeCalls.get())
            assertNull(owner.current())
            // Repeated close must never double-close.
            assertEquals(closeStats, owner.closeAwait())
            assertEquals(1, handle.closeCalls.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun staleHandleCannotCloseNewSession() {
        val oldOwner = WaylandSessionOwner<FakeClientHandle>()
        val newOwner = WaylandSessionOwner<FakeClientHandle>()
        val oldHandle = FakeClientHandle()
        val newHandle = FakeClientHandle()
        assertNotNull(oldOwner.start { oldHandle })
        assertNotNull(newOwner.start { newHandle })
        assertNull(newOwner.close(expectedHandle = oldHandle))
        assertEquals(0, newHandle.closeCalls.get())
        assertTrue(newOwner.current() === newHandle)
        oldOwner.closeAwait()
        assertEquals(1, oldHandle.closeCalls.get())
        assertEquals(0, newHandle.closeCalls.get())
        newOwner.closeAwait()
        assertEquals(1, newHandle.closeCalls.get())
    }

    @Test fun cancelBeforeStartNeverCallsStarter() {
        val owner = WaylandSessionOwner<FakeClientHandle>()
        var called = false
        owner.closeAwait()
        assertNull(owner.start {
            called = true
            FakeClientHandle()
        })
        assertFalse(called)
    }

    @Test fun closeReceiptNeverClaimsLinuxClientRedrewOnFallback() {
        val fallback = WaylandCloseReceipt(
            requestedMode = WaylandMode.LINUX_CLIENT,
            actualMode = WaylandMode.HOST_SAMPLE,
            frameCount = 2,
            exitReason = "start_failed_fallback",
            clientStartFailed = true,
            clientReaped = null,
            sessionZeroed = true,
        )
        assertFalse(fallback.wlClientRedrew)
        assertTrue(fallback.fallbackFromClientFailure)
        assertEquals(1, fallback.terminalExitCode)
        val fallbackText = fallback.formatTerminalLine()
        assertTrue(fallbackText.contains("wlclient 启动失败"))
        assertTrue(fallbackText.contains("wlclient_redrew=false"))
        assertTrue(fallbackText.contains("wlview"))
        assertTrue(fallbackText.contains("frames=2"))
        assertFalse(fallbackText.contains("独立 Linux 进程 (wlclient) · wl_shm · 480 × 300 · 已重绘"))

        val singleFrame = WaylandCloseReceipt(
            requestedMode = WaylandMode.LINUX_CLIENT,
            actualMode = WaylandMode.LINUX_CLIENT,
            frameCount = 1,
            exitReason = "user_back",
            clientReaped = true,
            clientExitCode = 0,
            sessionZeroed = true,
        )
        assertTrue(singleFrame.presented)
        assertFalse(singleFrame.redrew)
        assertEquals(0, singleFrame.terminalExitCode)
        assertTrue(singleFrame.formatTerminalLine().contains("仅首帧（未重绘）"))
        assertTrue(singleFrame.formatTerminalLine().contains("reaped=true"))
        assertTrue(singleFrame.formatTerminalLine().contains("session=0"))

        val redrewOk = singleFrame.copy(frameCount = 5)
        assertTrue(redrewOk.wlClientRedrew)
        assertTrue(redrewOk.formatTerminalLine().contains("已重绘"))
        assertTrue(redrewOk.formatTerminalLine().contains("frames=5"))

        val unreaped = redrewOk.copy(clientReaped = false)
        assertEquals(1, unreaped.terminalExitCode)
        assertTrue(unreaped.formatTerminalLine().contains("reaped=false"))
    }

    @Test fun inputQueueCoalescesConsecutiveMovesAndPreservesOrder() = runBlocking {
        val queue = WaylandInputQueue()
        val received = mutableListOf<WaylandInputEvent>()
        queue.offer(WaylandInputEvent.Button(10, 20, true))
        queue.offer(WaylandInputEvent.Move(15, 25))
        queue.offer(WaylandInputEvent.Move(30, 40))
        queue.offer(WaylandInputEvent.Move(50, 60))
        queue.offer(WaylandInputEvent.Button(50, 60, false))
        queue.offer(WaylandInputEvent.Key(15, true))
        queue.offer(WaylandInputEvent.Key(15, false))
        queue.close()
        queue.drainLoop { received.add(it) }
        assertEquals(
            listOf(
                WaylandInputEvent.Button(10, 20, true),
                WaylandInputEvent.Move(50, 60),
                WaylandInputEvent.Button(50, 60, false),
                WaylandInputEvent.Key(15, true),
                WaylandInputEvent.Key(15, false),
            ),
            received,
        )
    }

    @Test fun waylandPanelDoesNotUseKeyFrameRev() {
        val path = java.io.File("src/debug/java/io/github/nyzeep/orchestella/compat/CompatWayland.kt")
        val source = if (path.isFile) path.readText() else java.io.File(
            "app/src/debug/java/io/github/nyzeep/orchestella/compat/CompatWayland.kt",
        ).readText()
        assertFalse("key(frameRev) destroys focus/pointer nodes every frame", source.contains("key(frameRev)"))
        assertTrue(source.contains("NonCancellable"))
        assertTrue(source.contains("WaylandSessionOwner"))
    }
}
