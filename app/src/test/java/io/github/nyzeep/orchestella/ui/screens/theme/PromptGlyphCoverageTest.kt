package io.github.nyzeep.orchestella.ui.screens.theme

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * The two glyphs the guest prompt prints must exist in the bundled JetBrains
 * Mono, not only in an OEM fallback chain that a minimal emulator image may not
 * ship: `❯` (U+276F) opens the second prompt line and `✗` (U+2717) marks a
 * non-zero exit status in `guest-assets/shell/orchestella-prompt.sh`.
 *
 * This is a plain JVM test on purpose: instead of asking Android to shape text
 * (which silently substitutes another font), it parses the TrueType `cmap` table
 * of the shipped `.ttf` files, so a missing glyph points straight at the font.
 */
class PromptGlyphCoverageTest {

    @Test
    fun promptArrowGlyphIsBundledWithTheFont() {
        assertGlyphBundled(ARROW, "❯", "提示符第二行的箭头")
    }

    /**
     * The prompt marks a non-zero exit with U+2717 BALLOT X, chosen over the
     * heavier U+2718 because JetBrains Mono NL ships the former and not the
     * latter: printing U+2718 would fall back to an OEM font and break the
     * monospace grid the whole prompt relies on.
     */
    @Test
    fun exitStatusGlyphIsBundledWithTheFont() {
        assertGlyphBundled(CROSS, "✗", "非零退出码标记")
    }

    @Test
    fun pathFoldingEllipsisGlyphIsBundledWithTheFont() {
        assertGlyphBundled(ELLIPSIS, "…", "长路径折叠省略号")
    }

    private fun assertGlyphBundled(codePoint: Int, symbol: String, usage: String) {
        val missing = BUNDLED_FONTS.filterNot { hasGlyph(it, codePoint) }
        assertTrue(
            "捆绑字体缺少 U+${hex(codePoint)}（$symbol），$usage 会退化为豆腐块。" +
                " 缺失文件：${missing.joinToString()}." +
                " 请换用覆盖该字形的捆绑字体，或改写提示符改用字体已有的等价符号。",
            missing.isEmpty(),
        )
    }

    private fun hasGlyph(fontName: String, codePoint: Int): Boolean =
        cmapSubtables(bundledFont(fontName)).any { it.glyphFor(codePoint) != 0 }

