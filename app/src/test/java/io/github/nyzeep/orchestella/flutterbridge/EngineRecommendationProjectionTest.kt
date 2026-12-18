package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.StandaloneUmlPreflightProbe.InstalledProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineRecommendationProjectionTest {

    @Test
    fun explicitUmlArchiveKeepsItsProfileOnlyWhenTheSameHostAndDistroCanRunIt() {
        val both = InstalledProfiles(null, true, true)
        fun blocker(profile: String?, id: String, assets: InstalledProfiles = both, size: Long = 4096L) =
            AndroidWorkspaceHostPort.umlProfileBlocker(profile, id, assets, size)
        assertEquals(null, blocker(null, "alpine"))
        assertEquals(null, blocker("fast-up-arm64", "alpine"))
        for (id in listOf("debian", "ubuntu")) {
            assertEquals(null, blocker("full-smp-arm64", id))
            assertTrue(blocker("fast-up-arm64", id)!!.contains("发行版"))
            assertTrue(blocker("full-smp-arm64", id, InstalledProfiles(null, true, false))!!.contains("完整档"))
        }
        assertTrue(blocker(null, "alpine", InstalledProfiles(null, false, true))!!.contains("快速档"))
        assertTrue(blocker("future", "alpine")!!.contains("无法识别"))
        assertTrue(blocker("full-smp-arm64", "unknown")!!.contains("发行版"))
        for (size in listOf(-1L, 0L, 16384L)) {
            assertTrue(blocker("fast-up-arm64", "alpine", size = size) != null)
            assertTrue(blocker("full-smp-arm64", "debian", size = size) != null)
        }
    }

    @Test
    fun emulatorOrOldAndroidGetsQemuEvenWhenBothProfilesArePackaged() {
        for (restriction in listOf("需要 ARM64 物理设备", "需要 Android 11（API 30）")) {
            val projection = AndroidWorkspaceHostPort.projectEngineCapabilities(
                true, true, true, "pVM", "", 4096L, hostRestriction = restriction,
            )
            assertEquals("qemu", projection.recommendedEngineId)
            val uml = projection.engines.filter { it.engineId.startsWith("uml") }
            assertTrue(uml.none { it.available })
            assertTrue(uml.all { it.detail.contains(restriction) })
            assertEquals(restriction, AndroidWorkspaceHostPort.umlProfileBlocker(
                "fast-up-arm64", "alpine", InstalledProfiles(restriction, true, true), 4096L,
            ))
        }
    }

    @Test
    fun publicReleaseOn4kRecommendsQemuAndOffersBundledUmlOptIn() {
        val (title, detail) = AndroidWorkspaceHostPort.projectRecommendationSummary(
            isolatedQa = false,
            umlFastBundled = true,
            umlFullBundled = false,
            hostPageSizeBytes = 4096L,
        )
        assertEquals("当前环境推荐 · QEMU 兼容档", title)
        assertTrue(detail!!.contains("Alpine UML 快速档"))

        val (dualTitle, dualDetail) = AndroidWorkspaceHostPort.projectRecommendationSummary(
            isolatedQa = false,
            umlFastBundled = true,
            umlFullBundled = true,
            hostPageSizeBytes = 4096L,
        )
        assertEquals("当前环境推荐 · QEMU 兼容档", dualTitle)
        assertTrue(dualDetail!!.contains("Debian / Ubuntu UML 完整档"))

        val projection = AndroidWorkspaceHostPort.projectEngineCapabilities(
            isolatedQa = false,
            umlFastBundled = true,
            umlFullBundled = false,
            pvmLabel = "默认关闭",
            pvmDetail = "pVM detail",
            hostPageSizeBytes = 4096L,
        )
        assertEquals("qemu", projection.recommendedEngineId)
        assertEquals("QEMU 兼容档", projection.recommendedEngineLabel)
        assertEquals(listOf("qemu", "uml_fast", "uml_full", "avf"), projection.engines.map { it.engineId })

        val qemu = projection.engines.first { it.engineId == "qemu" }
        assertTrue(qemu.available)
        assertTrue(qemu.recommended)

        val umlFast = projection.engines.first { it.engineId == "uml_fast" }
        assertTrue(umlFast.available)
        assertFalse(umlFast.recommended)
        assertEquals("4 KB 设备可选", umlFast.statusLabel)
        assertTrue(umlFast.detail.contains("Alpine"))

        val umlFull = projection.engines.first { it.engineId == "uml_full" }
        assertFalse(umlFull.available)
        assertFalse(umlFull.recommended)
        assertEquals("当前通道未打包", umlFull.statusLabel)

        val avf = projection.engines.first { it.engineId == "avf" }
        assertFalse(avf.available)
        assertFalse(avf.recommended)
    }

    @Test
    fun publicBuildOn4kWithFullProfileBundleOffersFullOptInWhileKeepingQemuDefault() {
        val projection = AndroidWorkspaceHostPort.projectEngineCapabilities(
            isolatedQa = false,
            umlFastBundled = false,
            umlFullBundled = true,
            pvmLabel = "默认关闭",
            pvmDetail = "pVM detail",
            hostPageSizeBytes = 4096L,
        )
        assertEquals("qemu", projection.recommendedEngineId)
        assertEquals("QEMU 兼容档", projection.recommendedEngineLabel)
        val umlFast = projection.engines.first { it.engineId == "uml_fast" }
        assertFalse(umlFast.available)
        assertFalse(umlFast.recommended)
        assertEquals("当前通道未打包", umlFast.statusLabel)
        val umlFull = projection.engines.first { it.engineId == "uml_full" }
        assertTrue(umlFull.available)
        assertFalse(umlFull.recommended)
        assertEquals("4 KB 设备可选", umlFull.statusLabel)
        assertTrue(umlFull.detail.contains("Debian 13"))
        assertTrue(umlFull.detail.contains("Ubuntu 24.04"))
        assertTrue(umlFull.detail.contains("systemd"))
        assertFalse(umlFull.detail.contains("Docker"))
    }

    @Test
    fun publicBuildOn16kHostKeepsAllUmlProfilesFailClosedOnQemu() {
        val (title, detail) = AndroidWorkspaceHostPort.projectRecommendationSummary(
            isolatedQa = false,
            umlFastBundled = true,
            umlFullBundled = true,
            hostPageSizeBytes = 16384L,
        )
        assertEquals("当前环境推荐 · QEMU 兼容档", title)
        assertTrue(detail!!.contains("16 KB"))

        val projection = AndroidWorkspaceHostPort.projectEngineCapabilities(
            isolatedQa = false,
            umlFastBundled = true,
            umlFullBundled = true,
            pvmLabel = "默认关闭",
            pvmDetail = "pVM detail",
            hostPageSizeBytes = 16384L,
        )
        assertEquals("qemu", projection.recommendedEngineId)
        val umlFast = projection.engines.first { it.engineId == "uml_fast" }
        assertFalse(umlFast.available)
        assertFalse(umlFast.recommended)
        assertEquals("待 16 KB 真机验证", umlFast.statusLabel)
        val umlFull = projection.engines.first { it.engineId == "uml_full" }
        assertFalse(umlFull.available)
        assertFalse(umlFull.recommended)
        assertEquals("待 16 KB 真机验证", umlFull.statusLabel)
    }

    @Test
    fun missingOrUnsupportedPageSizeDoesNotOfferUmlEvenInQa() {
        for (isolatedQa in listOf(false, true)) {
            for (pageSize in listOf(-1L, 0L, 2048L, 8192L)) {
                val (title, detail) = AndroidWorkspaceHostPort.projectRecommendationSummary(
                    isolatedQa = isolatedQa,
                    umlFastBundled = true,
                    umlFullBundled = true,
                    hostPageSizeBytes = pageSize,
                )
                assertEquals("当前环境推荐 · QEMU 兼容档", title)
                assertTrue(detail!!.contains(if (pageSize <= 0) "无法读取宿主页大小" else "不支持"))
                assertFalse(detail.contains("0 KB"))

                val projection = AndroidWorkspaceHostPort.projectEngineCapabilities(
                    isolatedQa = isolatedQa,
                    umlFastBundled = true,
                    umlFullBundled = true,
                    pvmLabel = "默认关闭",
                    pvmDetail = "pVM detail",
                    hostPageSizeBytes = pageSize,
                )
                assertEquals("qemu", projection.recommendedEngineId)
                for (entry in projection.engines.filter { it.engineId.startsWith("uml_") }) {
                    assertFalse(entry.available)
                    assertFalse(entry.recommended)
                    assertEquals(if (pageSize <= 0) "宿主页大小未知" else "不支持此宿主页大小", entry.statusLabel)
                }
            }
        }
    }

    @Test
    fun isolated16kIsNotOfferedByOrdinaryEngineUi() {
        val (_, detail) = AndroidWorkspaceHostPort.projectRecommendationSummary(
            isolatedQa = true,
            umlFastBundled = true,
            umlFullBundled = true,
            hostPageSizeBytes = 16384L,
        )
        assertTrue(detail!!.contains("16 KB"))
        assertTrue(detail.contains("尚未通过 UML 真机验证"))
        val projection = AndroidWorkspaceHostPort.projectEngineCapabilities(
            isolatedQa = true,
            umlFastBundled = true,
            umlFullBundled = true,
            pvmLabel = "默认关闭",
            pvmDetail = "pVM detail",
            hostPageSizeBytes = 16384L,
        )
        assertEquals("qemu", projection.recommendedEngineId)
        for (entry in projection.engines.filter { it.engineId.startsWith("uml_") }) {
            assertFalse(entry.available)
            assertFalse(entry.recommended)
            assertEquals("待 16 KB 真机验证", entry.statusLabel)
        }
    }

    @Test
    fun isolatedQaWithBundledUmlFastRecommendsUmlFast() {
        val (title, detail) = AndroidWorkspaceHostPort.projectRecommendationSummary(
            isolatedQa = true,
            umlFastBundled = true,
            hostPageSizeBytes = 4096L,
        )
        assertEquals("当前环境推荐 · UML 快速档", title)
        assertTrue(detail!!.contains("隔离 QA"))

        val projection = AndroidWorkspaceHostPort.projectEngineCapabilities(
            isolatedQa = true,
            umlFastBundled = true,
            umlFullBundled = false,
            pvmLabel = "默认关闭",
            pvmDetail = "pVM detail",
            hostPageSizeBytes = 4096L,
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
            hostPageSizeBytes = 4096L,
        )
        assertEquals("uml_full", projection.recommendedEngineId)
        assertEquals("UML 完整档", projection.recommendedEngineLabel)

        val umlFull = projection.engines.first { it.engineId == "uml_full" }
        assertTrue(umlFull.available)
        assertTrue(umlFull.recommended)
        assertEquals("隔离通道可用", umlFull.statusLabel)
    }
}
