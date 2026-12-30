package io.github.nyzeep.orchestella

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorWindowUiTest {
    @Test
    fun onlyAnOpenedWorkbenchOffersWindowLogout() {
        val login = EditorWindowUi.SIGN_IN.pageFinished("/login")
        assertFalse(login.canSignOut)
        assertFalse(login.pageFinished(null).canSignOut)
        assertFalse(login.pageFinished("/logout").canSignOut)
        val workbench = login.pageFinished("/")
        assertTrue(workbench.canSignOut)
        assertFalse(workbench.pageFinished("/login/").canSignOut)
        assertFalse(workbench.pageFinished("/logout").canSignOut)
        assertTrue(workbench.closeMessage.contains("不会注销登录"))
    }

    @Test
    fun redirectsNeverConfirmLogoutOrReenableItDuringConfirmation() {
        val pending = EditorWindowUi.SIGNING_OUT
        for (path in listOf("/logout", "/", "/login", "/login/")) {
            assertEquals(pending, pending.pageFinished(path))
        }
        assertFalse(pending.canSignOut)
        assertTrue(pending.closeMessage.contains("尚未确认"))
    }

    @Test
    fun loginPageKeepsTheReceiptUntilTheUserReopensTheWorkbench() {
        val signedOut = EditorWindowUi.SIGNED_OUT.pageFinished("/login")
        assertFalse(signedOut.canSignOut)
        assertTrue(signedOut.status("示例").contains("本窗已注销"))
        assertTrue(signedOut.status("示例").contains("服务仍在运行"))
        val reopened = signedOut.pageFinished("/")
        assertTrue(reopened.canSignOut)
        assertEquals("仅本机 · 示例", reopened.status("示例"))
        assertEquals("仅本机 · 空工作区", reopened.status(null))
    }

    @Test
    fun aSecondPauseOrLateNavigationCannotReplaceTheFirstDisconnectResult() {
        assertTrue(EditorWindowUi.SIGN_IN.canDisconnect)
        assertTrue(EditorWindowUi.WORKBENCH.canDisconnect)
        for (state in listOf(EditorWindowUi.RELEASING, EditorWindowUi.RESULT)) {
            assertFalse(state.canDisconnect)
            assertFalse(state.canSignOut)
            assertEquals(state, state.pageFinished("/"))
            assertEquals(state, state.pageFinished("/login"))
        }
    }
}
