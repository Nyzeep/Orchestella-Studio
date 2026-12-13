package io.github.nyzeep.orchestella.ui.screens.wizard

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w320dp-h800dp-mdpi")
class WizardDecisionLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun show(controller: WizardScreenModel, scale: Float = 1f) {
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                    WizardScreen(controller, onExit = {})
                }
            }
        }
    }

    @Test fun longCopyAndActionsReflowAt320dpAndDoubleType() {
        val message = "缺少本地种子，请先确认网络。".repeat(6) + " Verify the selected distribution image and package mirror.".repeat(4)
        val state = WizardPreviewStates.network.copy(
            availability = DecisionAvailability(AvailabilityTier.Missing, message),
            network = WizardPreviewStates.network.network.copy(testResult = NetworkTestResult.Failed),
        )
        var retries = 0
        val model = object : WizardScreenModel by WizardScreenModelStub(state) {
            override fun testNetworkConnectivity() { retries++ }
        }
        show(model, 2f)
        compose.onNodeWithTag("wizard:summary-pane").assertDoesNotExist()
        val bounds = compose.onNodeWithText(message).performScrollTo().getUnclippedBoundsInRoot()
        assertTrue(bounds.left >= 0.dp && bounds.right <= 320.dp)
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText(message).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val layout = layouts.single()
        assertEquals("actual viewport", 320f, compose.onRoot().getUnclippedBoundsInRoot().right.value, 1f)
        assertEquals("actual type scale", 2f, layout.layoutInput.density.fontScale, 0.01f)
        assertTrue("must wrap at 320dp/200%: ${layout.lineCount} lines", layout.lineCount > 1)
        assertFalse(layout.hasVisualOverflow)
        assertEquals(message.length, layout.getLineEnd(layout.lineCount - 1))
        assertTrue("wrapped text bounds $bounds", bounds.bottom - bounds.top > 48.dp)
        compose.onNodeWithText("联网后重试").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, retries)
        compose.onNodeWithTag("wizard:next").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "zh-rCN-w920dp-h700dp-mdpi")
    fun widePaneHasScrollableSummaryAndSameMainControls() {
        show(WizardScreenModelStub(WizardPreviewStates.hardware))
        compose.onNodeWithTag("wizard:summary-pane").assertIsDisplayed()
        compose.onNodeWithTag("wizard:cpu-slider").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("wizard:next").assertIsDisplayed()
    }

    @Test fun savedCompositionRestoresOnlyTheFocusedIdentityEditor() {
        val callbacks = WizardController.Callbacks({}, {})
        val context = compose.activity
        org.robolectric.shadows.ShadowStatFs.registerStats(context.filesDir.path, 16_000_000, 16_000_000, 16_000_000)
        val am = context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        org.robolectric.Shadows.shadowOf(am).setMemoryInfo(android.app.ActivityManager.MemoryInfo().apply {
            totalMem = 12L shl 30; availMem = 8L shl 30; threshold = 512L shl 20
        })
        val actor = compose.runOnIdle { WizardController(context, "ubuntu", callbacks).also { wizard ->
            repeat(3) { wizard.goNext() }
            assertEquals(WizardDecisionFlow.steps.last(), wizard.state.value.step)
        } }
        try {
            val restoration = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
            restoration.setContent {
                Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) { WizardScreen(actor, onExit = {}) }
            }
            compose.onNodeWithTag("wizard:step-heading").assertIsFocused()
            compose.onNodeWithTag("wizard:hostname-input").performScrollTo().performClick().performTextReplacement("focus-host")
            compose.onNodeWithTag("wizard:hostname-input").assertIsFocused()
            restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithTag("wizard:hostname-input").assertIsFocused()
            compose.onNodeWithTag("wizard:username-input").assertIsNotFocused()
            assertEquals("focus-host", actor.state.value.startup.hostname)
        } finally { compose.runOnIdle { actor.dispose() } }
    }

    @Test fun denialHasARealReselectActionAndKeepsTheOldPath() {
        val state = WizardPreviewStates.network.copy(
            sharedDirNotice = "目录授权未保存。可重新授权，或不使用共享目录。",
            storage = WizardPreviewStates.network.storage.copy(sharedDirPath = "old-folder"),
        )
        var picks = 0
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) {
                androidx.compose.foundation.layout.Column { NetworkStepContent(state, WizardScreenModelStub(state)) { picks++ } }
            }
        }
        compose.onNodeWithText("old-folder", substring = true).assertExists()
        compose.onNodeWithText("目录授权未保存", substring = true).assertExists()
        compose.onNodeWithText(compose.activity.getString(io.github.nyzeep.orchestella.R.string.wizard_select_shared_folder))
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        assertEquals(1, picks)
    }

    @Test fun stickyStopWorksThroughPrecommitButNotWhileStoppingOrWriting() {
        val initial = WizardPreviewStates.creating.copy(creation = WizardPreviewStates.creating.creation.copy(
            phase = CreationPhase.CheckingInput, progressPercent = null))
        val snapshot = mutableStateOf(initial)
        var cancellations = 0
        val model = object : WizardScreenModel by WizardScreenModelStub(initial) {
            override val state get() = snapshot
            override fun cancelPreparation() { cancellations++ }
        }
        show(model, scale = 2f)
        fun setPhase(phase: CreationPhase) = compose.runOnIdle {
            snapshot.value = initial.copy(creation = initial.creation.copy(phase = phase))
        }
        for (phase in listOf(CreationPhase.CheckingInput, CreationPhase.Fetching, CreationPhase.Provisioning)) {
            setPhase(phase)
            compose.onNodeWithTag("wizard:create").assertIsNotEnabled()
            compose.onNodeWithTag("wizard:stop").assertIsDisplayed().assertIsEnabled().performClick()
        }
        assertEquals(3, cancellations)
        for (phase in listOf(CreationPhase.Stopping, CreationPhase.Finalizing, CreationPhase.KeptRunning, CreationPhase.Ready)) {
            setPhase(phase)
            compose.onNodeWithTag("wizard:stop").assertDoesNotExist()
            compose.onNodeWithTag("wizard:create").assertIsNotEnabled()
        }
    }

    @Test fun embeddedShellCanStillLeaveWithoutStopping() {
        var exits = 0
        val model = object : WizardScreenModel by WizardScreenModelStub(WizardPreviewStates.creating) {
            override fun cancelPreparation() = fail("Leave must not stop an embedded deployment")
        }
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) {
                WizardScreen(model, onExit = { exits++ })
            }
        }
        compose.onNodeWithTag("wizard:stop").assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText(compose.activity.getString(io.github.nyzeep.orchestella.R.string.wizard_exit_while_creating_leave)).performClick()
        assertEquals(1, exits)
    }

    @Test fun nativeInstallerBackCanStopWithoutLeavingOrResubmitting() {
        val initial = WizardPreviewStates.creating
        var cancellations = 0
        val model = object : WizardScreenModel by WizardScreenModelStub(initial) {
            override fun cancelPreparation() { cancellations++ }
            override fun startCreation() = fail("Never resubmit during deployment")
        }
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) {
                WizardScreen(model, onExit = { fail("Should return to the draft") },
                    onLeaveSubmission = { fail("This is not an unknown submission") })
            }
        }
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("继续部署").performClick()
        assertEquals(0, cancellations)
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNode(hasText("停止部署") and hasAnyAncestor(isDialog())).performClick()
        assertEquals(1, cancellations)
    }

    @Test fun realControllerRestoresStaleBundleWithoutReplayingDurableSubmission() {
        val context = compose.activity
        org.robolectric.shadows.ShadowStatFs.registerStats(context.filesDir.path, 16_000_000, 16_000_000, 16_000_000)
        val am = context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        org.robolectric.Shadows.shadowOf(am).setMemoryInfo(android.app.ActivityManager.MemoryInfo().apply {
            totalMem = 12L shl 30
            availMem = 8L shl 30
            threshold = 512L shl 20
        })
        var created = 0
        val callbacks = WizardController.Callbacks(onCreated = { created++ }, onShowShizukuClient = {})
        val old = compose.runOnIdle { WizardController(context, "ubuntu", callbacks) }
        val before = compose.runOnIdle {
            old.onCpuCoresChange(1)
            old.onRamMbChange(2048)
            old.selectDiskPreset(16)
            old.selectMirror(2)
            old.onIdentityChange("student", "test-host")
            old.saveDraft().also { old.dispose() }
        }
        assertEquals("false", before["creating"])
        val id = requireNotNull(before["wizardSubmissionId"])
        val prefs = context.getSharedPreferences("wizardSubmissionReceipts", android.content.Context.MODE_PRIVATE)
        assertEquals(ClaimResult.Acquired, WizardSubmissionReceipt.reserve(id, AndroidWizardReceipts(context)))
        val restored = compose.runOnIdle { WizardController(context, "ubuntu", callbacks, before) }
        try {
            show(restored)
            compose.waitUntil(5_000) { restored.state.value.creation.phase == CreationPhase.KeptRunning }
            compose.runOnIdle {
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
            }
        } finally { compose.runOnIdle { restored.dispose() } }
    }

    @Test fun legacyCorruptAndFutureReceiptsNeverReplayOldConfirmation() {
        val ctx = compose.activity
        var callbacks = 0
        val actions = WizardController.Callbacks({ callbacks++ }, {})
        fun new(draft: Map<String, String>?) = compose.runOnIdle { WizardController(ctx, "ubuntu", actions, draft) }
        val visible = mutableStateOf<WizardScreenModel?>(null)
        compose.setContent { Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) {
            visible.value?.let { WizardScreen(it, onExit = {}) }
        } }
        val original = new(null)
        val base = compose.runOnIdle { original.saveDraft().also { original.dispose() } } +
            ("step" to io.github.nyzeep.orchestella.InstanceCreationWizardModel.CreationStep.STEP_STARTUP_TASKS.name)
        val prefs = ctx.getSharedPreferences("wizardSubmissionReceipts", android.content.Context.MODE_PRIVATE)
        for (kind in listOf("legacy", "bad-id", "future", "wrong-type")) {
            val id = java.util.UUID.randomUUID().toString()
            val candidate = when (kind) {
                "legacy" -> base - "wizardSubmissionId"
                "bad-id" -> base + ("wizardSubmissionId" to "1-1-1-1-1")
                "future" -> (base + ("wizardSubmissionId" to id)).also { assertTrue(prefs.edit().putString(id,"v9-done").commit()) }
                else -> (base + ("wizardSubmissionId" to id)).also { assertTrue(prefs.edit().putInt(id, 3).commit()) }
            }
            val actor = new(candidate)
            try {
                compose.runOnIdle { visible.value = actor }
                compose.waitForIdle()
                try { compose.waitUntil(5_000) {
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    actor.state.value.creation.phase == CreationPhase.KeptRunning
                } } catch (failure: AssertionError) { throw AssertionError("receipt case $kind: ${actor.state.value.creation.phase}", failure) }
                compose.runOnIdle {
                    repeat(5) { actor.startCreation() }
                    if (kind == "legacy" || kind == "bad-id") assertEquals("", actor.saveDraft()["wizardSubmissionId"])
                    assertTrue(actor.state.value.isCreating)
                    actor.leaveUnknown()
                    assertFalse(actor.state.value.isCreating)
                    assertFalse(kotlinx.coroutines.runBlocking { actor.reserveBeforeDeployment() })
                    assertEquals(0, callbacks)
                }
                if (kind == "future") assertEquals("v9-done", prefs.getString(id,null))
                if (kind == "wrong-type") assertEquals(3, prefs.getInt(id, 0))
            } finally { compose.runOnIdle { actor.dispose() } }
        }
        val separate = new(null)
        try {
            compose.runOnIdle {
                assertFalse(separate.state.value.isCreating)
                assertTrue(kotlinx.coroutines.runBlocking { separate.reserveBeforeDeployment() })
            }
        } finally { compose.runOnIdle { separate.dispose() } }
    }

    @Test fun receiptReadEditCommitFailureIsContainedOnActualControllerBoundary() {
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
        fun actor() = compose.runOnIdle { WizardController(compose.activity, "ubuntu",
            WizardController.Callbacks({ completedId = it; navigated++ }, {}), null, store) }
        for (failure in listOf("read", "throw-pending", "false-pending", "throw-safe", "false-safe",
                "throw-complete", "false-complete")) {
            val model = actor()
            try { compose.runOnIdle { kotlinx.coroutines.runBlocking {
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
            } } } finally { compose.runOnIdle { model.dispose() } }
        }
        val independent = actor()
        try { compose.runOnIdle { kotlinx.coroutines.runBlocking {
            assertTrue(independent.reserveBeforeDeployment())
            assertTrue(independent.releaseBeforeMutation())
            assertTrue(independent.reserveBeforeDeployment())
            independent.finishKnownDeployment("independent-from-test")
            assertEquals("independent-from-test", completedId)
            assertEquals(1, navigated)
        } } } finally { compose.runOnIdle { independent.dispose() } }
    }

    @Test fun realCatalogExpandedDescriptionIsNotEllipsizedAtDoubleType() {
        val ctx = compose.activity
        val full = ctx.getString(io.github.nyzeep.orchestella.R.string.ui3_distros_description_opensuse)
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                    io.github.nyzeep.orchestella.ui.screens.distros.DistrosScreen(
                        io.github.nyzeep.orchestella.ui.screens.distros.DistrosPreviewStates.collapsed,
                        io.github.nyzeep.orchestella.ui.screens.distros.DistrosActions())
                }
            }
        }
        compose.onNodeWithTag("distros-grid").performScrollToKey("opensuse")
        compose.onNodeWithTag("distro-card-opensuse").performClick()
        val description = compose.onNodeWithTag("distro-description-opensuse", useUnmergedTree = true)
        description.performScrollTo().assertIsDisplayed().assertTextEquals(full)
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        description.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val result = layouts.single()
        assertEquals(2f, result.layoutInput.density.fontScale, 0.01f)
        assertTrue("actual description wraps: ${result.lineCount}", result.lineCount >= 2)
        assertFalse(result.hasVisualOverflow)
        assertFalse(result.isLineEllipsized(result.lineCount - 1))
        assertEquals(full.length, result.getLineEnd(result.lineCount - 1))
        val bounds = description.getUnclippedBoundsInRoot()
        assertTrue(bounds.left >= 0.dp && bounds.right <= 320.dp)
    }
}
