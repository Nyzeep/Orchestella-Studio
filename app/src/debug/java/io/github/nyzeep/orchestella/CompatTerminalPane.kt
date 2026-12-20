package io.github.nyzeep.orchestella

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import io.github.nyzeep.orchestella.compat.CompatConsoleActivity
import io.github.nyzeep.orchestella.compat.CompatConsoleModel
import io.github.nyzeep.orchestella.ui.design.components.OeDialogs
import io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle
import io.github.nyzeep.orchestella.ui.design.components.TerminalChrome
import io.github.nyzeep.orchestella.ui.theme.ThemeStore

/** The same native canvas, selection, IME and modifier rail as a VM terminal.
 * The lightweight engine owns a line editor rather than a VM session drawer. */
internal class CompatTerminalPane(
    private val activity: CompatConsoleActivity,
    private val model: CompatConsoleModel,
) : LinearLayout(activity), DefaultLifecycleObserver {
    private val terminal = ModernTerminalView(activity)
    private val keys = MobileAuxiliaryKeyBar(activity)
    private val dock = LinearLayout(activity)
    private val files = Button(activity)
    private val script = Button(activity)
    private val store = ThemeStore(activity)
    private val settings = SettingsManager(activity)
    private val appearance = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> applyAppearance() }
    private var wallpaper: Bitmap? = null
    private var rendered = -1
    private var initialFocus = true
    private val compact = activity.getSharedPreferences("terminal_workspace", Context.MODE_PRIVATE)
        .getBoolean("compact", true)
    private val input = object : TerminalInputSink {
        override fun sendBytes(bytes: ByteArray) { trySendBytes(bytes) }
        override fun trySendBytes(bytes: ByteArray): Boolean {
            if (!model.ready || model.editing) return false
            activity.handleTerminalInput(model.editor.feed(bytes))
            return true
        }
    }

    init {
        orientation = VERTICAL
        val sticky = StickyModifierStateMachine()
        terminal.setInputSink(input)
        terminal.setStickyStateMachine(sticky)
        terminal.setSessionScreen(model.buffer.screen)
        terminal.setSizeListener { _, _ -> model.redraw() }
        terminal.setPasteInterceptor { value ->
            // Never interpret pasted text as an Enter key or control chord.
            if (model.ready) activity.handleTerminalInput(model.editor.paste(value))
            false
        }
        addView(terminal, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        dock.orientation = HORIZONTAL
        dock.isBaselineAligned = false
        dock.gravity = Gravity.CENTER_VERTICAL
        keys.setWorkspaceRailEnabled(compact)
        keys.setInputSink(input)
        keys.setStateMachine(sticky)
        keys.setTerminalView(terminal)
        keys.setCommandEntryAction(::commandEntry)
        dock.addView(keys, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        files.text = "文件"
        files.contentDescription = "文件，导入导出、项目目录、开发模板和 USB 设备"
        files.setOnClickListener { activity.showFiles() }
        script.setOnClickListener { if (model.disconnected) model.retry() else model.edit() }
        script.setOnLongClickListener { showActions(); true }
        for (button in listOf(files, script)) {
            OeLegacyViewStyle.action(button, OeLegacyViewStyle.ButtonSize.TERMINAL)
            dock.addView(button, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = resources.getDimensionPixelSize(R.dimen.oe_space_xs)
            })
        }
        addView(dock, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        activity.lifecycle.addObserver(this)
        applyAppearance()
    }

    private fun commandEntry() {
        if (!model.ready) return
        OeDialogs.input(activity, "发送命令", "轻量 Linux · 输入单行命令", model.editor.text,
            "运行", "取消", false, true) { text ->
            if (model.ready && !model.editing && isAttachedToWindow) {
                model.editor.reset()
                activity.handleTerminalInput(model.editor.feed((text + "\r").toByteArray()))
                terminal.requestTerminalFocus()
            }
        }
    }

    private fun showActions() {
        if (model.fileStep != null) return
        OeDialogs.choose(activity, model.lastResult() ?: "轻量 Linux",
            arrayOf("Lua 脚本", "发送命令", "清屏", "关闭会话")) { index ->
            if (isAttachedToWindow) when (index) {
                0 -> model.edit()
                1 -> commandEntry()
                2 -> terminal.clearVisibleScreen()
                3 -> activity.finish()
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_UP) {
            showActions()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val target = resources.getDimensionPixelSize(R.dimen.oe_btn_h_secondary)
        updateScriptLabel(w, target)
        keys.setExpansionAvailable(h >= 4 * target)
        keys.visibility = if (h < 3 * target) View.GONE else View.VISIBLE
        // Keep both actions beside the terminal with a very short landscape IME.
        val horizontal = h < 3 * target
        val next = if (horizontal) HORIZONTAL else VERTICAL
        if (orientation != next) {
            orientation = next
            terminal.layoutParams = if (horizontal) LayoutParams(0, -1, 1f) else LayoutParams(-1, 0, 1f)
            dock.layoutParams = if (horizontal) LayoutParams(-2, -1) else LayoutParams(-1, -2)
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        store.addOnThemeChangeListener(appearance)
        settings.addOnSettingsChangeListener(appearance)
        applyAppearance()
    }

    override fun onResume(owner: LifecycleOwner) {
        terminal.setEditorForeground(true)
        terminal.setBellForeground(true)
        terminal.post { if (isAttachedToWindow && model.ready) terminal.requestTerminalFocus() }
    }

    override fun onPause(owner: LifecycleOwner) {
        terminal.setEditorForeground(false)
        terminal.setBellForeground(false)
    }

    override fun onStop(owner: LifecycleOwner) {
        store.removeOnThemeChangeListener(appearance)
        settings.removeOnSettingsChangeListener(appearance)
    }

    private fun applyAppearance() {
        val theme = store.resolve()
        val chrome = TerminalChrome.resolve(activity, theme, store)
        setBackgroundColor(theme.terminalBackground)
        terminal.applyTheme(theme, store.terminalFontSizeSp(), store.terminalLetterSpacingEm(),
            store.terminalLineSpacingPx(), chrome, store.terminalPromptAccent() ?: theme.accent)
        terminal.setCursorBlinkEnabled(settings.isTerminalCursorBlinkEnabled)
        terminal.setBellFeedbackEnabled(settings.isTerminalBellHapticEnabled, settings.isTerminalBellFlashEnabled)
        terminal.setCanvasRenderingEnabled(settings.isTerminalCanvasRendererEnabled)
        terminal.setTerminalScrimColor(store.terminalScrimArgb(theme))
        TerminalActivity.applyTerminalKeepScreenOn(activity.window, settings.isTerminalKeepScreenOn)
        keys.applyTheme(theme, chrome)
        dock.setBackgroundColor(chrome.colors.background)
        OeLegacyViewStyle.terminalAction(files, chrome, chrome.colors.surfaceHigh, chrome.colors.onSurface)
        OeLegacyViewStyle.terminalAction(script, chrome, chrome.colors.primary, chrome.colors.onPrimary)
    }

    private fun updateScriptLabel(width: Int, target: Int) {
        val label = when {
            model.disconnected -> "重连"
            width < 6 * target || width < 5 * target * resources.configuration.fontScale -> "脚本"
            else -> "Lua 脚本"
        }
        if (script.text != label) script.text = label
        val description = if (model.disconnected) "重连" else "Lua 脚本"
        script.contentDescription = "$description，长按打开轻量终端菜单"
    }

    fun refresh(frame: Int, bitmap: Bitmap?) {
        if (bitmap !== wallpaper) {
            wallpaper = bitmap
            val theme = store.resolve()
            if (bitmap != null) terminal.setTerminalBackgroundImage(bitmap, store.terminalScrimArgb(theme))
            else terminal.clearTerminalBackgroundImage(theme.terminalBackground)
        }
        if (rendered == frame) return
        rendered = frame
        updateScriptLabel(width, resources.getDimensionPixelSize(R.dimen.oe_btn_h_secondary))
        files.isEnabled = model.ready
        script.isEnabled = !model.busy && model.fileStep == null
        if (terminal.isCursorEnabled != model.ready) terminal.setCursorEnabled(model.ready)
        if (initialFocus && model.ready) {
            initialFocus = false
            terminal.post { if (isAttachedToWindow) terminal.requestTerminalFocus() }
        }
        terminal.requestSessionRender()
    }

    fun release() {
        activity.lifecycle.removeObserver(this)
        onPause(activity)
        onStop(activity)
        terminal.setSizeListener(null)
        terminal.setInputSink(null)
        terminal.setSessionScreen(null)
        keys.setStateMachine(null)
    }
}
