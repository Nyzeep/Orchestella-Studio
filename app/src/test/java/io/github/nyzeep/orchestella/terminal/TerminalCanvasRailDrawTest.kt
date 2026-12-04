package io.github.nyzeep.orchestella.terminal

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RenderNode
import android.graphics.Typeface
import androidx.core.graphics.ColorUtils
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.DraculaPalette
import io.github.nyzeep.orchestella.TerminalSpan
import io.github.nyzeep.orchestella.terminal.TerminalScreenModel.CursorShape
import io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle
import kotlin.math.ceil
import kotlin.math.floor
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * W2-02: pixel gate for the 2dp left-edge command rail. The rail is a paint-only
 * decoration for archived command-head rows, so this test pins its geometry
 * (2px bar, left of the text origin) and its theme accent color directly on the
 * rendered bitmap — nothing else in the draw path may touch those pixels.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w412dp-h9000dp-mdpi")
class TerminalCanvasRailDrawTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun railPaintsExactlyTheCommandHeadRowsInAccentColor() {
        val railColor = 0xFFBD93F9.toInt()
        val background = 0xFF242424.toInt()
        val spans = listOf(
            TerminalSpan("row0\nrow1\nrow2", null, null, false, false, false, false),
        )
        // Archived command head covers display line 1 only.
        val snapshot = TerminalScreenModel.Snapshot(
            spans, 0, 0, 0L,
            listOf(TerminalScreenModel.Snapshot.CommandRange(1, 2)),
        )
        val model = TerminalCanvasRenderer.LineModel.from(snapshot)

        val renderer = TerminalCanvasRenderer()
        renderer.configure(
            OeLegacyViewStyle.monoTypeface(context), 14f, 0f, 0f,
            0, DraculaPalette.themedForeground(), railColor,
        )
        renderer.setOrigin(10, 10)
        renderer.setRailGeometry(6, 2) // bar occupies x in [2, 4), 6px gap to the text origin

