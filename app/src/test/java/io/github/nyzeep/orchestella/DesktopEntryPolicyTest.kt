package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G-04（2026-11-19 轮）：桌面入口 enabled 单一来源的 JVM 契约测试。
 *
 * 锁定三件事：
 * 1. 通道判定的诚实现状——Phase 5 真机验收前 [DesktopEntryPolicy.supportsDesktop] 恒 false；
 * 2. enabled 合取式（运行中 且 通道就绪）与 instances sheet 既有规则逐字一致；
 * 3. 终端抽屉「桌面模式」入口的条件渲染（可见性/enabled/统一禁用原因）。
 * 生产 1 参重载必须与「2 参 + supportsDesktop()」等价，防止单源旁路。
 */
class DesktopEntryPolicyTest {
    @Test
    fun diagnosticsOnlyNavigateAndNeverGrantSetupOrDisplay() {
        for (strategy in ExecutionStrategy.entries) {
            assertFalse(DesktopEntryPolicy.offersWaylandDiagnostics(false, strategy))
            assertEquals(
                strategy == ExecutionStrategy.USER_MODE_KERNEL || strategy == ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
                DesktopEntryPolicy.offersWaylandDiagnostics(true, strategy),
            )
            assertFalse(DesktopEntryPolicy.canConfigureWayland(false, true, true, strategy, "debian", "full-smp-arm64"))
        }
        assertFalse(DesktopEntryPolicy.offersWaylandDiagnostics(true, null))
        assertFalse(DesktopEntryPolicy.supportsDesktop())
        assertFalse(DesktopEntryPolicy.canLaunchDesktop(true))
    }

    @Test
    fun setupRequiresACompatibleRunningW04GuestAndNeverEnablesPresentation() {
        fun allowed(
            w04: Boolean = true, bundled: Boolean = true, live: Boolean = true,
            strategy: ExecutionStrategy = ExecutionStrategy.USER_MODE_KERNEL,
            distro: String? = "debian", kernel: String? = "full-smp-arm64",
        ) = DesktopEntryPolicy.canConfigureWayland(w04, bundled, live, strategy, distro, kernel)

        assertTrue(allowed())
        assertTrue(allowed(distro = "ubuntu"))
        assertFalse(allowed(w04 = false))
        assertFalse(allowed(live = false))
        assertFalse(allowed(bundled = false))
        assertFalse(allowed(strategy = ExecutionStrategy.SOFTWARE_VIRTUALIZATION))
        assertFalse(allowed(kernel = "fast-up-arm64"))
        assertFalse(allowed(distro = "alpine"))
        assertFalse(allowed(distro = null))
        assertFalse(DesktopEntryPolicy.supportsDesktop())
        assertFalse(DesktopEntryPolicy.canLaunchDesktopInQa(true, true, false, true))
    }

    // ---------- 单一来源的现状契约 ----------

    @Test
    fun supportsDesktop_staysFalseUntilPhase5ChannelVerified() {
        // 诚实口径：生产通道尚不携带 guest 图形帧与输入（未真机验收）。
        // Phase 5 接通后此断言随单源一起翻转，三档入口同时放行。
        assertFalse(DesktopEntryPolicy.supportsDesktop())
    }

    @Test
    fun canLaunchDesktop_requiresRunningInstanceAndReadyChannel() {
        assertFalse(DesktopEntryPolicy.canLaunchDesktop(instanceRunning = false, channelReady = false))
        assertFalse(DesktopEntryPolicy.canLaunchDesktop(instanceRunning = true, channelReady = false))
        assertFalse(DesktopEntryPolicy.canLaunchDesktop(instanceRunning = false, channelReady = true))
        assertTrue(DesktopEntryPolicy.canLaunchDesktop(instanceRunning = true, channelReady = true))
    }

    @Test
    fun canLaunchDesktop_productionOverloadBindsSingleSource() {
        // 1 参生产入口必须等价于 2 参 + supportsDesktop()——单源不可被旁路。
        for (running in listOf(true, false)) {
            assertEquals(
                DesktopEntryPolicy.canLaunchDesktop(running, DesktopEntryPolicy.supportsDesktop()),
                DesktopEntryPolicy.canLaunchDesktop(running)
            )
        }
    }

    // ---------- 抽屉入口条件渲染 ----------

    @Test
    fun drawerEntry_hidesWholeBlockWhenNoInstanceBound() {
        val state = DesktopEntryPolicy.drawerEntry(hasBoundInstance = false, instanceRunning = true, channelReady = true)
        assertFalse(state.visible)
        assertFalse(state.enabled)
        assertNull(state.reasonRes)
    }

    @Test
    fun drawerEntry_enabledWhenRunningAndChannelReady_noReasonShown() {
        val state = DesktopEntryPolicy.drawerEntry(hasBoundInstance = true, instanceRunning = true, channelReady = true)
        assertTrue(state.visible)
        assertTrue(state.enabled)
        assertNull(state.reasonRes)
    }

