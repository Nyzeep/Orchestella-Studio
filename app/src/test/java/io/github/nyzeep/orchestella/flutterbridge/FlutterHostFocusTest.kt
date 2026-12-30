package io.github.nyzeep.orchestella.flutterbridge

import android.app.Activity
import android.app.Application
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class FlutterHostFocusTest {
    private lateinit var windowRoot: FrameLayout
    private lateinit var host: FrameLayout

    @Before
    fun setUp() {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        windowRoot = FrameLayout(activity)
        host = FrameLayout(activity).apply { isFocusableInTouchMode = true }
        windowRoot.addView(host)
        activity.setContentView(windowRoot)
        host.clearFocus()
        assertTrue(host.isInTouchMode)
        assertFalse(host.rootView.hasFocus())
    }

    @After
    fun resetTouchMode() {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
    }

    @Test
    fun emptyWindowHasAnInputTargetBeforeTheFirstTab() {
        ensureFlutterHostFocus(true, host)
        assertSame(host, windowRoot.findFocus())
    }

    @Test
    fun losingFocusToADialogDoesNotMoveFocusToTheHost() {
        ensureFlutterHostFocus(false, host)
        assertFalse(host.hasFocus())
    }

    @Test
    fun returningToAnEditorDoesNotStealItsFocus() {
        val editor = EditText(windowRoot.context)
        host.addView(editor)
        assertTrue(editor.requestFocus())
        ensureFlutterHostFocus(true, host)
        assertSame(editor, windowRoot.findFocus())
    }

    @Test
    fun siblingOutsideTheFlutterViewKeepsItsFocus() {
        val sibling = EditText(windowRoot.context)
        windowRoot.addView(sibling)
        assertTrue(sibling.requestFocus())
        ensureFlutterHostFocus(true, host)
        assertSame(sibling, windowRoot.findFocus())
    }

    @Test
    fun aNonTouchWindowRetainsItsOwnDefaultTraversal() {
        val keyboardHost = object : FrameLayout(windowRoot.context) {
            override fun isInTouchMode() = false
        }
        keyboardHost.isFocusableInTouchMode = true
        windowRoot.addView(keyboardHost)
        assertFalse(keyboardHost.hasFocus())
        ensureFlutterHostFocus(true, keyboardHost)
        assertFalse(keyboardHost.hasFocus())
    }

    @Test
    fun hiddenOrDetachedHostsAreNotFocusTargets() {
        host.visibility = View.INVISIBLE
        ensureFlutterHostFocus(true, host)
        assertFalse(host.hasFocus())
        windowRoot.removeView(host)
        host.visibility = View.VISIBLE
        ensureFlutterHostFocus(true, host)
        assertFalse(host.hasFocus())
        ensureFlutterHostFocus(true, null)
    }
}
