package io.github.nyzeep.orchestella.ui

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.Button
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.terminal.TerminalDrawerPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Runtime chrome assertions. The Flutter pages exercise their own semantics and geometry. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-mdpi")
class UiConsistencyAndA11yRegressionTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Test
    fun terminalDrawerCollapseButtonProvidesCleanTalkBackDescription() {
        val themed = ContextThemeWrapper(app, R.style.Theme_Orchestella)
        val panel = TerminalDrawerPanel(themed, "inst-a11y", null)
        val matches = ArrayList<View>()
        panel.findViewsWithText(matches, "收起 ❯", View.FIND_VIEWS_WITH_TEXT)
        val collapse = matches.filterIsInstance<Button>().single()
        assertEquals("收起终端会话抽屉", collapse.contentDescription?.toString())
    }

    @Test
    fun nativeRuntimeExplainsBothEngines() {
        val description = app.getString(R.string.about_app_desc)
        assertTrue(description.contains("UML 独立内核"))
        assertTrue(description.contains("QEMU"))
    }
}
