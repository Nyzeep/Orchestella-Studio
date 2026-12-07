package io.github.nyzeep.orchestella.ui

import android.app.Application
import android.graphics.drawable.GradientDrawable
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.material.appbar.MaterialToolbar
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.SettingsSubActivity
import io.github.nyzeep.orchestella.terminal.TerminalDrawerPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * W04-11 F-04 / F-05 / F-06 regression tests:
 * Verifies rounded corners on settings cards/wells/badges, >=48dp touch targets & TalkBack state
 * descriptions on collapsible headers and detail badges, Danger Zone horizontal spacing, and
 * Advanced Settings uniform row spacing.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-mdpi")
class UiConsistencyAndA11yRegressionTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Test
    fun settingsSystemAndMirrorSurfacesHaveNonZeroRoundedCorners() {
        Robolectric.buildActivity(
            SettingsSubActivity::class.java,
            SettingsSubActivity.intent(app, SettingsSubActivity.SECTION_SYSTEM),
        ).setup().use { controller ->
            val activity = controller.get()
            val card = activity.findViewById<View>(R.id.card_settings_virtualization)
            val details = activity.findViewById<View>(R.id.txt_settings_avf_details)
            assertRoundedDrawable("card_settings_virtualization", card)
            assertRoundedDrawable("txt_settings_avf_details", details)
        }

        Robolectric.buildActivity(
            SettingsSubActivity::class.java,
            SettingsSubActivity.intent(app, SettingsSubActivity.SECTION_MIRROR),
        ).setup().use { controller ->
            val activity = controller.get()
            assertRoundedDrawable(
                "txt_settings_speed_test_results",
                activity.findViewById(R.id.txt_settings_speed_test_results),
            )
            assertRoundedDrawable(
                "txt_settings_docker_mirrors",
                activity.findViewById(R.id.txt_settings_docker_mirrors),
            )
        }

        val badgeDrawable = ContextCompat.getDrawable(app, R.drawable.bg_status_badge) as? GradientDrawable
        assertTrue(
            "bg_status_badge must have non-zero rounded corners",
            badgeDrawable != null && badgeDrawable.cornerRadius > 0f,
        )
    }

    @Test
    fun settingsCollapsibleHeadersAndBadgesMeet48dpTouchTargetAndTalkBackStateContracts() {
        Robolectric.buildActivity(
            SettingsSubActivity::class.java,
            SettingsSubActivity.intent(app, SettingsSubActivity.SECTION_ABOUT),
        ).setup().use { controller ->
            val activity = controller.get()
            val header = activity.findViewById<View>(R.id.layout_settings_trademark_header)
            val indicator = activity.findViewById<View>(R.id.txt_settings_trademark_indicator)
            assertTrue("trademark header minHeight must be >= 48dp", header.minimumHeight >= 48)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, indicator.importantForAccessibility)
            assertEquals("已收起", ViewCompat.getStateDescription(header)?.toString())

            header.performClick()
            assertEquals("已展开", ViewCompat.getStateDescription(header)?.toString())
        }

        Robolectric.buildActivity(
            SettingsSubActivity::class.java,
            SettingsSubActivity.intent(app, SettingsSubActivity.SECTION_SYSTEM),
        ).setup().use { controller ->
            val activity = controller.get()
            val header = activity.findViewById<View>(R.id.layout_settings_fallback_header)
            val indicator = activity.findViewById<View>(R.id.txt_settings_fallback_expand_indicator)
            val badge = activity.findViewById<TextView>(R.id.txt_settings_avf_badge)
            assertTrue("fallback header minHeight must be >= 48dp", header.minimumHeight >= 48)
            assertTrue("AVF badge minHeight must be >= 48dp", badge.minHeight >= 48)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, indicator.importantForAccessibility)
            assertEquals("已展开", ViewCompat.getStateDescription(header)?.toString())

            header.performClick()
            assertEquals("已收起", ViewCompat.getStateDescription(header)?.toString())
        }
    }

    @Test
    fun instanceDetailAndAdvancedSettingsKeepSpacingAndA11yContracts() {
        val themed = ContextThemeWrapper(app, R.style.Theme_Orchestella)
        val detailRoot = LayoutInflater.from(themed).inflate(R.layout.activity_instance_detail, null)
        val toolbar = detailRoot.findViewById<MaterialToolbar>(R.id.toolbar)
        assertEquals("返回", toolbar.navigationContentDescription?.toString())
        val instanceIdView = detailRoot.findViewById<TextView>(R.id.detail_instance_id)
        val statusBadge = detailRoot.findViewById<TextView>(R.id.detail_status_badge)
        assertTrue("detail_instance_id minHeight must be >= 48dp", instanceIdView.minHeight >= 48)
        assertFalse("detail_instance_id must carry TalkBack description", instanceIdView.contentDescription.isNullOrBlank())
        assertTrue("detail_status_badge minHeight must be >= 48dp", statusBadge.minHeight >= 48)

        for (buttonId in listOf(R.id.btn_danger_clone, R.id.btn_danger_reset, R.id.btn_danger_delete)) {
            val button = detailRoot.findViewById<View>(buttonId)
            val row = button.parent as LinearLayout
            val textColumn = row.getChildAt(0)
            val lp = textColumn.layoutParams as ViewGroup.MarginLayoutParams
            assertTrue("Danger zone text column before button $buttonId must have marginEnd > 0", lp.marginEnd > 0)
        }

        val advancedRoot = LayoutInflater.from(themed).inflate(R.layout.layout_settings_section_advanced, null)
        for (switchId in listOf(
            R.id.switch_settings_terminal_keep_screen_on,
            R.id.switch_settings_terminal_canvas_renderer,
        )) {
            val row = advancedRoot.findViewById<View>(switchId).parent as LinearLayout
            val lp = row.layoutParams as ViewGroup.MarginLayoutParams
            assertTrue("Advanced switch row $switchId must keep uniform topMargin > 0", lp.topMargin > 0)
        }
    }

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
    fun settingsEngineCopyAndAboutCopyReflectUmlQaAndDropStalePhaseSuffix() {
        assertTrue(
            "isolated QA UML launch path must highlight UML full profile",
            SettingsSubActivity.resolveLaunchPathLine(true).contains("UML 独立内核"),
        )
        assertTrue(
            "isolated QA UML fallback note must mention UML and QEMU fallback",
            SettingsSubActivity.resolveFallbackEngineNote(true).contains("UML 独立内核") &&
                SettingsSubActivity.resolveFallbackEngineNote(true).contains("QEMU"),
        )
        assertEquals("启动路径：QEMU", SettingsSubActivity.resolveLaunchPathLine(false))
        assertEquals("当前使用 QEMU", SettingsSubActivity.resolveFallbackEngineNote(false))

        val aboutDesc = app.getString(R.string.about_app_desc)
        assertTrue("about_app_desc must mention UML 独立内核", aboutDesc.contains("UML 独立内核"))
        assertTrue("about_app_desc must mention QEMU", aboutDesc.contains("QEMU"))
    }

    private fun assertRoundedDrawable(name: String, view: View) {
        val drawable = view.background as? GradientDrawable
        assertTrue(
            "$name must use a GradientDrawable with cornerRadius > 0 (was ${view.background})",
            drawable != null && drawable.cornerRadius > 0f,
        )
    }
}
