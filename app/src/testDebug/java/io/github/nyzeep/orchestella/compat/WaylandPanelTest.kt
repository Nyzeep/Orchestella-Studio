package io.github.nyzeep.orchestella.compat

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.IntOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
        private val exitCode: Int? = 0,
        private val forcedKill: Boolean = false,
        private val exitedBeforeReap: Boolean = false,
        private val sessionZeroed: Boolean = true,
        private val drained: Boolean = true,
        val generation: Long = 0L,
        private val onCloseCallback: (() -> Unit)? = null,
    ) : WaylandClientHandle {
        val closeCalls = AtomicInteger(0)
        val inputCalls = AtomicInteger(0)
        override fun step(timeoutMs: Int): Int = if (closeCalls.get() == 0) 1 else -1
        override fun movePointer(x: Int, y: Int): Boolean {
            if (closeCalls.get() > 0) return false
            inputCalls.incrementAndGet()
            return true
        }
        override fun buttonPointer(x: Int, y: Int, down: Boolean): Boolean {
            if (closeCalls.get() > 0) return false
            inputCalls.incrementAndGet()
            return true
        }
        override fun sendKey(evdevCode: Int, down: Boolean): Boolean {
            if (closeCalls.get() > 0) return false
            inputCalls.incrementAndGet()
            return true
        }
        override fun closeWithStats(): WaylandCloseStats {
            closeCalls.incrementAndGet()
            onCloseCallback?.invoke()
            return WaylandCloseStats(
                hadSession = true,
                reaped = reaped,
                sessionZeroed = sessionZeroed,
                drained = drained,
                exitCode = exitCode,
                frameCount = frameCountOnClose,
                forcedKill = forcedKill,
                exitedBeforeReap = exitedBeforeReap,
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

    @Test fun duplicateStartsAndConcurrentClosersCannotStealTheTokenOwnersReceipt() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val invalidations = AtomicInteger()
        val owner = WaylandSessionOwner<FakeClientHandle>(1L) { invalidations.incrementAndGet(); null }
        val client = FakeClientHandle(exitCode = 7, onCloseCallback = {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
        })
        val pool = Executors.newSingleThreadExecutor()
        try {
            assertEquals(client, owner.start { client })
            assertNull(owner.start { error("duplicate launch") })
            assertEquals(client, owner.current())
            val first = pool.submit<WaylandCloseStats?> { owner.closeAwait() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(owner.closeAwaitResult(0).second)
            assertEquals(0, invalidations.get())
            release.countDown()
            assertEquals(7, first.get(2, TimeUnit.SECONDS)?.exitCode)
            assertEquals(7, owner.closeAwait()?.exitCode)
            assertEquals(1, client.closeCalls.get())
        } finally {
            release.countDown()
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
            closeReason = WaylandCloseReason.START_FAILED_FALLBACK,
            firstError = WaylandCloseReason.CLIENT_START_FAILED,
            userTrigger = WaylandCloseReason.USER_BACK,
            clientStartFailed = true,
            clientReaped = null,
            sessionZeroed = true,
        )
        assertFalse(fallback.wlClientRedrew)
        assertTrue(fallback.fallbackFromClientFailure)
        assertEquals(1, fallback.terminalExitCode)
        assertEquals("start_failed_fallback", fallback.exitReason)
        val fallbackText = fallback.formatTerminalLine()
        assertTrue(fallbackText.contains("wlclient 启动失败"))
        assertTrue(fallbackText.contains("wlclient_redrew=false"))
        assertTrue(fallbackText.contains("wlview"))
        assertTrue(fallbackText.contains("frames=2"))
        assertTrue(fallbackText.contains("reason=start_failed_fallback"))
        assertTrue(fallbackText.contains("first_error=client_start_failed"))
        assertFalse(fallbackText.contains("独立 Linux 进程 (wlclient) · wl_shm · 480 × 300 · 已重绘"))

        val singleFrame = WaylandCloseReceipt(
            requestedMode = WaylandMode.LINUX_CLIENT,
            actualMode = WaylandMode.LINUX_CLIENT,
            frameCount = 1,
            closeReason = WaylandCloseReason.USER_BACK,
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

    @Test fun reverseOrderCompletionNeverEvictsNewerSessionAndClosesStaleHandle() {
        val clock = AtomicLong(0L)
        val nativeFloor = AtomicLong(0L)
        val nativeActive = AtomicLong(0L)
        val coordinator = WaylandSessionCoordinator<FakeClientHandle>(
            nextGeneration = clock::incrementAndGet,
            onInvalidate = { gen ->
                nativeFloor.accumulateAndGet(gen, ::maxOf)
                if (nativeActive.get() <= gen) nativeActive.set(0L)
                null
            },
        )
        val genA = coordinator.allocateAttempt()
        val genB = coordinator.allocateAttempt()
        assertEquals(1L, genA)
        assertEquals(2L, genB)

        // Start A first using a dedicated coordinator/clock pair where A actually entered
        // starter before B was allocated, simulating real in-flight reverse-order completion.
        val clock2 = AtomicLong(0L)
        val coord2 = WaylandSessionCoordinator<FakeClientHandle>(
            nextGeneration = clock2::incrementAndGet,
        )
        val handleA = FakeClientHandle(generation = 1L)
        val handleB = FakeClientHandle(generation = 2L)
        val aEntered = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val gA = coord2.allocateAttempt()
            val futA = pool.submit<FakeClientHandle?> {
                coord2.start(gA) {
                    aEntered.countDown()
                    assertTrue(releaseA.await(2, TimeUnit.SECONDS))
                    handleA
                }
            }
            assertTrue(aEntered.await(2, TimeUnit.SECONDS))
            // Allocate & complete B BEFORE A returns.
            val gB = coord2.allocateAttempt()
            val startedB = coord2.start(gB) { handleB }
            assertTrue(startedB === handleB)
            assertEquals(gB, coord2.activeGeneration())
            assertTrue(coord2.current(gB) === handleB)

            // Now let stale A finish late.
            releaseA.countDown()
            assertNull(futA.get(2, TimeUnit.SECONDS))
            assertEquals(1, handleA.closeCalls.get())
            // B must be completely untouched and interactive.
            assertEquals(0, handleB.closeCalls.get())
            assertTrue(coord2.current(gB) === handleB)
            assertTrue(handleB.movePointer(120, 90))
            assertTrue(handleB.sendKey(15, true))
            assertEquals(1, handleB.step(16))
            assertEquals(2, handleB.inputCalls.get())

            // Closing stale genA again must not touch genB.
            coord2.closeGeneration(gA)
            assertEquals(0, handleB.closeCalls.get())
            assertTrue(coord2.current(gB) === handleB)

            // Closing genB reaps handleB once.
            val (statsB, timedOutB) = coord2.closeGeneration(gB)
            assertFalse(timedOutB)
            assertNotNull(statsB)
            assertEquals(1, handleB.closeCalls.get())
            assertNull(coord2.current())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun consecutiveRetriesOutOfOrderLeaveOnlyNewestGenerationAlive() {
        val clock = AtomicLong(0L)
        val coord = WaylandSessionCoordinator<FakeClientHandle>(clock::incrementAndGet)
        val handles = (1..4).map { FakeClientHandle(generation = it.toLong()) }
        val entered = (1..4).map { CountDownLatch(1) }
        val release = (1..4).map { CountDownLatch(1) }
        val pool = Executors.newFixedThreadPool(4)
        try {
            val gens = (0 until 4).map { idx ->
                val g = coord.allocateAttempt()
                val fut = pool.submit<FakeClientHandle?> {
                    coord.start(g) {
                        entered[idx].countDown()
                        assertTrue(release[idx].await(2, TimeUnit.SECONDS))
                        handles[idx]
                    }
                }
                assertTrue(entered[idx].await(2, TimeUnit.SECONDS))
                g to fut
            }
            // Complete in out-of-order sequence: 4 -> 2 -> 1 -> 3.
            release[3].countDown()
            assertTrue(gens[3].second.get(2, TimeUnit.SECONDS) === handles[3])
            for (idx in listOf(1, 0, 2)) {
                release[idx].countDown()
                assertNull(gens[idx].second.get(2, TimeUnit.SECONDS))
                assertEquals("stale gen ${idx + 1} must be closed once", 1, handles[idx].closeCalls.get())
            }
            assertEquals(0, handles[3].closeCalls.get())
            assertTrue(coord.current(gens[3].first) === handles[3])
            assertTrue(handles[3].sendKey(57, true))
            val (stats, timedOut) = coord.closeAll()
            assertFalse(timedOut)
            assertTrue(stats?.reaped == true)
            assertEquals(1, handles[3].closeCalls.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun retryReceiptUsesOnlyTheLatestClientEvenIfPreviousExitWasDifferent() {
        for ((oldCode, newCode) in listOf(0 to 7, 7 to 0)) {
            val coordinator = WaylandSessionCoordinator<FakeClientHandle>(AtomicLong()::incrementAndGet)
            val tracker = WaylandCloseTracker(WaylandMode.LINUX_CLIENT)
            val previous = coordinator.allocateAttempt()
            tracker.beginGeneration(WaylandMode.LINUX_CLIENT, previous)
            coordinator.start(previous) { FakeClientHandle(exitCode = oldCode) }
            val (oldStats, _) = coordinator.closeGeneration(previous)
            tracker.recordClientClose(oldStats, timedOut = false, owner = previous)

            val current = coordinator.allocateAttempt()
            tracker.beginGeneration(WaylandMode.LINUX_CLIENT, current)
            coordinator.start(current) { FakeClientHandle(exitCode = newCode) }
            val (stats, timedOut) = coordinator.closeAll()
            val receipt = tracker.resolveReceipt(
                3, WaylandCloseReason.USER_BACK, stats, sessionZeroed = true, timedOut = timedOut,
            )
            assertEquals(current, receipt.generation)
            assertEquals(newCode, receipt.clientExitCode)
            assertEquals(if (newCode == 0) 0 else 1, receipt.terminalExitCode)
        }
    }

    @Test fun aFreshFailedStartDoesNotBorrowThePreviousChildExit() {
        val coordinator = WaylandSessionCoordinator<FakeClientHandle>(AtomicLong()::incrementAndGet)
        val previous = coordinator.allocateAttempt()
        coordinator.start(previous) { FakeClientHandle(exitCode = 0) }
        coordinator.closeGeneration(previous)
        val retry = coordinator.allocateAttempt()
        assertNull(coordinator.start(retry) { null })
        coordinator.allocateAttempt(WaylandMode.HOST_SAMPLE)
        val (stats, timedOut) = coordinator.closeAll()
        assertFalse(timedOut)
        assertNull(stats?.exitCode)
    }

    @Test fun aValidHostSwitchRetainsOnlyTheImmediatelyPrecedingClient() {
        val coordinator = WaylandSessionCoordinator<FakeClientHandle>(AtomicLong()::incrementAndGet)
        val previous = coordinator.allocateAttempt()
        coordinator.start(previous) { FakeClientHandle(exitCode = 7) }
        coordinator.closeGeneration(previous)
        val retry = coordinator.allocateAttempt()
        coordinator.start(retry) { FakeClientHandle(exitCode = 0) }
        coordinator.allocateAttempt(WaylandMode.HOST_SAMPLE)
        val (stats, timedOut) = coordinator.closeAll()
        assertFalse(timedOut)
        assertEquals(0, stats?.exitCode)
    }

    @Test fun earlyExitAndUnobservedExitAreNotSuccessfulReturns() {
        val clean = WaylandCloseStats(true, true, true, true, 0, 3)
        for (stats in listOf(clean.copy(exitedBeforeReap = true), clean.copy(exitCode = null), null)) {
            val tracker = WaylandCloseTracker(WaylandMode.LINUX_CLIENT)
            tracker.beginGeneration(WaylandMode.LINUX_CLIENT, 1L)
            val receipt = tracker.resolveReceipt(3, WaylandCloseReason.USER_BACK, stats, sessionZeroed = true)
            assertEquals(1, receipt.terminalExitCode)
            assertFalse(receipt.wlClientRedrew)
            assertTrue(receipt.closeReason.isFailure)
        }
    }

    @Test fun lateClientErrorAfterRetryAndHostSwitchCannotPoisonTheNewerReceipt() {
        val tracker = WaylandCloseTracker(WaylandMode.LINUX_CLIENT)
        tracker.beginGeneration(WaylandMode.LINUX_CLIENT, 1)
        tracker.beginGeneration(WaylandMode.LINUX_CLIENT, 2)
        tracker.beginGeneration(WaylandMode.HOST_SAMPLE, 3)
        val clean = WaylandCloseStats(true, true, true, true, 0, 3)
        tracker.recordClientClose(clean, timedOut = false, owner = 2)
        tracker.recordClientClose(clean.copy(exitCode = 7), timedOut = true, owner = 1)
        val receipt = tracker.resolveReceipt(1, WaylandCloseReason.USER_BACK, null, true)
        assertEquals(0, receipt.terminalExitCode)
        assertEquals(WaylandCloseReason.MODE_SWITCHED, receipt.closeReason)
        assertTrue(receipt.formatTerminalLine().contains("gen=3 · child_gen=2 · rc=0"))
    }

    @Test fun nativeStepFailureSurvivesBackEvenIfUiDidNotConsumeTheFinalStep() {
        for ((flag, expected) in listOf(
            64 to WaylandCloseReason.PROTOCOL_ERROR, 128 to WaylandCloseReason.CLIENT_UNEXPECTED_EXIT,
        )) {
            val tracker = WaylandCloseTracker(WaylandMode.LINUX_CLIENT)
            tracker.beginGeneration(WaylandMode.LINUX_CLIENT, 1)
            val stats = WaylandCloseStats.fromNative(intArrayOf(15 or flag, 0, 3))
            val receipt = tracker.resolveReceipt(3, WaylandCloseReason.USER_BACK, stats, true)
            assertEquals(expected, receipt.firstError)
            assertEquals(1, receipt.terminalExitCode)
            assertTrue(receipt.formatTerminalLine().contains("rc=1"))
        }
    }

    @Test fun rotationAndExitRecreateRacesNeverCloseNewGeneration() {
        // Shared monotonic clock + simulated native generation floor/active slot.
        val processClock = AtomicLong(0L)
        val nativeLock = Any()
        var nativeFloor = 0L
        var nativeActiveGen = 0L
        var nativeActiveHandle: FakeClientHandle? = null

        fun nativeInvalidate(gen: Long): WaylandCloseStats {
            val toClose: FakeClientHandle?
            val zeroed: Boolean
            synchronized(nativeLock) {
                if (gen > nativeFloor) nativeFloor = gen
                if (nativeActiveHandle != null && nativeActiveGen <= gen) {
                    toClose = nativeActiveHandle
                    nativeActiveHandle = null
                    nativeActiveGen = 0L
                } else {
                    toClose = null
                }
                zeroed = (nativeActiveHandle == null)
            }
            return toClose?.closeWithStats() ?: WaylandCloseStats(
                hadSession = false, reaped = false, sessionZeroed = zeroed,
                drained = false, exitCode = null, frameCount = 0,
            )
        }

        fun nativePublish(gen: Long, h: FakeClientHandle): FakeClientHandle? {
            synchronized(nativeLock) {
                if (gen <= nativeFloor) {
                    h.closeWithStats()
                    return null
                }
                nativeActiveHandle?.closeWithStats()
                nativeFloor = gen
                nativeActiveGen = gen
                nativeActiveHandle = h
                return h
            }
        }

        val oldPanel = WaylandSessionCoordinator<FakeClientHandle>(processClock::incrementAndGet, ::nativeInvalidate)
        val newPanel = WaylandSessionCoordinator<FakeClientHandle>(processClock::incrementAndGet, ::nativeInvalidate)
        val oldEntered = CountDownLatch(1)
        val oldRelease = CountDownLatch(1)
        val hOld = FakeClientHandle(generation = 1L) {
            synchronized(nativeLock) {
                if (nativeActiveGen == 1L) {
                    nativeActiveHandle = null
                    nativeActiveGen = 0L
                }
            }
        }
        val hNew = FakeClientHandle(generation = 2L) {
            synchronized(nativeLock) {
                if (nativeActiveGen == 2L) {
                    nativeActiveHandle = null
                    nativeActiveGen = 0L
                }
            }
        }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val gOld = oldPanel.allocateAttempt()
            val oldStart = pool.submit<FakeClientHandle?> {
                oldPanel.start(gOld) { gen ->
                    oldEntered.countDown()
                    assertTrue(oldRelease.await(2, TimeUnit.SECONDS))
                    nativePublish(gen, hOld)
                }
            }
            assertTrue(oldEntered.await(2, TimeUnit.SECONDS))

            // Simulate rotation / rapid exit + re-open: newPanel starts gen2 while oldPanel disposes gen1.
            val gNew = newPanel.allocateAttempt()
            val startedNew = newPanel.start(gNew) { gen -> nativePublish(gen, hNew) }
            assertTrue(startedNew === hNew)
            assertEquals(gNew, synchronized(nativeLock) { nativeActiveGen })

            val oldDispose = pool.submit { oldPanel.closeAll(2000) }
            oldRelease.countDown()
            assertNull(oldStart.get(2, TimeUnit.SECONDS))
            oldDispose.get(2, TimeUnit.SECONDS)

            // Old session closed once; new session completely intact and interactive.
            assertEquals(1, hOld.closeCalls.get())
            assertEquals(0, hNew.closeCalls.get())
            assertEquals(gNew, synchronized(nativeLock) { nativeActiveGen })
            assertTrue(newPanel.current(gNew) === hNew)
            assertTrue(hNew.movePointer(200, 120))

            newPanel.closeAll(2000)
            assertEquals(1, hNew.closeCalls.get())
            assertEquals(0L, synchronized(nativeLock) { nativeActiveGen })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun protocolErrorAfterFirstFrameThenBackPreservesProtocolErrorAndNonZeroExit() {
        val tracker = WaylandCloseTracker(WaylandMode.LINUX_CLIENT)
        tracker.beginGeneration(WaylandMode.LINUX_CLIENT, 7L)
        tracker.recordError(WaylandCloseReason.PROTOCOL_ERROR)
        val cleanClose = WaylandCloseStats(
            hadSession = true, reaped = true, sessionZeroed = true,
            drained = true, exitCode = 0, frameCount = 3,
        )
        tracker.recordClientClose(cleanClose, timedOut = false)
        val receipt = tracker.resolveReceipt(
            frameCount = 3,
            trigger = WaylandCloseReason.USER_BACK,
            closeStats = cleanClose,
            sessionZeroed = true,
        )
        assertEquals(WaylandCloseReason.PROTOCOL_ERROR, receipt.closeReason)
        assertEquals(WaylandCloseReason.PROTOCOL_ERROR, receipt.firstError)
        assertEquals(WaylandCloseReason.USER_BACK, receipt.userTrigger)
        assertEquals(1, receipt.terminalExitCode)
        assertFalse(receipt.wlClientRedrew)
        val line = receipt.formatTerminalLine()
        assertTrue(line.contains("协议异常"))
        assertTrue(line.contains("reason=protocol_error"))
        assertTrue(line.contains("first_error=protocol_error"))
        assertTrue(line.contains("trigger=user_back"))
        assertTrue(line.contains("reaped=true"))
        assertTrue(line.contains("session=0"))
    }

    @Test fun childNonZeroExitWhenCleanlyReapedReportsFailureAndNonZeroExit() {
        for (code in listOf(1, 2, 139)) {
            val tracker = WaylandCloseTracker(WaylandMode.LINUX_CLIENT)
            tracker.beginGeneration(WaylandMode.LINUX_CLIENT, 9L)
            val stats = WaylandCloseStats(
                hadSession = true, reaped = true, sessionZeroed = true,
                drained = true, exitCode = code, frameCount = 2,
                forcedKill = false, exitedBeforeReap = true,
            )
            tracker.recordClientClose(stats, timedOut = false)
            val receipt = tracker.resolveReceipt(
                frameCount = 2,
                trigger = WaylandCloseReason.USER_BACK,
                closeStats = stats,
                sessionZeroed = true,
            )
            assertEquals("exit $code must map to CLIENT_UNEXPECTED_EXIT",
                WaylandCloseReason.CLIENT_UNEXPECTED_EXIT, receipt.closeReason)
            assertEquals(WaylandCloseReason.CLIENT_UNEXPECTED_EXIT, receipt.firstError)
            assertEquals(code, receipt.clientExitCode)
            assertEquals(1, receipt.terminalExitCode)
            assertFalse(receipt.wlClientRedrew)
            val line = receipt.formatTerminalLine()
            assertTrue(line, line.contains("子进程异常退出"))
            assertTrue(line, line.contains("reason=client_unexpected_exit"))
            assertTrue(line, line.contains("child_exit=$code"))
            assertTrue(line, line.contains("reaped=true"))
            assertTrue(line, line.contains("session=0"))
        }
    }

    @Test fun reapTimeoutForcedKillAndTwoErrorLatchPreserveFirstErrorHonestly() {
        // Forced SIGKILL escalation after SIGTERM timeout.
        val forced = WaylandCloseTracker(WaylandMode.LINUX_CLIENT)
        forced.beginGeneration(WaylandMode.LINUX_CLIENT, 10L)
        val killStats = WaylandCloseStats(
            hadSession = true, reaped = true, sessionZeroed = true,
            drained = true, exitCode = 137, frameCount = 4, forcedKill = true,
        )
        val forcedReceipt = forced.resolveReceipt(
            frameCount = 4,
            trigger = WaylandCloseReason.USER_BACK,
            closeStats = killStats,
            sessionZeroed = true,
        )
        assertEquals(WaylandCloseReason.REAP_TIMEOUT, forcedReceipt.closeReason)
        assertEquals(1, forcedReceipt.terminalExitCode)
        assertTrue(forcedReceipt.formatTerminalLine().contains("forced_kill=true"))
        assertTrue(forcedReceipt.formatTerminalLine().contains("reason=reap_timeout"))

        // Close await timeout.
        val timedOutTracker = WaylandCloseTracker(WaylandMode.LINUX_CLIENT)
        timedOutTracker.beginGeneration(WaylandMode.LINUX_CLIENT, 11L)
        val timedOutReceipt = timedOutTracker.resolveReceipt(
            frameCount = 2,
            trigger = WaylandCloseReason.USER_ESC,
            closeStats = null,
            sessionZeroed = false,
            timedOut = true,
        )
        assertEquals(WaylandCloseReason.REAP_TIMEOUT, timedOutReceipt.closeReason)
        assertEquals(1, timedOutReceipt.terminalExitCode)
        assertTrue(timedOutReceipt.formatTerminalLine().contains("session=active"))

        // Two-error latch: protocol_error happened first, then reap also failed.
        // First error MUST remain protocol_error while reaped=false is still reported.
        val twoErrors = WaylandCloseTracker(WaylandMode.LINUX_CLIENT)
        twoErrors.beginGeneration(WaylandMode.LINUX_CLIENT, 12L)
        twoErrors.recordError(WaylandCloseReason.PROTOCOL_ERROR)
        val badReap = WaylandCloseStats(
            hadSession = true, reaped = false, sessionZeroed = false,
            drained = false, exitCode = null, frameCount = 3, forcedKill = true,
        )
        val twoReceipt = twoErrors.resolveReceipt(
            frameCount = 3,
            trigger = WaylandCloseReason.USER_BACK,
            closeStats = badReap,
            sessionZeroed = false,
            timedOut = true,
        )
        assertEquals(WaylandCloseReason.PROTOCOL_ERROR, twoReceipt.firstError)
        assertEquals(WaylandCloseReason.PROTOCOL_ERROR, twoReceipt.closeReason)
        assertEquals(false, twoReceipt.clientReaped)
        assertFalse(twoReceipt.sessionZeroed)
        assertEquals(1, twoReceipt.terminalExitCode)
    }

    @Test fun fallbackAfterStartFailureIsDistinguishedFromCleanModeSwitchAndRetryRecovery() {
        // 1. Start failed -> switch to wlview -> Back (including across simulated rotation).
        val failFallback = WaylandCloseTracker(WaylandMode.LINUX_CLIENT)
        failFallback.beginGeneration(WaylandMode.LINUX_CLIENT, 1L)
        failFallback.recordError(WaylandCloseReason.CLIENT_START_FAILED)
        failFallback.beginGeneration(WaylandMode.HOST_SAMPLE, 2L)
        val rotated = WaylandCloseTracker(WaylandMode.LINUX_CLIENT).apply {
            restoreSavedFailure(failFallback.clientStartFailed, failFallback.firstError?.wire)
            beginGeneration(WaylandMode.HOST_SAMPLE, 3L)
        }
        val fbReceipt = rotated.resolveReceipt(
            frameCount = 2,
            trigger = WaylandCloseReason.USER_BACK,
            closeStats = null,
            sessionZeroed = true,
        )
        assertEquals(WaylandCloseReason.START_FAILED_FALLBACK, fbReceipt.closeReason)
        assertEquals(WaylandCloseReason.CLIENT_START_FAILED, fbReceipt.firstError)
        assertTrue(fbReceipt.fallbackFromClientFailure)
        assertFalse(fbReceipt.wlClientRedrew)
        assertEquals(1, fbReceipt.terminalExitCode)

        // 2. Healthy wlclient -> clean switch to wlview -> Back -> exitCode 0 & reason=mode_switched.
        val cleanSwitch = WaylandCloseTracker(WaylandMode.LINUX_CLIENT)
        cleanSwitch.beginGeneration(WaylandMode.LINUX_CLIENT, 4L)
        val okStats = WaylandCloseStats(
            hadSession = true, reaped = true, sessionZeroed = true,
            drained = true, exitCode = 0, frameCount = 2,
        )
        cleanSwitch.recordClientClose(okStats, timedOut = false)
        cleanSwitch.beginGeneration(WaylandMode.HOST_SAMPLE, 5L)
        val switchReceipt = cleanSwitch.resolveReceipt(
            frameCount = 1,
            trigger = WaylandCloseReason.USER_BACK,
            closeStats = okStats,
            sessionZeroed = true,
        )
        assertEquals(WaylandCloseReason.MODE_SWITCHED, switchReceipt.closeReason)
        assertNull(switchReceipt.firstError)
        assertEquals(WaylandCloseReason.USER_BACK, switchReceipt.userTrigger)
        assertEquals(0, switchReceipt.terminalExitCode)
        assertTrue(switchReceipt.formatTerminalLine().contains("已从 wlclient 切至 宿主内私有示例 (wlview)"))
        assertTrue(switchReceipt.formatTerminalLine().contains("reason=mode_switched"))

        // 3. Start failed -> Retry LINUX_CLIENT (new generation) -> succeeds & Esc -> exitCode 0.
        val retryOk = WaylandCloseTracker(WaylandMode.LINUX_CLIENT)
        retryOk.beginGeneration(WaylandMode.LINUX_CLIENT, 6L)
        retryOk.recordError(WaylandCloseReason.CLIENT_START_FAILED)
        retryOk.beginGeneration(WaylandMode.LINUX_CLIENT, 7L)
        val retryStats = WaylandCloseStats(
            hadSession = true, reaped = true, sessionZeroed = true,
            drained = true, exitCode = 0, frameCount = 5,
        )
        val retryReceipt = retryOk.resolveReceipt(
            frameCount = 5,
            trigger = WaylandCloseReason.USER_ESC,
            closeStats = retryStats,
            sessionZeroed = true,
        )
        assertEquals(WaylandCloseReason.USER_ESC, retryReceipt.closeReason)
        assertNull(retryReceipt.firstError)
        assertTrue(retryReceipt.wlClientRedrew)
        assertEquals(0, retryReceipt.terminalExitCode)
    }

    @Test fun closeStatsFromNativeDecodesForcedKillAndExitedBeforeReapFlags() {
        val flags = WaylandCloseStats.FLAG_HAD_SESSION or
            WaylandCloseStats.FLAG_REAPED or
            WaylandCloseStats.FLAG_SESSION_ZEROED or
            WaylandCloseStats.FLAG_DRAINED or
            WaylandCloseStats.FLAG_FORCED_KILL or
            WaylandCloseStats.FLAG_EXITED_BEFORE_REAP
        val stats = WaylandCloseStats.fromNative(intArrayOf(flags, 137, 4))
        assertTrue(stats.hadSession)
        assertTrue(stats.reaped)
        assertTrue(stats.sessionZeroed)
        assertTrue(stats.drained)
        assertTrue(stats.forcedKill)
        assertTrue(stats.exitedBeforeReap)
        assertEquals(137, stats.exitCode)
        assertEquals(4, stats.frameCount)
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