    @Test
    fun drawerEntry_runningButChannelNotReady_showsUnifiedChannelReason() {
        val state = DesktopEntryPolicy.drawerEntry(hasBoundInstance = true, instanceRunning = true, channelReady = false)
        assertTrue(state.visible)
        assertFalse(state.enabled)
        assertEquals(DesktopEntryPolicy.REASON_CHANNEL_NOT_READY_RES, state.reasonRes)
    }

    @Test
    fun drawerEntry_instanceNotRunning_showsUnifiedStartInstanceReason() {
        val state = DesktopEntryPolicy.drawerEntry(hasBoundInstance = true, instanceRunning = false, channelReady = false)
        assertTrue(state.visible)
        assertFalse(state.enabled)
        assertEquals(DesktopEntryPolicy.REASON_INSTANCE_NOT_RUNNING_RES, state.reasonRes)
    }

    @Test
    fun drawerEntry_productionOverloadBindsSingleSource() {
        for (running in listOf(true, false)) {
            val bound = DesktopEntryPolicy.drawerEntry(true, running, DesktopEntryPolicy.supportsDesktop())
            val produced = DesktopEntryPolicy.drawerEntry(true, running)
            assertEquals(bound.visible, produced.visible)
            assertEquals(bound.enabled, produced.enabled)
            assertEquals(bound.reasonRes, produced.reasonRes)
        }
    }

    // ---------- 禁用原因文案单源 ----------

    @Test
    fun disabledReasonRes_matchesRunningState() {
        assertEquals(DesktopEntryPolicy.REASON_CHANNEL_NOT_READY_RES, DesktopEntryPolicy.disabledReasonRes(true))
        assertEquals(DesktopEntryPolicy.REASON_INSTANCE_NOT_RUNNING_RES, DesktopEntryPolicy.disabledReasonRes(false))
        // 两个原因档位必须是不同的文案键（统一单源，不允许三档各自措辞）。
        assertNotEquals(DesktopEntryPolicy.REASON_CHANNEL_NOT_READY_RES, DesktopEntryPolicy.REASON_INSTANCE_NOT_RUNNING_RES)
    }

    // ---------- W4-02 QA 实验性桌面入口与 ZRLE 开关契约 ----------

    @Test
    fun resolveChannelReady_requiresAllThreeQaGatesAndNeverUnlocksNonQa() {
        for (qaSwitch in listOf(false, true)) {
            for (rfb in listOf(false, true)) {
                assertFalse(
                    DesktopEntryPolicy.resolveChannelReady(
                        isolatedQaBuild = false,
                        qaSwitchEnabled = qaSwitch,
                        supportsRfbDisplay = rfb,
                    ),
                )
            }
        }
        assertFalse(DesktopEntryPolicy.resolveChannelReady(isolatedQaBuild = true, qaSwitchEnabled = false, supportsRfbDisplay = true))
        assertFalse(DesktopEntryPolicy.resolveChannelReady(isolatedQaBuild = true, qaSwitchEnabled = true, supportsRfbDisplay = false))
        assertTrue(DesktopEntryPolicy.resolveChannelReady(isolatedQaBuild = true, qaSwitchEnabled = true, supportsRfbDisplay = true))
    }

    @Test
    fun canLaunchDesktopInQa_requiresRunningAndAllQaGates() {
        assertFalse(DesktopEntryPolicy.canLaunchDesktopInQa(instanceRunning = true, isolatedQaBuild = false, qaSwitchEnabled = true, supportsRfbDisplay = true))
        assertFalse(DesktopEntryPolicy.canLaunchDesktopInQa(instanceRunning = false, isolatedQaBuild = true, qaSwitchEnabled = true, supportsRfbDisplay = true))
        assertFalse(DesktopEntryPolicy.canLaunchDesktopInQa(instanceRunning = true, isolatedQaBuild = true, qaSwitchEnabled = false, supportsRfbDisplay = true))
        assertFalse(DesktopEntryPolicy.canLaunchDesktopInQa(instanceRunning = true, isolatedQaBuild = true, qaSwitchEnabled = true, supportsRfbDisplay = false))
        assertTrue(DesktopEntryPolicy.canLaunchDesktopInQa(instanceRunning = true, isolatedQaBuild = true, qaSwitchEnabled = true, supportsRfbDisplay = true))
    }

