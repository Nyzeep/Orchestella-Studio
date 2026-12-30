package io.github.nyzeep.orchestella

import android.app.Application
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.Uri
import android.os.Looper
import android.provider.DocumentsContract
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.runtime.engineqemu.QemuProcessLauncher
import io.github.nyzeep.orchestella.terminal.PtyMultiplexerProtocol as Frames
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w320dp-h480dp-mdpi")
class TerminalFileExchangeTest {
    @Test fun fileActionFitsANarrowDrawerAndDoesNotLaunchAPickerWithoutAChoice() {
        Robolectric.buildActivity(TerminalActivity::class.java).setup().use { controller ->
            val terminal = controller.get()
            val drawer = terminal.findViewById<FrameLayout>(android.R.id.content).getChildAt(0) as DrawerLayout
            drawer.openDrawer(GravityCompat.END, false)
            drawer.measure(
                View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
            )
            drawer.layout(0, 0, 320, 480)
            val views = ArrayList<View>()
            drawer.getChildAt(1).findViewsWithText(views, "文件", View.FIND_VIEWS_WITH_TEXT)
            val action = views.filterIsInstance<Button>().single { it.text == "文件" }
            val area = Rect()
            assertTrue(action.isFocusable && action.isClickable && action.getGlobalVisibleRect(area))
            assertTrue(area.width() >= 48 && area.height() >= 48)
            assertTrue(action.contentDescription.toString().contains("导入或导出"))
            assertTrue(action.performClick())
            assertFalse(drawer.isDrawerOpen(GravityCompat.END))
            assertNull(shadowOf(terminal).nextStartedActivity)
        }
    }

    @Test fun pickerRequiresLiveRequestMatchingDirectionAndContentUri() = withGuest { model, guest ->
        val content = Uri.parse("content://example.invalid/file")
        model.selected(content, exporting = false)
        assertTrue(model.message().contains("中断"))
        for (uri in listOf(null, Uri.parse("file:///tmp/file"), Uri.parse("content:/missing"))) {
            model.begin(model.target, importing = true)
            (model.step.value as FileStep.Pick).launched = true
            model.selected(uri, exporting = false)
            assertTrue(model.message().contains(if (uri == null) "取消" else "文件选择器"))
        }
        model.begin(model.target, importing = true)
        (model.step.value as FileStep.Pick).launched = true
        model.selected(content, exporting = true)
        assertTrue(model.message().contains("中断"))
        model.begin(model.target, importing = false)
        model.export("../outside")
        assertTrue((model.step.value as FileStep.Name).invalid)
        assertTrue(guest.frames.isEmpty())
    }

    @Test fun stoppedOrSwitchedSessionCannotReceiveAPendingDocument() = withGuest { model, guest ->
        val target = requireNotNull(model.target)
        model.begin(target, importing = true)
        (model.step.value as FileStep.Pick).launched = true
        model.changedInstance()
        assertFalse(target.current())
        model.selected(Uri.parse("content://example.invalid/file"), exporting = false)
        assertTrue(model.message().contains("切换"))
        assertTrue(guest.frames.isEmpty())
    }

    @Test fun cancellingAStalledExchangeClosesOnlyItsOwnPrivatePty() = withGuest { model, guest ->
        model.begin(model.target, importing = false)
        model.export("report.bin")
        shadowOf(Looper.getMainLooper()).idle()
        val id = guest.next(Frames.FRAME_TYPE_CREATE).sessionId()
        guest.receive(Frames.encodeFrame(Frames.FRAME_TYPE_CREATE, id, null))
        val handshake = guest.next(Frames.FRAME_TYPE_DATA)
        assertEquals(id, handshake.sessionId())
        assertTrue(handshake.payloadAsString().contains("stty -echo"))
        assertFalse(handshake.payloadAsString().contains("report.bin"))
        model.cancel()
        assertEquals(id, guest.next(Frames.FRAME_TYPE_CLOSE).sessionId())
        assertTrue(guest.hub.available())
        assertTrue(ExecutionSessionRegistry.getLiveSession(ID).isAlive)
        assertTrue(model.message().contains("中断"))
    }