    /**
     * Tests run with the module directory or the repository root as the working
     * directory (IDE vs. `./gradlew :app:...`), so both roots are accepted — the
     * same convention as `GuestShellAssetsPackagingTest`.
     */
    private fun bundledFont(name: String): File {
        val candidates = listOf(
            File("src/main/res/font/$name"),
            File("app/src/main/res/font/$name"),
            File("../app/src/main/res/font/$name"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertNotNull(
            "Bundled font not found from ${File(".").absolutePath}: " +
                candidates.joinToString { it.path },
            found,
        )
        return found!!
    }

    // ---- Minimal TrueType `cmap` reader --------------------------------------
    // Only what a coverage assertion needs: the table directory, then the two
    // sub-table formats the bundled fonts actually ship (4 = BMP segments,
    // 12 = segmented full Unicode). Anything else is ignored.

    /** A parsed `cmap` sub-table; returns 0 when it has no glyph for a code point. */
    private fun interface CmapSubtable {
        fun glyphFor(codePoint: Int): Int
    }

    private fun cmapSubtables(font: File): List<CmapSubtable> {
        val buffer = ByteBuffer.wrap(font.readBytes()).order(ByteOrder.BIG_ENDIAN)

        // Offset table: sfnt version, table count, then 16-byte table records.
        val sfntVersion = buffer.getInt(0)
        assertTrue(
            "Unsupported font container 0x${hexInt(sfntVersion)} in ${font.name}: " +
                "expected TrueType outlines (0x00010000 or 'true')",
            sfntVersion == SFNT_TRUETYPE || sfntVersion == TAG_TRUE,
        )
        val tableCount = buffer.u16(4)
        var cmapOffset = -1
        for (index in 0 until tableCount) {
            val record = TABLE_DIRECTORY_OFFSET + index * TABLE_RECORD_SIZE
            if (buffer.getInt(record) == TAG_CMAP) {
                // Table record: tag(4) checksum(4) offset(4) length(4).
                cmapOffset = buffer.getInt(record + 8)
            }
        }
        assertTrue("${font.name} has no cmap table", cmapOffset >= 0)

        // cmap header: version(2) numTables(2), then 8-byte encoding records.
        val encodingCount = buffer.u16(cmapOffset + 2)
        return (0 until encodingCount).mapNotNull { index ->
            val record = cmapOffset + 4 + index * ENCODING_RECORD_SIZE
            val subtableOffset = cmapOffset + buffer.getInt(record + 4)
            when (buffer.u16(subtableOffset)) {
                FORMAT_4 -> format4Lookup(buffer, subtableOffset)
                FORMAT_12 -> format12Lookup(buffer, subtableOffset)
                else -> null
            }
        }
    }

    /** Format 4: arrays of 16-bit segments covering the BMP only. */
    private fun format4Lookup(buffer: ByteBuffer, start: Int): CmapSubtable {
        val segCount = buffer.u16(start + 6) / 2
        val endCodes = start + 14
        val startCodes = endCodes + segCount * 2 + 2 // skips the reservedPad field
        val idDeltas = startCodes + segCount * 2
        val idRangeOffsets = idDeltas + segCount * 2

        return CmapSubtable { codePoint ->
            var glyph = 0
            if (codePoint in 0..0xFFFF) {
                for (segment in 0 until segCount) {
                    // Segments are sorted, so the first endCode >= codePoint wins.
                    if (codePoint > buffer.u16(endCodes + segment * 2)) continue
                    val firstCode = buffer.u16(startCodes + segment * 2)
                    if (codePoint < firstCode) break
                    val delta = buffer.u16(idDeltas + segment * 2)
                    val rangeOffset = buffer.u16(idRangeOffsets + segment * 2)
                    glyph = if (rangeOffset == 0) {
                        (codePoint + delta) and 0xFFFF
                    } else {
                        // offsets are byte offsets from this idRangeOffset slot itself.
                        val glyphIndexAddress =
                            idRangeOffsets + segment * 2 + rangeOffset + (codePoint - firstCode) * 2
                        val raw = buffer.u16(glyphIndexAddress)
                        if (raw == 0) 0 else (raw + delta) and 0xFFFF
                    }
                    break
                }
            }
            glyph
        }
    }

    /** Format 12: sorted (start, end, startGlyphId) groups over the whole range. */
    private fun format12Lookup(buffer: ByteBuffer, start: Int): CmapSubtable {
        val groupCount = buffer.getInt(start + 12)
        return CmapSubtable { codePoint ->
            var glyph = 0
            var low = 0
            var high = groupCount - 1
            while (low <= high) {
                val mid = (low + high) ushr 1
                val group = start + 16 + mid * 12
                val firstCode = buffer.getInt(group)
                val lastCode = buffer.getInt(group + 4)
                when {
                    codePoint < firstCode -> high = mid - 1
                    codePoint > lastCode -> low = mid + 1
                    else -> {
                        glyph = buffer.getInt(group + 8) + (codePoint - firstCode)
                        break
                    }
                }
            }
            glyph
        }
    }

    private fun ByteBuffer.u16(offset: Int): Int = getShort(offset).toInt() and 0xFFFF

    private fun hex(codePoint: Int): String =
        hexInt(codePoint).uppercase(Locale.ROOT).padStart(4, '0')

    private fun hexInt(value: Int): String = Integer.toHexString(value)

    private companion object {
        val BUNDLED_FONTS = listOf("jetbrains_mono_regular.ttf", "jetbrains_mono_bold.ttf")

        const val ARROW = 0x276F // ❯
        const val CROSS = 0x2717 // ✗
        const val ELLIPSIS = 0x2026 // …

        const val SFNT_TRUETYPE = 0x00010000
        const val TAG_TRUE = 0x74727565 // 'true'
        const val TAG_CMAP = 0x636D6170 // 'cmap'

        const val TABLE_DIRECTORY_OFFSET = 12
        const val TABLE_RECORD_SIZE = 16
        const val ENCODING_RECORD_SIZE = 8
        const val FORMAT_4 = 4
        const val FORMAT_12 = 12
    }
}
