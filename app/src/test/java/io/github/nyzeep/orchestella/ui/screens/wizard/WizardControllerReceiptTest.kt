package io.github.nyzeep.orchestella.ui.screens.wizard

import android.app.ActivityManager
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.InstanceCreationWizardModel.CreationStep
import io.github.nyzeep.orchestella.flutterbridge.installationSnapshot
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowStatFs

/** Exercise the actual Android controller without constructing a second installer UI. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "zh-rCN")
@LooperMode(LooperMode.Mode.PAUSED)
class WizardControllerReceiptTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val prefs get() = context.getSharedPreferences("wizardSubmissionReceipts", Context.MODE_PRIVATE)

    private fun awaitUnknown(controller: WizardController, scenario: String) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (controller.state.value.creation.phase != CreationPhase.KeptRunning && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (controller.state.value.creation.phase != CreationPhase.KeptRunning) Thread.sleep(10)
        }
        assertEquals(scenario, CreationPhase.KeptRunning, controller.state.value.creation.phase)
        val snapshot = controller.installationSnapshot(context)
        assertEquals("KeptRunning", snapshot["phase"])
        assertEquals(true, snapshot["creating"])
        assertEquals(false, snapshot["canCancel"])
        assertFalse(snapshot.keys.any { it in setOf("folder", "folderNotice", "shared", "wizardSubmissionId") })
    }

    @Test fun realControllerRestoresStaleBundleWithoutReplayingDurableSubmission() {
        ShadowStatFs.registerStats(context.filesDir.path, 16_000_000, 16_000_000, 16_000_000)
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply {
            totalMem = 12L shl 30
            availMem = 8L shl 30
            threshold = 512L shl 20
        })
        var created = 0
        val callbacks = WizardController.Callbacks(onCreated = { created++ }, onShowShizukuClient = {})
        val old = WizardController(context, "ubuntu", callbacks)
        val before = try {
            old.onCpuCoresChange(1)
            old.onRamMbChange(2048)
            old.selectDiskPreset(16)
            old.selectMirror(2)
            old.onIdentityChange("student", "test-host")
            old.saveDraft()
        } finally {
            old.dispose()
        }
        assertEquals("false", before["creating"])
        val id = requireNotNull(before["wizardSubmissionId"])
        assertEquals(ClaimResult.Acquired, WizardSubmissionReceipt.reserve(id, AndroidWizardReceipts(context)))
        val restored = WizardController(context, "ubuntu", callbacks, before)
        try {
            awaitUnknown(restored, "pending")
            repeat(5) { restored.startCreation() }
            assertEquals(id, restored.saveDraft()["wizardSubmissionId"])
            assertEquals(16, restored.state.value.storage.diskSizeGb)
            assertEquals(2, restored.state.value.network.selectedMirrorOrdinal)
            assertEquals("student", restored.state.value.startup.username)
            assertTrue(restored.state.value.isCreating)
            assertEquals(0, created)
            restored.leaveUnknown()
            assertFalse(restored.state.value.isCreating)
            assertTrue(prefs.contains(id))
        } finally {
            restored.dispose()
        }
    }

    @Test fun legacyCorruptAndFutureReceiptsNeverReplayOldConfirmation() {
        var callbacks = 0
        val actions = WizardController.Callbacks({ callbacks++ }, {})
        fun open(draft: Map<String, String>?) = WizardController(context, "ubuntu", actions, draft)
        val original = open(null)
        val base = try {
            original.saveDraft() + ("step" to CreationStep.STEP_STARTUP_TASKS.name)
        } finally {
            original.dispose()
        }
        for (kind in listOf("legacy", "bad-id", "future", "wrong-type")) {
            val id = UUID.randomUUID().toString()
            val identified = base + ("wizardSubmissionId" to id)
            val candidate = when (kind) {
                "legacy" -> base - "wizardSubmissionId"
                "bad-id" -> base + ("wizardSubmissionId" to "1-1-1-1-1")
                "future" -> identified.also { assertTrue(prefs.edit().putString(id, "v9-done").commit()) }
                else -> identified.also { assertTrue(prefs.edit().putInt(id, 3).commit()) }
            }
            val actor = open(candidate)
            try {
                awaitUnknown(actor, kind)
                repeat(5) { actor.startCreation() }
                if (kind == "legacy" || kind == "bad-id") assertEquals("", actor.saveDraft()["wizardSubmissionId"])
                assertTrue(actor.state.value.isCreating)
                actor.leaveUnknown()
                assertFalse(actor.state.value.isCreating)
                assertFalse(runBlocking { actor.reserveBeforeDeployment() })
                assertEquals(0, callbacks)
                if (kind == "future") assertEquals("v9-done", prefs.getString(id, null))
                if (kind == "wrong-type") assertEquals(3, prefs.getInt(id, 0))
            } finally {
                actor.dispose()
            }
        }
        val separate = open(null)
        try {
            assertFalse(separate.state.value.isCreating)
            assertTrue(runBlocking { separate.reserveBeforeDeployment() })
        } finally {
            separate.dispose()
        }
    }

    @Test fun receiptReadEditCommitFailureIsContainedOnActualControllerBoundary() = runBlocking {
        val rows = mutableMapOf<String, String>()
        var issue: String? = null
        val store = object : WizardReceiptStore {
            override fun read(id: String): String? {
                if (issue == "read") throw ClassCastException("corrupt")
                return rows[id]
            }
            override fun write(id: String, phase: String): Boolean {
                if (issue == "throw-$phase") throw IllegalStateException("write failed")
                if (issue == "false-$phase") return false
                rows[id] = phase
                return true
            }
        }
        var navigated = 0
        var completedId: String? = null
        fun actor() = WizardController(context, "ubuntu",
            WizardController.Callbacks({ completedId = it; navigated++ }, {}), null, store)
        for (failure in listOf("read", "throw-pending", "false-pending", "throw-safe", "false-safe",
                "throw-complete", "false-complete")) {
            val model = actor()
            try {
                issue = null
                if (failure.endsWith("-safe") || failure.endsWith("-complete")) {
                    assertTrue(model.reserveBeforeDeployment())
                    issue = failure
                    if (failure.endsWith("-safe")) {
                        assertFalse(model.releaseBeforeMutation())
                        assertEquals(CreationPhase.KeptRunning, model.state.value.creation.phase)
                    } else {
                        model.finishKnownDeployment("created-from-test")
                        assertEquals(CreationPhase.Ready, model.state.value.creation.phase)
                        assertTrue(model.state.value.creation.statusLine.orEmpty().contains("未能持久化"))
                    }
                } else {
                    issue = failure
                    assertFalse(model.reserveBeforeDeployment())
                    assertEquals(CreationPhase.KeptRunning, model.state.value.creation.phase)
                }
                issue = null
                repeat(5) { model.startCreation() }
                assertEquals(0, navigated)
                model.leaveUnknown()
                assertFalse(model.state.value.isCreating)
                assertFalse(model.reserveBeforeDeployment())
            } finally {
                model.dispose()
            }
        }
        val independent = actor()
        try {
            assertTrue(independent.reserveBeforeDeployment())
            assertTrue(independent.releaseBeforeMutation())
            assertTrue(independent.reserveBeforeDeployment())
            independent.finishKnownDeployment("independent-from-test")
            assertEquals("independent-from-test", completedId)
            assertEquals(1, navigated)
        } finally {
            independent.dispose()
        }
    }
}
