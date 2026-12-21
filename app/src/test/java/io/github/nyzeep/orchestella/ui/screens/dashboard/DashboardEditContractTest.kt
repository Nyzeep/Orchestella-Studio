package io.github.nyzeep.orchestella.ui.screens.dashboard

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.VectorGroup
import androidx.compose.ui.graphics.vector.VectorNode
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.unit.dp
import io.github.nyzeep.orchestella.ui.design.tokens.OeMotion
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3Icons
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The motion tokens and native icon set are shared beyond the workstation. */
class DashboardEditContractTest {

    @Test
    fun editMotionTokensMatchTheTicketSpec() {
        // 工单参考规格：摆动 ±0.7° / ±1.25dp / 3600ms；让位 260ms；
        // 出现 200ms scale 0.92→1；拖起 scale 1.03（delta 0.03）。
        assertEquals(0.7f, OeMotion.EDIT_WIGGLE_ROTATION_DEG, 0.0001f)
        assertEquals(1.25f, OeMotion.EDIT_WIGGLE_SHIFT_DP, 0.0001f)
        assertEquals(3600, OeMotion.EDIT_WIGGLE_PERIOD_MS)
        assertEquals(600, OeMotion.EDIT_WIGGLE_PHASE_STEP_MS)
        assertEquals(260, OeMotion.EDIT_REORDER_SETTLE_MS)
        assertEquals(200, OeMotion.EDIT_APPEAR_MS)
        assertEquals(0.92f, OeMotion.EDIT_APPEAR_SCALE_FROM, 0.0001f)
        assertEquals(0.03f, OeMotion.EDIT_DRAG_LIFT_SCALE_DELTA, 0.0001f)
    }

    @Test
    fun editGlyphsFollowTheOe3LineFamilyRules() {
        listOf(Oe3Icons.Edit, Oe3Icons.Check, Oe3Icons.Remove).forEach { icon ->
            val paths = pathsOf(icon)
            assertEquals("${icon.name} must be one path", 1, paths.size)
            val path = paths.single()
            assertEquals("${icon.name} must not fill", null, path.fill)
            assertEquals("${icon.name} must be paint-any-colour black", Color.Black, (path.stroke as SolidColor).value)
            assertEquals("${icon.name} line weight", 1.75f, path.strokeLineWidth, 0.0001f)
            assertEquals("${icon.name} cap", StrokeCap.Round, path.strokeLineCap)
            assertEquals("${icon.name} join", StrokeJoin.Round, path.strokeLineJoin)
            assertEquals("${icon.name} viewport width", 24f, icon.viewportWidth, 0.0001f)
            assertEquals("${icon.name} viewport height", 24f, icon.viewportHeight, 0.0001f)
            assertEquals("${icon.name} default size", 24.dp, icon.defaultWidth)
        }
    }

    @Test
    fun editGlyphsStayOutOfThePinnedActionLists() {
        // 图标板金样只钉 navigation/actions 两张列表；编辑态字形独立存在，
        // 不挤进任何会触发共享金样重录的集合。
        val names = (Oe3Icons.navigation + Oe3Icons.actions).map { it.name }
        assertFalse(names.contains("Oe3.Edit"))
        assertFalse(names.contains("Oe3.Check"))
        assertFalse(names.contains("Oe3.Remove"))
    }

    private fun pathsOf(icon: androidx.compose.ui.graphics.vector.ImageVector): List<VectorPath> =
        pathsOf(icon.root)

    private fun pathsOf(group: VectorGroup): List<VectorPath> {
        val result = mutableListOf<VectorPath>()
        for (node: VectorNode in group) {
            when (node) {
                is VectorPath -> result += node
                is VectorGroup -> result += pathsOf(node)
            }
        }
        return result
    }
}
