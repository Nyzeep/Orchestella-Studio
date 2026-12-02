package io.github.nyzeep.orchestella.terminal

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.core.graphics.ColorUtils
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.nyzeep.orchestella.TerminalSpan
import io.github.nyzeep.orchestella.terminal.TerminalScreenModel.CursorShape
import io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle
import io.github.nyzeep.orchestella.ui.theme.AppTheme
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w412dp-h240dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalCanvasGoldenTest {
    @Test
    fun dark() = capture("dark", ThemeCatalog.constructivistWorkstation)

    @Test
    fun light() = capture("light", ThemeCatalog.constructivistWorkstationLight)

    private fun capture(mode: String, theme: AppTheme) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val renderer = TerminalCanvasRenderer().apply {
            configure(
                OeLegacyViewStyle.monoTypeface(context), 16f, 0f, 4f,
                ColorUtils.blendARGB(theme.terminalBackground, theme.terminalForeground, 0.35f),
                theme.terminalForeground, theme.accent,
            )
            setOrigin(16, 16)
            setRailGeometry(6, 2)
            setSelectionHandleGeometry(5f, 2f, 4f, 1f)
        }
        val selectedText = "日志 👩‍💻"
        val transcript = "~/demo\n\$ printf '$selectedText  OK\\n'\n$selectedText  OK\n" +
            "-- NORMAL -- 中Z\n-- REPLACE -- check\n-- INSERT -- "
        val spans = listOf(TerminalSpan(transcript, theme.terminalForeground, null, false, false, false, false))
        val commandRanges = listOf(TerminalScreenModel.Snapshot.CommandRange(0, 2))
        val snapshot = TerminalScreenModel.Snapshot(spans, 0, 0, 0L, commandRanges)
        val model = TerminalCanvasRenderer.LineModel.from(snapshot)
        val selectionStart = model.lineStart(2)
        val selectionEnd = selectionStart + selectedText.length
        val cursors = listOf(
            CursorShape.BLOCK to model.text.indexOf('中'),
            CursorShape.UNDERLINE to model.text.indexOf("check"),
            CursorShape.BAR to model.text.length,
        )
        val bitmap = Bitmap.createBitmap(412, renderer.contentHeightPx(model.lineCount), Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(theme.terminalBackground)
        val canvas = Canvas(bitmap)

        // Three disjoint viewport bands show each cursor shape on the same terminal grid.
        var top = 0
        for ((index, cursor) in cursors.withIndex()) {
            val (shape, offset) = cursor
            val bottom = if (index == cursors.lastIndex) bitmap.height else {
                renderer.originYPx() + (model.lineOfOffset(offset) + 1) * renderer.rowHeightPx()
            }
            val saved = canvas.save()
            canvas.clipRect(0, top, bitmap.width, bottom)
            renderer.setCursorStyle(shape)
            renderer.draw(canvas, model, offset, true, true, selectionStart, selectionEnd, snapshot.commandLineRanges())
            canvas.restoreToCount(saved)
            top = bottom
        }
        bitmap.captureRoboImage("src/test/screenshots/terminal/canvas-$mode-100.png")
    }
}
