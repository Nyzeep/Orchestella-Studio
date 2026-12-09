package io.github.nyzeep.orchestella

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.drawable.ColorDrawable
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.nyzeep.orchestella.terminal.TerminalScreenModel
import io.github.nyzeep.orchestella.ui.screens.theme.applyTerminalPalette
import io.github.nyzeep.orchestella.ui.theme.OeTextScaleMode
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import java.io.ByteArrayOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w393dp-h851dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalPasteConfirmationTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val bytes = ByteArrayOutputStream()
    private lateinit var terminal: ModernTerminalView
    private lateinit var keyBar: MobileAuxiliaryKeyBar
    private lateinit var confirmation: TerminalPasteConfirmation
    private lateinit var screen: TerminalScreenModel
    private var active = true

    @After
    fun restoreDefaultTerminalPalette() {
        DraculaPalette.setPaletteOverride(null, 0, 0)
    }

    @Test
    fun terminalFixtureKeepsItsDefaultTranscriptColorsAfterADarkPreview() {
        // A Theme Studio preview in the same worker can leave its terminal colors installed.
        applyTerminalPalette(ThemeCatalog.mascotDark)
        attachTerminal()
        compose.runOnIdle {
            val view = terminal.transcriptView
            assertEquals(
                "transcript background and foreground",
                listOf(DraculaPalette.BACKGROUND, DraculaPalette.FOREGROUND),
                listOf((view.background as ColorDrawable).color, view.currentTextColor),
            )
        }
    }

    private fun attachTerminal(bracketed: Boolean = false) = compose.runOnUiThread {
        val activity = compose.activity
        Settings.Global.putFloat(activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        ThemeStore(activity).apply {
            setThemeId(ThemeCatalog.mascotLight.id)
            setMode(ThemeStore.Mode.LIGHT)
            setTextScale(OeTextScaleMode.Custom, 100)
        }
        // This direct-view fixture uses the original Dracula transcript under the light dialog.
        // ThemeStore selects the dialog theme; it does not initialize the renderer palette.
        DraculaPalette.setPaletteOverride(null, 0, 0)
        screen = TerminalScreenModel(80, 24)
        if (bracketed) screen.append("\u001b[?2004h")
        terminal = ModernTerminalView(activity).apply {
            setSessionScreen(screen)
            setInputSink { bytes.write(it) }
        }
        keyBar = MobileAuxiliaryKeyBar(activity).apply { setTerminalView(terminal) }
        confirmation = TerminalPasteConfirmation(activity, terminal) { active }
        terminal.setPasteInterceptor(confirmation::allowPaste)
        activity.setContentView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(terminal, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(keyBar, LinearLayout.LayoutParams(-1, -2))
        })
    }

    private fun copy(text: String) {
        compose.activity.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("fixture", text))
    }

    private fun title() = compose.onNodeWithText("确认粘贴")
    private fun continuePaste() = compose.onNodeWithText("继续粘贴").performClick()
    private fun cancelPaste() = compose.onNodeWithText("取消").performClick()

    @Test
    fun cancelFromClipboardShortcutAndKeyBarSendsNoBytes() {
        attachTerminal()
        val entries = listOf<() -> Unit>(
            { assertTrue(terminal.currentInputConnection.commitText("echo first\nprintf second", 1)) },
            { assertTrue(terminal.currentInputConnection.performContextMenuAction(android.R.id.paste)) },
            { assertTrue(terminal.transcriptView.onTextContextMenuItem(android.R.id.pasteAsPlainText)) },
            { keyBar.pressPaste() },
            {
                assertTrue(terminal.dispatchKeyEvent(KeyEvent(
                    0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, 0,
                    KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON,
                )))
            },
        )
        entries.forEach { paste ->
            compose.runOnUiThread {
                copy("echo first\nprintf second")
                paste()
            }
            title().assertIsDisplayed()
            assertEquals(0, bytes.size())
            cancelPaste()
            title().assertDoesNotExist()
            assertEquals(0, bytes.size())
        }
    }

    @Test
    fun positiveActionPreservesBracketedPasteAndFiltersEmbeddedEsc() {
        attachTerminal(bracketed = true)
        compose.runOnUiThread {
            copy("printf 第一行\nprintf \u001b[201~")
            terminal.pasteFromClipboard()
        }
        title().assertIsDisplayed()
        compose.onNodeWithText("Bracketed Paste 已启用", substring = true).assertIsDisplayed()
        assertEquals(0, bytes.size())
        continuePaste()
        assertEquals("\u001b[200~printf 第一行\rprintf [201~\u001b[201~", bytes.toString(Charsets.UTF_8.name()))
        compose.waitForIdle()
        assertTrue(terminal.isFocused)
    }

    @Test
    fun confirmationUsesTheBracketedModeAtTheTimeOfSending() {
        attachTerminal(bracketed = true)
        compose.runOnUiThread {
            copy("one\ntwo")
            terminal.pasteFromClipboard()
        }
        title().assertIsDisplayed()
        assertEquals(0, bytes.size())
        compose.runOnUiThread { screen.append("\u001b[?2004l") }
        continuePaste()
        assertEquals("one\rtwo", bytes.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun onePendingConfirmationKeepsItsOriginalTextEvenWhenClipboardChanges() {
        attachTerminal()
        compose.runOnUiThread {
            copy("first\nsecond")
            keyBar.pressPaste()
            copy("different\ntext")
            keyBar.pressPaste()
            copy("single line")
            keyBar.pressPaste()
        }
        title().assertIsDisplayed()
        assertEquals(0, bytes.size())
        continuePaste()
        assertEquals("first\rsecond", bytes.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun confirmationBlocksTerminalKeysAndLateImeInputUntilDismissed() {
        attachTerminal()
        val terminalContent = terminal.parent as ViewGroup
        val originalAccessibilityImportance = terminalContent.importantForAccessibility
        val originalDescendantFocusability = terminalContent.descendantFocusability
        lateinit var previousConnection: TerminalInputConnection
        compose.runOnUiThread {
            previousConnection = terminal.currentInputConnection
            copy("one\ntwo")
            terminal.pasteFromClipboard()
        }
        title().assertIsDisplayed()
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, terminalContent.importantForAccessibility)
        assertEquals(ViewGroup.FOCUS_BLOCK_DESCENDANTS, terminalContent.descendantFocusability)
        compose.runOnUiThread {
            terminal.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            keyBar.pressTab()
            previousConnection.commitText("late IME text", 1)
        }
        assertEquals(0, bytes.size())
        cancelPaste()
        compose.runOnUiThread {
            assertTrue(terminal.currentInputConnection.commitText("after cancel", 1))
        }
        assertEquals("after cancel", bytes.toString(Charsets.UTF_8.name()))
        assertEquals(originalAccessibilityImportance, terminalContent.importantForAccessibility)
        assertEquals(originalDescendantFocusability, terminalContent.descendantFocusability)
    }

    @Test
    fun clipboardNewlineRequiresConsentAndAnEditorActionSendsEnterExactlyOnce() {
        attachTerminal()
        listOf("\n", "\r", "\r\n").forEach { newline ->
            compose.runOnUiThread {
                copy(newline)
                assertTrue(terminal.pasteFromClipboard())
            }
            title().assertIsDisplayed()
            assertEquals(0, bytes.size())
            cancelPaste()
        }
        compose.runOnUiThread {
            assertTrue(terminal.currentInputConnection.performEditorAction(EditorInfo.IME_ACTION_GO))
        }
        assertEquals("\r", bytes.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun confirmationDoesNotWriteWhenTheNewTargetSharesTheScreenModel() {
        attachTerminal()
        compose.runOnUiThread {
            copy("one\ntwo")
            terminal.pasteFromClipboard()
        }
        title().assertIsDisplayed()
        compose.runOnUiThread { terminal.setSessionScreen(screen) }
        continuePaste()
        assertEquals(0, bytes.size())
    }

    @Test
    fun backCancelsAndRestoresTerminalFocusWithoutWriting() {
        attachTerminal()
        compose.runOnUiThread {
            copy("one\ntwo")
            terminal.pasteFromClipboard()
        }
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "确认粘贴"))
            .assertIsDisplayed()
        compose.onNodeWithText("取消").assertIsFocused()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        title().assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, bytes.size())
            assertTrue(terminal.isFocused)
        }
    }

    @Test
    fun backgroundDiscardsPendingPaste() {
        attachTerminal()
        compose.runOnUiThread {
            copy("one\ntwo")
            terminal.pasteFromClipboard()
        }
        title().assertIsDisplayed()
        compose.runOnUiThread {
            active = false
            confirmation.dismiss()
            copy("different")
            terminal.pasteFromClipboard()
        }
        title().assertDoesNotExist()
        assertEquals(0, bytes.size())
    }

    @Test
    fun replacingTheActivityContentDiscardsThePendingPasteAndUnblocksInput() {
        attachTerminal()
        val content = terminal.parent as ViewGroup
        val originalImportance = content.importantForAccessibility
        val originalFocusability = content.descendantFocusability
        compose.runOnUiThread {
            copy("one\ntwo")
            terminal.pasteFromClipboard()
        }
        title().assertIsDisplayed()
        compose.runOnUiThread { compose.activity.setContentView(content) }
        title().assertDoesNotExist()
        compose.runOnUiThread {
            assertEquals(originalImportance, content.importantForAccessibility)
            assertEquals(originalFocusability, content.descendantFocusability)
            assertEquals(0, bytes.size())
            copy("new text")
            assertTrue(terminal.pasteFromClipboard())
        }
        assertEquals("new text", bytes.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun plainClipboardTextIsPastedWithoutOpeningADialog() {
        attachTerminal()
        compose.runOnUiThread {
            copy("普通文本")
            assertTrue(terminal.pasteFromClipboard())
        }
        title().assertDoesNotExist()
        assertEquals("普通文本", bytes.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun pasteConfirmationShowsCountModeAndSanitizedPreview() {
        attachTerminal()
        compose.runOnUiThread {
            copy("echo first\nexport EXAMPLE_TOKEN=fixture\nprintf \u001bsecond\necho omitted")
            terminal.pasteFromClipboard()
        }
        title().assertIsDisplayed()
        compose.onNodeWithText("4 行 · 67 个字符", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Bracketed Paste 未启用", substring = true).assertIsDisplayed()
        compose.onNodeWithText("••••", substring = true).assertIsDisplayed()
        compose.onNodeWithText("fixture", substring = true).assertDoesNotExist()
        compose.onNodeWithText("omitted", substring = true).assertDoesNotExist()
        listOf("取消", "继续粘贴").forEach { label ->
            val button = compose.onNodeWithText(label)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                .fetchSemanticsNode()
            with(button.layoutInfo.density) {
                assertTrue(button.touchBoundsInRoot.width.toDp() >= 48.dp)
                assertTrue(button.touchBoundsInRoot.height.toDp() >= 48.dp)
            }
        }
        compose.onRoot().captureRoboImage("src/test/screenshots/terminal/paste-confirmation-light-100.png")
    }
}
