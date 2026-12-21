package io.github.nyzeep.orchestella.ui.screens.theme

/** Native material checks exercise every supported corner and accent combination. */
object ThemeStudioSpec {
    val cornerOptions = listOf(8, 12, 16, 20, 24)
    val accentSwatches: List<Int> = listOf(
        0xFFBD93F9.toInt(), 0xFF8BE9FD.toInt(), 0xFFFF79C6.toInt(), 0xFF50FA7B.toInt(),
        0xFF61AFEF.toInt(), 0xFFFE8019.toInt(), 0xFFF1FA8C.toInt(), 0xFFFF5555.toInt(),
    )
}
