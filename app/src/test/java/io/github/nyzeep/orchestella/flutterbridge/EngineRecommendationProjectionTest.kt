package io.github.nyzeep.orchestella.flutterbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineRecommendationProjectionTest {

    @Test
    fun publicReleaseWithBundledUmlRecommendsQemuAndDisclosesQaGate() {
        val (title, detail) = AndroidWorkspaceHostPort.projectRecommendationSummary(
            isolatedQa = false,
            umlFastBundled = true,
        )
        assertEquals("当前环境推荐 · QEMU 兼容档", title)
        assertTrue(detail!!.contains("发行版目录"))

        val projection = AndroidWorkspaceHostPort.projectEngineCapabilities(
            isolatedQa = false,
            umlFastBundled = true,
            umlFullBundled = false,
            pvmLabel = "默认关闭",
            pvmDetail = "pVM detail",
        )
        assertEquals("qemu", projection.recommendedEngineId)
        assertEquals("QEMU 兼容档", projection.recommendedEngineLabel)
        assertEquals(listOf("qemu", "uml_fast", "uml_full", "avf"), projection.engines.map { it.engineId })

        val qemu = projection.engines.first { it.engineId == "qemu" }
        assertTrue(qemu.available)
        assertTrue(qemu.recommended)

        val umlFast = projection.engines.first { it.engineId == "uml_fast" }
        assertFalse(umlFast.available)
        assertFalse(umlFast.recommended)
        assertEquals("已内置载荷 · 暂限 QA 新建", umlFast.statusLabel)
        assertTrue(umlFast.detail.contains("QEMU"))

        val umlFull = projection.engines.first { it.engineId == "uml_full" }
        assertFalse(umlFull.available)
        assertFalse(umlFull.recommended)
        assertEquals("未启用", umlFull.statusLabel)

        val avf = projection.engines.first { it.engineId == "avf" }
        assertFalse(avf.available)
        assertFalse(avf.recommended)
    }

    @Test
    fun publicBuildWithoutBundledUmlMarksUmlFastUnpackaged() {
        val projection = AndroidWorkspaceHostPort.projectEngineCapabilities(
            isolatedQa = false,
            umlFastBundled = false,
            umlFullBundled = true,
            pvmLabel = "默认关闭",
            pvmDetail = "pVM detail",
        )
        assertEquals("qemu", projection.recommendedEngineId)
        assertEquals("QEMU 兼容档", projection.recommendedEngineLabel)
        val umlFast = projection.engines.first { it.engineId == "uml_fast" }
        assertFalse(umlFast.available)
        assertFalse(umlFast.recommended)
        assertEquals("当前通道未打包", umlFast.statusLabel)
        val umlFull = projection.engines.first { it.engineId == "uml_full" }
        assertFalse(umlFull.available)
        assertFalse(umlFull.recommended)
    }

    @Test
    fun isolatedQaWithBundledUmlFastRecommendsUmlFast() {
        val (title, detail) = AndroidWorkspaceHostPort.projectRecommendationSummary(
            isolatedQa = true,
            umlFastBundled = true,
        )
        assertEquals("当前环境推荐 · UML 快速档", title)
        assertTrue(detail!!.contains("隔离 QA"))

        val projection = AndroidWorkspaceHostPort.projectEngineCapabilities(
            isolatedQa = true,
            umlFastBundled = true,
            umlFullBundled = false,
            pvmLabel = "默认关闭",
            pvmDetail = "pVM detail",
        )
        assertEquals("uml_fast", projection.recommendedEngineId)
        assertEquals("UML 快速档", projection.recommendedEngineLabel)
        assertEquals(listOf("uml_fast", "uml_full", "qemu", "avf"), projection.engines.map { it.engineId })

        val umlFast = projection.engines.first { it.engineId == "uml_fast" }
        assertTrue(umlFast.available)
        assertTrue(umlFast.recommended)
        assertEquals("隔离通道可用", umlFast.statusLabel)

        val qemu = projection.engines.first { it.engineId == "qemu" }
        assertTrue(qemu.available)
        assertFalse(qemu.recommended)
    }

    @Test
    fun isolatedQaWithOnlyFullProfileRecommendsUmlFull() {
        val projection = AndroidWorkspaceHostPort.projectEngineCapabilities(
            isolatedQa = true,
            umlFastBundled = false,
            umlFullBundled = true,
            pvmLabel = "默认关闭",
            pvmDetail = "pVM detail",
        )
        assertEquals("uml_full", projection.recommendedEngineId)
        assertEquals("UML 完整档", projection.recommendedEngineLabel)

        val umlFull = projection.engines.first { it.engineId == "uml_full" }
        assertTrue(umlFull.available)
        assertTrue(umlFull.recommended)
        assertEquals("隔离通道可用", umlFull.statusLabel)
    }
}
