package io.github.nyzeep.orchestella.flutterbridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.R
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w412dp-h892dp")
class NativeInstallHandoffTest {
    @get:Rule val compose = createComposeRule()

    @Test fun noCacheOpensRequestedDistroAndBackReturnsACorrelatedCancellation() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val intent = NativeInstallActivity.intent(ctx, "install-first", "debian")
        ActivityScenario.launchActivityForResult<NativeInstallActivity>(intent).use { screen ->
            compose.onNodeWithTag("wizard:distro-card").assertExists()
            compose.onNode(isSelected() and hasAnyAncestor(hasTestTag("wizard:distro-card")))
                .assert(hasText("Debian Stable", substring = true) or hasAnyDescendant(hasText("Debian Stable", substring = true)))
            screen.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            compose.onNodeWithText(ctx.getString(R.string.wizard_exit_confirm_leave)).performClick()
            val outcome = installResult("install-first", screen.result.resultCode, screen.result.resultData)
            assertEquals("INSTALL_CANCELLED", outcome.errorCode)
            assertNull(outcome.createdInstanceId)
        }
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