    @Test
    fun drawerEntryInQa_matchesBoundRunningAndQaChannelGates() {
        val hidden = DesktopEntryPolicy.drawerEntryInQa(
            hasBoundInstance = false,
            instanceRunning = true,
            isolatedQaBuild = true,
            qaSwitchEnabled = true,
            supportsRfbDisplay = true,
        )
        assertFalse(hidden.visible)
        assertFalse(hidden.enabled)

        val blockedNonQa = DesktopEntryPolicy.drawerEntryInQa(
            hasBoundInstance = true,
            instanceRunning = true,
            isolatedQaBuild = false,
            qaSwitchEnabled = true,
            supportsRfbDisplay = true,
        )
        assertTrue(blockedNonQa.visible)
        assertFalse(blockedNonQa.enabled)
        assertEquals(DesktopEntryPolicy.REASON_CHANNEL_NOT_READY_RES, blockedNonQa.reasonRes)

        val blockedNoRfb = DesktopEntryPolicy.drawerEntryInQa(
            hasBoundInstance = true,
            instanceRunning = true,
            isolatedQaBuild = true,
            qaSwitchEnabled = true,
            supportsRfbDisplay = false,
        )
        assertTrue(blockedNoRfb.visible)
        assertFalse(blockedNoRfb.enabled)
        assertEquals(DesktopEntryPolicy.REASON_CHANNEL_NOT_READY_RES, blockedNoRfb.reasonRes)

        val unlocked = DesktopEntryPolicy.drawerEntryInQa(
            hasBoundInstance = true,
            instanceRunning = true,
            isolatedQaBuild = true,
            qaSwitchEnabled = true,
            supportsRfbDisplay = true,
        )
        assertTrue(unlocked.visible)
        assertTrue(unlocked.enabled)
        assertNull(unlocked.reasonRes)
    }

    @Test
    fun qaSwitches_respectBuildChannelIsolationGuard() {
        try {
            val desktopResult = DesktopEntryPolicy.setQaDesktopEntryEnabled(true)
            val zrleResult = DesktopEntryPolicy.setQaExperimentalZrleEnabled(true)
            if (!BuildConfig.IS_ISOLATED_QA_BUILD) {
                assertFalse(desktopResult)
                assertFalse(DesktopEntryPolicy.isQaDesktopEntryEnabled())
                assertFalse(DesktopEntryPolicy.effectiveSupportsDesktop(supportsRfbDisplay = true))
                assertFalse(DesktopEntryPolicy.effectiveCanLaunchDesktop(instanceRunning = true, supportsRfbDisplay = true))
                assertFalse(zrleResult)
                assertFalse(DesktopEntryPolicy.isQaExperimentalZrleEnabled())
            } else {
                assertTrue(desktopResult)
                assertTrue(DesktopEntryPolicy.isQaDesktopEntryEnabled())
                assertTrue(DesktopEntryPolicy.effectiveSupportsDesktop(supportsRfbDisplay = true))
                assertFalse(DesktopEntryPolicy.effectiveSupportsDesktop(supportsRfbDisplay = false))
                assertTrue(DesktopEntryPolicy.effectiveCanLaunchDesktop(instanceRunning = true, supportsRfbDisplay = true))
                assertFalse(DesktopEntryPolicy.effectiveCanLaunchDesktop(instanceRunning = false, supportsRfbDisplay = true))
                assertTrue(zrleResult)
                assertTrue(DesktopEntryPolicy.isQaExperimentalZrleEnabled())
            }
        } finally {
            DesktopEntryPolicy.setQaDesktopEntryEnabled(false)
            DesktopEntryPolicy.setQaExperimentalZrleEnabled(false)
        }
    }

    @Test
    fun umlRfbCapabilityMatrixGatesQaDesktopEntryWhilePublicEntryStaysFalse() {
        assertFalse(DesktopEntryPolicy.supportsDesktop())
        val umlWithoutRfb = io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.CapabilityMatrix.from(
            io.github.nyzeep.orchestella.runtime.contract.SessionCapabilities.builder(
                io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            ).terminal(true).bridge(true).build(),
            io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.CapabilityMatrix.USER_MODE_KERNEL_ALLOWED_CAPABILITIES,
        )
        val umlWithRfb = io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.CapabilityMatrix.from(
            io.github.nyzeep.orchestella.runtime.contract.SessionCapabilities.builder(
                io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            ).terminal(true).bridge(true)
                .display(io.github.nyzeep.orchestella.runtime.contract.SessionCapabilities.DisplayTransport.RFB)
                .build(),
            io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.CapabilityMatrix.USER_MODE_KERNEL_ALLOWED_CAPABILITIES,
        )

        assertFalse(umlWithoutRfb.supportsRfbDisplay())
        assertTrue(umlWithRfb.supportsRfbDisplay())
        assertFalse(
            DesktopEntryPolicy.canLaunchDesktopInQa(
                instanceRunning = true,
                isolatedQaBuild = true,
                qaSwitchEnabled = true,
                supportsRfbDisplay = umlWithoutRfb.supportsRfbDisplay(),
            ),
        )
        assertFalse(
            DesktopEntryPolicy.canLaunchDesktopInQa(
                instanceRunning = true,
                isolatedQaBuild = false,
                qaSwitchEnabled = true,
                supportsRfbDisplay = umlWithRfb.supportsRfbDisplay(),
            ),
        )
        assertFalse(
            DesktopEntryPolicy.canLaunchDesktopInQa(
                instanceRunning = true,
                isolatedQaBuild = true,
                qaSwitchEnabled = false,
                supportsRfbDisplay = umlWithRfb.supportsRfbDisplay(),
            ),
        )
        assertTrue(
            DesktopEntryPolicy.canLaunchDesktopInQa(
                instanceRunning = true,
                isolatedQaBuild = true,
                qaSwitchEnabled = true,
                supportsRfbDisplay = umlWithRfb.supportsRfbDisplay(),
            ),
        )
    }
}
