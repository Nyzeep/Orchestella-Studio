package io.github.nyzeep.orchestella.flutterbridge

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w412dp-h892dp")
class NativeInstallHandoffTest {
    @Test fun retiredFolderPickerCannotBlockARestoredInstaller() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        for (kind in listOf("folder", "archive")) {
            val session = NativeInstallActivity.Session(app)
            session.open("debian", Bundle().apply { putString("picker", kind) })
            try {
                assertEquals(if (kind == "archive") kind else null, session.picker)
                val snapshot = session.controller.installationSnapshot(app)
                assertFalse(snapshot.keys.any { it in setOf("folder", "folderNotice", "shared") })
            } finally {
                session.controller.dispose()
            }
        }
    }

    @Test fun noCacheProjectsRequestedDistroAndRetainsOneControllerForReattachment() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val session = NativeInstallActivity.Session(app)
        session.open("debian", null)
        val controller = session.controller
        try {
            val first = controller.installationSnapshot(app)
            assertEquals("debian", first["distro"])
            assertEquals(0, first["step"])
            assertFalse(first.keys.any { it.contains("password", ignoreCase = true) || it == "wizardSubmissionId" })
            var renders = 0
            controller.onProjectionChanged = { renders++ }
            controller.onIdentityChange("student", "test-host")
            controller.onCustomDiskInput("")
            session.open("ubuntu", null)
            assertSame(controller, session.controller)
            val retained = controller.installationSnapshot(app)
            assertEquals("student", retained["user"])
            assertEquals("test-host", retained["host"])
            assertEquals(true, retained["invalidDisk"])
            assertEquals("", retained["disk"])
            assertTrue(renders >= 2)
        } finally {
            controller.dispose()
        }
    }

    @Test fun cancellationRequiresTheOriginalRequestId() {
        val data = Intent().putExtra(NativeInstallActivity.REQUEST, "install-first")
        val outcome = installResult("install-first", Activity.RESULT_CANCELED, data)
        assertEquals("INSTALL_CANCELLED", outcome.errorCode)
        assertNull(outcome.createdInstanceId)
        assertEquals("INSTALL_RESULT_UNKNOWN", installResult("other", Activity.RESULT_CANCELED, data).errorCode)
    }

    @Test fun hostRecreationDetachesWaiterButRetainsOwnershipUntilCorrelatedResult() {
        val old = InstallHandoff()
        var reply: CreateInstanceResultData? = null
        assertTrue(old.begin("owned") { reply = it.getOrThrow() })
        old.detachChannel()
        assertFalse(reply!!.retryable)
        assertEquals("INSTALL_RESULT_UNKNOWN", reply!!.errorCode)
        assertFalse(old.begin("second") {})
        val restored = InstallHandoff(old.pending)
        assertFalse(restored.begin("second") {})
        val actual = Intent().putExtra(NativeInstallActivity.REQUEST, "owned")
            .putExtra(NativeInstallActivity.INSTANCE, "persisted-id")
        var selected: String? = null
        restored.finish(installResult("unrelated", Activity.RESULT_CANCELED, null)) { selected = it }
        assertEquals("owned", restored.pending)
        restored.finish(installResult("owned", Activity.RESULT_OK, actual)) { selected = it }
        assertEquals("persisted-id", selected)
        assertNull(restored.pending)
        assertTrue(restored.begin("second") {})
    }

    @Test fun successRequiresRequestMatchAndExactCreationReceiptIdentity() {
        val payload = Intent().putExtra(NativeInstallActivity.REQUEST, "req-A")
            .putExtra(NativeInstallActivity.INSTANCE, "actual-instance-B")
        val good = installResult("req-A", Activity.RESULT_OK, payload)
        assertEquals(CommandStatus.COMPLETED, good.status)
        assertEquals("actual-instance-B", good.createdInstanceId)
        for (outcome in listOf(installResult("req-B", Activity.RESULT_OK, payload),
            installResult("req-A", Activity.RESULT_OK, Intent().putExtra(NativeInstallActivity.REQUEST, "req-A")),
            installResult("req-A", Activity.RESULT_CANCELED, null))) {
            assertEquals("INSTALL_RESULT_UNKNOWN", outcome.errorCode)
            assertFalse(outcome.retryable)
            assertNull(outcome.createdInstanceId)
        }
    }
}