        val bitmap = Bitmap.createBitmap(120, 90, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(background)
        val canvas = Canvas(bitmap)
        canvas.clipRect(0, 0, 120, 90)
        renderer.draw(canvas, model, 0, false, false, 0, 0, snapshot.commandLineRanges())

        val rowHeight = renderer.rowHeightPx()
        val railX = 3 // inside the [2, 4) bar, clear of every text glyph (origin at 10)
        assertEquals(
            "command-head row 1 must carry the accent rail",
            railColor,
            bitmap.getPixel(railX, 10 + rowHeight + 2),
        )
        assertNotEquals(
            "row 0 is not a command head and must stay rail-free",
            railColor,
            bitmap.getPixel(railX, 10 + 2),
        )
        assertNotEquals(
            "row 2 is not a command head and must stay rail-free",
            railColor,
            bitmap.getPixel(railX, 10 + 2 * rowHeight + 2),
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun blockCursorCoversBothColumnsOfWideGlyphAndPreservesTextColor() {
        val model = lineModel("中X")
        val renderer = canvasRenderer()
        val textOnly = render(renderer, model)
        renderer.setCursorStyle(TerminalScreenModel.CursorShape.BLOCK)
        val withCursor = render(renderer, model, cursorShown = true)

        val left = renderer.originXPx()
        val top = renderer.originYPx()
        val bottom = top + renderer.rowHeightPx()
        val step = renderer.cellStepPx()
        val secondColumn = left + (1.5f * step).toInt()
        val nextCell = left + (2.5f * step).toInt()
        assertNotEquals(textOnly.getPixel(secondColumn, bottom - 1), withCursor.getPixel(secondColumn, bottom - 1))
        assertEquals(textOnly.getPixel(nextCell, bottom - 1), withCursor.getPixel(nextCell, bottom - 1))

        var foundGlyph = false
        for (y in top until bottom) {
            for (x in left until left + (2f * step).toInt()) {
                if (textOnly.getPixel(x, y) != Color.WHITE) continue
                foundGlyph = true
                assertEquals("the block tint must preserve the foreground", Color.WHITE, withCursor.getPixel(x, y))
            }
        }
        assertTrue("the fixture must contain a visible glyph", foundGlyph)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun blockCursorIsVisibleOnBothColumnsOfAnInverseWideCell() {
        val screen = TerminalScreenModel(24, 4, false)
        screen.append("\u001b[7m中\u001b[27mX\u001b[2G")
        assertEquals(1, screen.cursorColumn())
        val snapshot = screen.displaySnapshot()
        assertEquals("the display cursor is anchored to the wide glyph", 0, snapshot.cursorOffset)
        val model = TerminalCanvasRenderer.LineModel.from(snapshot)
        val foreground = DraculaPalette.themedBackground()
        val background = DraculaPalette.themedForeground()
        val renderer = canvasRenderer(cursorColor = background)
        renderer.setCursorStyle(CursorShape.BLOCK)
        val textOnly = render(renderer, model, cursorOffset = snapshot.cursorOffset)
        val withCursor = render(renderer, model, cursorShown = true, cursorOffset = snapshot.cursorOffset)

        val left = renderer.originXPx()
        val top = renderer.originYPx()
        val bottom = top + renderer.rowHeightPx()
        val step = renderer.cellStepPx()
        val damage = Rect()
        assertTrue(renderer.cursorRect(model, snapshot.cursorOffset, damage))
        assertEquals(Rect(left, top, ceil(left + 2f * step).toInt(), bottom), damage)
        for (column in 0..1) {
            val x = left + ((column + 0.5f) * step).toInt()
            assertEquals(background, textOnly.getPixel(x, bottom - 1))
            val tint = withCursor.getPixel(x, bottom - 1)
            assertTrue("the block must contrast with the inverse background on column $column",
                ColorUtils.calculateContrast(tint, background) > 1.4)
            assertNotEquals("the block fill stays translucent", foreground, tint)
        }
        val nextCell = left + (2.5f * step).toInt()
        assertEquals(textOnly.getPixel(nextCell, bottom - 1), withCursor.getPixel(nextCell, bottom - 1))

        var foundGlyph = false
        for (y in top until bottom) {
            for (x in left until damage.right) {
                if (textOnly.getPixel(x, y) != foreground) continue
                foundGlyph = true
                assertEquals("the inverse glyph stays above the cursor wash", foreground, withCursor.getPixel(x, y))
            }
        }
        assertTrue("the fixture must contain a visible inverse glyph", foundGlyph)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun handleAnchorUsesTheLastSelectedRowForAnExclusiveEndAfterNewline() {
        val model = lineModel("中👩‍💻\n\nnext")
        val renderer = canvasRenderer()
        renderer.setSelectionHandleGeometry(4f, 2f, 5f, 2f)
        val anchor = PointF()
        val firstRowBottom = renderer.originYPx() + renderer.rowHeightPx()

        assertTrue(renderer.selectionHandleAnchor(model, model.lineStart(1), false, anchor))
        assertEquals(renderer.originXPx() + 4f * renderer.cellStepPx(), anchor.x, 0.001f)
        assertEquals(firstRowBottom + 6f, anchor.y, 0.001f)

        assertTrue(renderer.selectionHandleAnchor(model, model.lineStart(1), true, anchor))
        assertEquals(renderer.originXPx().toFloat(), anchor.x, 0.001f)
        assertEquals(firstRowBottom + renderer.rowHeightPx() + 6f, anchor.y, 0.001f)

        assertTrue(renderer.selectionHandleAnchor(model, model.lineStart(2), false, anchor))
        assertEquals(renderer.originXPx().toFloat(), anchor.x, 0.001f)
        assertEquals(firstRowBottom + renderer.rowHeightPx() + 6f, anchor.y, 0.001f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shapeDamageContainsPaintAndDefaultsToTheBar() {
        val model = lineModel("中 ")
        val renderer = canvasRenderer(lineSpacingExtraPx = 22f)
        val textOnly = render(renderer, model)
        val left = renderer.originXPx()
        val top = renderer.originYPx()
        val rowHeight = renderer.rowHeightPx()
        val bottom = top + rowHeight
        val step = renderer.cellStepPx()
        val bar = Rect(left, top, left + 2, bottom)
        val expectedBounds = listOf(
            null to bar,
            CursorShape.DEFAULT to bar,
            CursorShape.BAR to bar,
            CursorShape.UNDERLINE to Rect(left, floor(bottom - rowHeight * 0.1f).toInt(),
                ceil(left + 2f * step).toInt(), bottom),
            CursorShape.BLOCK to Rect(left, top, ceil(left + 2f * step).toInt(), bottom),
        )

        for ((shape, expected) in expectedBounds) {
            renderer.setCursorStyle(shape)
            val damage = Rect()
            assertTrue(renderer.cursorRect(model, 0, damage))
            assertEquals(shape.toString(), expected, damage)

            val withCursor = render(renderer, model, cursorShown = true)
            val painted = Rect()
            for (y in 0 until withCursor.height) {
                for (x in 0 until withCursor.width) {
                    if (withCursor.getPixel(x, y) != textOnly.getPixel(x, y)) painted.union(x, y, x + 1, y + 1)
                }
            }
            assertTrue("$shape must paint inside its damage rect", !painted.isEmpty && damage.contains(painted))
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun drawsTheNewlineEndHandleWhenOnlyItsLowerRowIsVisible() {
        val model = lineModel("中A\nnext")
        val renderer = canvasRenderer()
        renderer.setSelectionHandleGeometry(4f, 2f, 5f, 0f)
        val firstRowBottom = renderer.originYPx() + renderer.rowHeightPx()
        val endX = (renderer.originXPx() + 3f * renderer.cellStepPx()).toInt()
        val viewport = Rect(endX, firstRowBottom + 1, endX + 4, firstRowBottom + 6)
        val bitmap = render(renderer, model, selectionEnd = model.lineStart(1), clip = viewport)

        assertEquals(1, renderer.lastDrawnRowCount)
        assertEquals(0xFFBD93F9.toInt(), bitmap.getPixel(endX + 1, firstRowBottom + 4))
        assertEquals(Color.BLACK, bitmap.getPixel(endX - 1, firstRowBottom + 4))
        assertEquals(Color.BLACK, bitmap.getPixel(endX + 1, firstRowBottom + 6))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun visibleStyledRowSendsBoundedTextToCanvasAfterLongHistory() {
        val historyRows = 2_000
        val spans = listOf(
            TerminalSpan("an offscreen scrollback row with plenty of text\n".repeat(historyRows),
                Color.WHITE, null, false, false, false, false),
            TerminalSpan("中", Color.RED, null, false, false, false, false),
            TerminalSpan("👩‍💻", Color.GREEN, null, false, false, false, false),
            TerminalSpan("A", Color.BLUE, null, false, false, true, false),
            TerminalSpan("\nnext offscreen row", Color.WHITE, null, false, false, false, false),
        )
        val snapshot = TerminalScreenModel.Snapshot(spans, 0, 0, 0L)
        val model = TerminalCanvasRenderer.LineModel.from(snapshot)
        val renderer = canvasRenderer()
        val rowHeight = renderer.rowHeightPx()
        val visibleTop = renderer.originYPx() + historyRows * rowHeight
        val bitmap = Bitmap.createBitmap(180, rowHeight, Bitmap.Config.ARGB_8888)
        val canvas = TextRecordingCanvas(bitmap)
        canvas.translate(0f, -visibleTop.toFloat())

        renderer.draw(canvas, model, 0, false, false, 0, 0, emptyList())

        assertEquals(
            listOf(
                DrawnRun("中", Color.RED, false),
                DrawnRun("👩‍💻", Color.GREEN, false),
                DrawnRun("A", Color.BLUE, true),
            ),
            canvas.runs,
        )
        val largestTextInput = canvas.textInputSizes.max()
        assertTrue("Canvas received $largestTextInput UTF-16 units for a single short row", largestTextInput <= 256)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun hardwareScrollBatchesRowsIntoReusableTilesAndDiscardsOnClear() {
        val text = buildString {
            for (row in 0 until 400) {
                append("scrollback ").append(row).append(" abcdefghijklmnopqrstuvwxyz\n")
            }
        }
        val model = lineModel(text)
        val renderer = canvasRenderer()
        val rowHeight = renderer.rowHeightPx()
        var immediateTextDraws = 0

        fun drawViewport(firstRow: Int, visibleRows: Int = 48): List<RenderNode> {
            val nodes = mutableListOf<RenderNode>()
            val bitmap = Bitmap.createBitmap(180, visibleRows * rowHeight, Bitmap.Config.ARGB_8888)
            val canvas = object : Canvas(bitmap) {
                override fun isHardwareAccelerated(): Boolean = true

                override fun drawRenderNode(renderNode: RenderNode) {
                    assertTrue(renderNode.hasDisplayList())
                    nodes += renderNode
                }

                override fun drawText(text: CharArray, index: Int, count: Int, x: Float, y: Float, paint: Paint) {
                    immediateTextDraws++
                    super.drawText(text, index, count, x, y, paint)
                }

                override fun drawGlyphs(
                    glyphIds: IntArray,
                    glyphIdOffset: Int,
                    positions: FloatArray,
                    positionOffset: Int,
                    glyphCount: Int,
                    font: android.graphics.fonts.Font,
                    paint: Paint,
                ) {
                    immediateTextDraws++
                    super.drawGlyphs(glyphIds, glyphIdOffset, positions, positionOffset, glyphCount, font, paint)
                }
            }
            canvas.translate(0f, -(renderer.originYPx() + firstRow * rowHeight).toFloat())
            renderer.draw(canvas, model, 0, false, false, 0, 0, emptyList())
            assertEquals(visibleRows, renderer.lastDrawnRowCount)
            return nodes
        }

        // First static frame paints directly without recording display lists.
        assertTrue(drawViewport(350).isEmpty())
        assertTrue("The initial viewport must paint text directly", immediateTextDraws > 0)

        // Scrolling across 48 visible rows batches glyphs into 12-13 4-row tiles (not 48 nodes).
        val nearBottom = drawViewport(340)
        assertTrue("Expected 12..13 tile RenderNodes for 48 rows, got ${nearBottom.size}",
            nearBottom.size in 12..13)
        assertEquals(nearBottom, drawViewport(340))

        // Scrolling > 200 rows away and returning still reuses the exact cached tile RenderNodes.
        val higher = drawViewport(60)
        assertTrue(higher.size in 12..13)
        val returned = drawViewport(340)
        assertEquals(nearBottom, returned)

        // Discarding one tile's display list transparently rebuilds only that tile.
        returned[0].discardDisplayList()
        val recovered = drawViewport(340)
        assertNotSame(returned[0], recovered[0])
        assertSame(returned[1], recovered[1])

        // Clearing line plans immediately discards native display lists to bound native memory.
        renderer.clearLinePlans()
        for (node in recovered) {
            assertTrue("Expected tile display list to be discarded on clear", !node.hasDisplayList())
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun hardwareScrollTilesPreserveBackgroundRunsOnCacheHit() {
        val spans = listOf(
            TerminalSpan("row0\nrow1\n", Color.WHITE, null, false, false, false, false),
            TerminalSpan("BG", Color.BLACK, Color.YELLOW, false, false, false, false),
            TerminalSpan("\nrow3\nrow4", Color.WHITE, null, false, false, false, false),
        )
        val model = TerminalCanvasRenderer.LineModel.from(TerminalScreenModel.Snapshot(spans, 0, 0, 0L))
        val renderer = canvasRenderer()
        val rowHeight = renderer.rowHeightPx()

        fun drawAt(firstRow: Int): Pair<List<Int>, Int> {
            val bgColors = mutableListOf<Int>()
            var tileNodes = 0
            val bitmap = Bitmap.createBitmap(180, 3 * rowHeight, Bitmap.Config.ARGB_8888)
            val canvas = object : Canvas(bitmap) {
                override fun isHardwareAccelerated(): Boolean = true

                override fun drawRect(left: Float, top: Float, right: Float, bottom: Float, paint: Paint) {
                    bgColors += paint.color
                    super.drawRect(left, top, right, bottom, paint)
                }

                override fun drawRenderNode(renderNode: RenderNode) {
                    assertTrue(renderNode.hasDisplayList())
                    tileNodes++
                }
            }
            canvas.translate(0f, -(renderer.originYPx() + firstRow * rowHeight).toFloat())
            renderer.draw(canvas, model, 0, false, false, 0, 0, emptyList())
            return bgColors to tileNodes
        }

        drawAt(0)
        val (firstScrollBg, firstTiles) = drawAt(1)
        val (cachedHitBg, cachedTiles) = drawAt(1)
        assertEquals(1, firstTiles)
        assertEquals(1, cachedTiles)
        assertTrue(firstScrollBg.contains(Color.YELLOW))
        assertTrue(cachedHitBg.contains(Color.YELLOW))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun hardwareScrollWithOnlyBottomMarginHandleVisibleDoesNotHangOrAllocateTiles() {
        val model = lineModel("first\nsecond\nthird")
        val renderer = canvasRenderer()
        renderer.setSelectionHandleGeometry(4f, 2f, 5f, 0f)
        val rowHeight = renderer.rowHeightPx()

        fun drawAt(clipTop: Int, clipBottom: Int, selecting: Boolean): Int {
            var tileNodes = 0
            val bitmap = Bitmap.createBitmap(180, (clipBottom - clipTop).coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val canvas = object : Canvas(bitmap) {
                override fun isHardwareAccelerated(): Boolean = true

                override fun drawRenderNode(renderNode: RenderNode) {
                    tileNodes++
                }
            }
            canvas.translate(0f, -clipTop.toFloat())
            renderer.draw(canvas, model, 0, false, selecting, 0, model.text.length, emptyList())
            return tileNodes
        }

        val origin = renderer.originYPx()
        drawAt(origin, origin + rowHeight, false)
        assertTrue(drawAt(origin + rowHeight, origin + 2 * rowHeight, false) > 0)

        // Clip strictly below contentBottom so visibleRowRange returns {0, -1} while showHandles=true.
        val contentBottom = origin + model.lineCount * rowHeight
        val marginTiles = drawAt(contentBottom + 1, contentBottom + 10, true)
        assertEquals(0, marginTiles)
        assertEquals(0, renderer.lastDrawnRowCount)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun asciiGlyphFastPathHitsDrawGlyphsAndMatchesDrawTextWithLetterSpacing() {
        val spans = listOf(
            TerminalSpan("hello ", Color.WHITE, null, false, false, false, false),
            TerminalSpan("under", Color.BLUE, null, false, false, true, false),
            TerminalSpan(" 中", Color.RED, null, false, false, false, false),
        )
        val model = TerminalCanvasRenderer.LineModel.from(TerminalScreenModel.Snapshot(spans, 0, 0, 0L))
        val renderer = TerminalCanvasRenderer().apply {
            configure(Typeface.MONOSPACE, 20f, 0.25f, 0f,
                0xFF534682.toInt(), 0xFF58BDF4.toInt(), 0xFFBD93F9.toInt())
            setOrigin(16, 8)
        }
        val height = renderer.contentHeightPx(model.lineCount)
        val bitmap = Bitmap.createBitmap(360, height, Bitmap.Config.ARGB_8888)
        var glyphCalls = 0
        var textCalls = 0
        val canvas = object : Canvas(bitmap) {
            override fun drawGlyphs(
                glyphIds: IntArray,
                glyphIdOffset: Int,
                positions: FloatArray,
                positionOffset: Int,
                glyphCount: Int,
                font: android.graphics.fonts.Font,
                paint: Paint,
            ) {
                glyphCalls++
                // Non-zero letterSpacing must preserve positive shaped X offset on glyph 0.
                assertTrue("Expected positive letterSpacing glyph offset", positions[positionOffset] > renderer.originXPx())
                super.drawGlyphs(glyphIds, glyphIdOffset, positions, positionOffset, glyphCount, font, paint)
            }

            override fun drawText(text: CharArray, index: Int, count: Int, x: Float, y: Float, paint: Paint) {
                textCalls++
                super.drawText(text, index, count, x, y, paint)
            }
        }
        renderer.draw(canvas, model, 0, false, false, 0, 0, emptyList())
        assertEquals(1, glyphCalls)
        assertEquals(2, textCalls) // underlined "under" and CJK "中"
    }

    private data class DrawnRun(val text: String, val color: Int, val underlined: Boolean)

    private class TextRecordingCanvas(bitmap: Bitmap) : Canvas(bitmap) {
        val runs = mutableListOf<DrawnRun>()
        val textInputSizes = mutableListOf<Int>()

        override fun drawText(text: String, start: Int, end: Int, x: Float, y: Float, paint: Paint) {
            runs += DrawnRun(text.substring(start, end), paint.color, paint.isUnderlineText)
            textInputSizes += text.length
            super.drawText(text, start, end, x, y, paint)
        }

        override fun drawText(text: CharArray, index: Int, count: Int, x: Float, y: Float, paint: Paint) {
            runs += DrawnRun(String(text, index, count), paint.color, paint.isUnderlineText)
            textInputSizes += text.size
            super.drawText(text, index, count, x, y, paint)
        }
    }

    private fun canvasRenderer(
        lineSpacingExtraPx: Float = 0f,
        cursorColor: Int = 0xFF58BDF4.toInt(),
    ) = TerminalCanvasRenderer().apply {
        configure(Typeface.MONOSPACE, 20f, 0f, lineSpacingExtraPx,
            0xFF534682.toInt(), cursorColor, 0xFFBD93F9.toInt())
        setOrigin(16, 8)
    }

    private fun lineModel(text: String): TerminalCanvasRenderer.LineModel {
        val spans = listOf(TerminalSpan(text, Color.WHITE, null, false, false, false, false))
        return TerminalCanvasRenderer.LineModel.from(TerminalScreenModel.Snapshot(spans, 0, 0, 0L))
    }

    private fun render(
        renderer: TerminalCanvasRenderer,
        model: TerminalCanvasRenderer.LineModel,
        cursorShown: Boolean = false,
        selectionEnd: Int = 0,
        clip: Rect? = null,
        cursorOffset: Int = 0,
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(180, renderer.contentHeightPx(model.lineCount), Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLACK)
        val canvas = Canvas(bitmap)
        if (clip != null) canvas.clipRect(clip)
        renderer.draw(canvas, model, cursorOffset, cursorShown, selectionEnd > 0, 0, selectionEnd, emptyList())
        return bitmap
    }
}