    @Test fun artifactRechecksGrantAndVolumeBeforeOpeningAndCancelsOnlyThePrivatePort() = withGuest { model, guest ->
        val project = TerminalProjectTarget(requireNotNull(model.target))
        var volume = "a".repeat(64)
        var granted = true
        val activity = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int) =
                if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }
        val links = ProjectLinks(activity) { volume }
        val request = ArtifactRequest(project, links.location(project), "私有/产物.zip", "独立.zip")
        val tree = DocumentsContract.buildTreeDocumentUri("artifact.test", "out")
        val flags = Intent.FLAG_GRANT_PREFIX_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        fun execute(task: ArtifactExport) = runBlocking { checkNotNull(task.start(activity, links, tree, flags)).await() }
        volume = "b".repeat(64)
        assertTrue(execute(ArtifactExport(request)).contains("实例卷"))
        volume = request.location.volume
        granted = false
        assertTrue(execute(ArtifactExport(request)).contains("授权"))
        assertTrue(guest.frames.isEmpty())
        granted = true
        val export = ArtifactExport(request)
        val task = FutureTask { execute(export) }
        Thread(task).start()
        try {
            val id = guest.next(Frames.FRAME_TYPE_CREATE).sessionId()
            guest.receive(Frames.encodeFrame(Frames.FRAME_TYPE_CREATE, id, null))
            val loader = guest.next(Frames.FRAME_TYPE_DATA)
            assertEquals(id, loader.sessionId())
            assertFalse(loader.payloadAsString().contains("私有"))
            export.cancel()
            assertEquals(id, guest.next(Frames.FRAME_TYPE_CLOSE).sessionId())
            assertTrue(task.get(5, TimeUnit.SECONDS).contains("已取消"))
            assertTrue(project.current() && guest.hub.available())
            val receipt = requireNotNull(ArtifactReceipts.status(ID))
            assertEquals(ArtifactPhase.CANCELLED, receipt.phase)
            assertEquals(ArtifactResidue.NONE, receipt.residue)
            assertFalse(receipt.publicFields().toString().contains(".zip"))
            assertNull(ArtifactReceipts.status(ID + "-other"))
        } finally {
            export.leave()
        }
    }

    @Test fun projectsAndUsbUseOnlyTheBoundPrivateChannel() = withGuest { model, guest ->
        val bound = requireNotNull(model.target)
        val project = TerminalProjectTarget(bound)
        assertEquals(ID, project.bindingKey)
        assertEquals("/mnt/exchange", project.basePath)
        assertSame(guest.hub, project.bound.privateHub())
        assertThrows(ProjectProblem::class.java) { project.snapshot("../other") }
        assertThrows(ProjectProblem::class.java) { project.publish("code", mapOf(".env" to byteArrayOf())) }
        assertTrue(guest.frames.isEmpty())
        val port = FutureTask { project.openGuestPort() }
        Thread(port).start()
        val create = guest.next(Frames.FRAME_TYPE_CREATE)
        // The resize accessors return defaults on CREATE. Check the guest's two big-endian ints.
        val grid = ByteBuffer.wrap(create.payload())
        assertEquals(8, grid.remaining())
        assertEquals(132, grid.int)
        assertEquals(32, grid.int)
        guest.receive(Frames.encodeFrame(Frames.FRAME_TYPE_CREATE, create.sessionId(), null))
        port.get(5, TimeUnit.SECONDS).close()
        assertEquals(create.sessionId(), guest.next(Frames.FRAME_TYPE_CLOSE).sessionId())
        assertTrue(project.current())
        val session = ExecutionSessionRegistry.get(ID) as QemuInstanceLauncher.Session
        val replacement = Guest()
        try {
            session.installSecondaryForTest(replacement.hub)
            assertFalse(project.current())
            assertNull(bound.privateHub())
            assertThrows(ProjectProblem::class.java) { project.openGuestPort() }
            assertTrue(replacement.frames.isEmpty())
        } finally {
            replacement.hub.close()
        }
    }

    @Test fun lateCreateAfterInstanceSwitchClosesWithoutSendingAnything() = withGuest { model, guest ->
        val project = TerminalProjectTarget(requireNotNull(model.target))
        val pending = FutureTask { project.snapshot("demo") }
        Thread(pending).start()
        val id = guest.next(Frames.FRAME_TYPE_CREATE).sessionId()
        model.changedInstance()
        model.withTarget(project.bound) { fail("stale menu") }
        assertTrue(model.message().contains("切换"))
        guest.receive(Frames.encodeFrame(Frames.FRAME_TYPE_CREATE, id, null))
        val error = assertThrows(ExecutionException::class.java) { pending.get(5, TimeUnit.SECONDS) }
        assertTrue(error.cause is ProjectProblem)
        assertEquals(id, guest.next(Frames.FRAME_TYPE_CLOSE).sessionId())
        assertTrue(guest.hub.available())
        assertFalse(project.current())
    }

    private fun TerminalFileTransfers.message() = (step.value as FileStep.Notice).detail

    private class Guest {
        val frames = LinkedBlockingQueue<ByteArray>()
        private val inbound = PipedInputStream(16384)
        private val writer = PipedOutputStream(inbound)
        val hub = TerminalPtyHub(inbound, object : ByteArrayOutputStream() {
            override fun flush() {
                frames.offer(toByteArray())
                reset()
            }
        }) { writer.close(); inbound.close() }

        fun receive(bytes: ByteArray) {
            writer.write(bytes)
            writer.flush()
        }

        fun next(type: Byte): Frames.PtyFrame {
            val frame = Frames.decodeFrame(checkNotNull(frames.poll(5, TimeUnit.SECONDS)))
            assertEquals(type, frame.type())
            return frame
        }
    }

    private fun withGuest(check: (TerminalFileTransfers, Guest) -> Unit) {
        val guest = Guest()
        val session = QemuInstanceLauncher.Session("test-control", "test-terminal", null,
            object : QemuProcessLauncher.ProcessHandle {
                override fun waitFor() = 0
                override fun waitFor(timeout: Long, unit: TimeUnit) = true
                override fun destroy() = Unit
                override fun destroyForcibly() = Unit
                override fun isAlive() = false
            }, ID)
        session.installSecondaryForTest(guest.hub)
        val pool = PersistentTerminalSessionPool.getInstance()
        try {
            guest.receive(Frames.encodeFrame(5, "orchestella-pty1", null))
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!guest.hub.available() && System.nanoTime() < until) Thread.sleep(5)
            assertTrue(guest.hub.available())
            // Keep the primary pump out of Android socket code. The private PTY must work
            // even if another user owns the main terminal lock.
            synchronized(session.terminalMonitorForTest()) {
                val owner = pool.register(ID, session)
                val model = TerminalFileTransfers(RuntimeEnvironment.getApplication())
                model.target = TerminalFileTarget(owner, owner)
                check(model, guest)
            }
        } finally {
            guest.hub.close()
            // The fake handle is already dead. Complete the specific owner
            // without asking a real runtime supervisor to stop a test process.
            assertTrue(pool.completeExit(ID, session) {})
            assertNull(pool.getHolder(ID))
        }
    }

    private companion object {
        const val ID = "file-transfer-test"
    }
}
