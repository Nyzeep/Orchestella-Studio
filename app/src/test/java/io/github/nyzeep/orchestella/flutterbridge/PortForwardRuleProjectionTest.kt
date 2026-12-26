package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule
import io.github.nyzeep.orchestella.runtime.contract.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PortForwardRuleProjectionTest {
    private val rule = PortForwardingRule.builder().hostPort(39222).guestPort(39223).build()

    private class Engine(
        private val applied: Boolean,
        private val supported: Boolean = true,
        private val allowUdpAndLan: Boolean = true,
        private val transport: Boolean = true,
        private val reason: PortForwardingEngine.Live.InactiveReason = PortForwardingEngine.Live.InactiveReason.NONE,
    ) : PortForwardingEngine.Live {
        override fun isRunning() = true
        override fun isTransportReady() = transport
        override fun inactiveReason(rule: PortForwardingRule) = reason
        override fun isApplied(rule: PortForwardingRule) = applied
        override fun boundAddress(rule: PortForwardingRule) =
            if (rule.isLanExposed) "192.0.2.5" else rule.bindAddress()
        override fun supportsRule(rule: PortForwardingRule): Boolean {
            if (!supported || PortForwardingRule.isReservedHostPort(rule.hostPort())) return false
            if (!allowUdpAndLan) {
                return PortForwardingEngine.Live.supportsIpv4LoopbackTcp(rule)
            }
            val validBind = PortForwardingRule.LOOPBACK_ADDRESS == rule.bindAddress() ||
                (PortForwardingRule.LAN_EXPOSED_ADDRESS == rule.bindAddress() && rule.isLanExposed())
            return validBind && (rule.protocol() == Protocol.TCP || rule.protocol() == Protocol.UDP)
        }
        override fun refresh(): Unit = error("read must not change runtime state")
        override fun addRule(rule: PortForwardingRule): Unit = error("read must not add a listener")
        override fun removeRule(rule: PortForwardingRule): Unit = error("read must not remove a listener")
    }

    @Test
    fun activePausedAndSavedAreDistinct() {
        val active = projectPortForwardRule("fixture", rule, Engine(true))
        val paused = projectPortForwardRule("fixture", rule, Engine(false))
        val offline = projectPortForwardRule("fixture", rule, null)
        assertEquals("已在当前会话生效", active.statusLabel)
        assertTrue(active.enabled && active.canToggle)
        assertEquals("127.0.0.1", active.bindAddress)
        assertFalse(active.lanExposed)
        assertEquals("当前会话未启用", paused.statusLabel)
        assertFalse(paused.enabled)
        assertTrue(paused.canToggle)
        assertEquals("已保存，启动会话后应用", offline.statusLabel)
        assertFalse(offline.enabled || offline.canToggle)
    }

    @Test
    fun replayConflictPauseAndPendingTransportHaveDifferentRecoveryHints() {
        fun hint(reason: PortForwardingEngine.Live.InactiveReason) =
            projectPortForwardRule("fixture", rule, Engine(false, reason = reason))
        val conflict = hint(PortForwardingEngine.Live.InactiveReason.PORT_UNAVAILABLE)
        assertTrue(conflict.canToggle && !conflict.enabled && conflict.statusLabel.contains("换端口"))
        assertTrue(hint(PortForwardingEngine.Live.InactiveReason.PAUSED).statusLabel.contains("已暂停"))
        val pending = projectPortForwardRule("fixture", rule, Engine(true, transport = false))
        assertTrue(pending.enabled && pending.canToggle && pending.statusLabel.contains("等待"))
    }

    @Test
    fun udpAndConfirmedLanRulesProjectAsSupportedWhenEngineSupportsThem() {
        val udpLoopback = PortForwardingRule.Builder(rule).protocol(Protocol.UDP).build()
        val lanTcp = PortForwardingRule.Builder(rule)
            .bindAddress(PortForwardingRule.LAN_EXPOSED_ADDRESS)
            .allowLanExposure(true)
            .build()
        val lanUdp = PortForwardingRule.Builder(rule)
            .protocol(Protocol.UDP)
            .bindAddress(PortForwardingRule.LAN_EXPOSED_ADDRESS)
            .allowLanExposure(true)
            .build()

        for (candidate in listOf(udpLoopback, lanTcp, lanUdp)) {
            val offline = projectPortForwardRule("fixture", candidate, null)
            assertEquals(
                if (candidate.isLanExposed) "已保存，启动后需确认开启" else "已保存，启动会话后应用",
                offline.statusLabel,
            )
            assertFalse(offline.enabled || offline.canToggle)

            val liveSupported = projectPortForwardRule("fixture", candidate, Engine(applied = true))
            assertEquals("已在当前会话生效", liveSupported.statusLabel)
            assertTrue(liveSupported.enabled && liveSupported.canToggle)
            assertEquals(
                if (candidate.isLanExposed) "192.0.2.5" else candidate.bindAddress(),
                liveSupported.bindAddress,
            )
            assertEquals(candidate.isLanExposed(), liveSupported.lanExposed)

            val liveUnsupported = projectPortForwardRule(
                "fixture",
                candidate,
                Engine(applied = true, allowUdpAndLan = false),
            )
            assertEquals("当前运行时不支持此规则", liveUnsupported.statusLabel)
            assertFalse(liveUnsupported.enabled || liveUnsupported.canToggle)
        }
        assertEquals(PortProtocolValue.UDP, projectPortForwardRule("fixture", udpLoopback, null).protocol)
    }

    @Test
    fun runtimeAndCompileReservationsAndUnsupportedBindsCannotBeToggled() {
        val reserved = PortForwardingRule.Builder(rule)
            .hostPort(PortForwardingRule.COMPILE_WORKER_HOST_PORT).build()
        val host = projectPortForwardRule("fixture", reserved, Engine(true))
        val guest = projectPortForwardRule("fixture", rule, Engine(true, supported = false))
        val nonStandardBind = PortForwardingRule.Builder(rule)
            .bindAddress("192.168.1.50").allowLanExposure(true).build()
        val badBind = projectPortForwardRule("fixture", nonStandardBind, Engine(true))

        assertEquals("宿主编译通道保留端口", host.statusLabel)
        assertEquals("当前运行时不支持此规则", guest.statusLabel)
        assertEquals("仅支持 127.0.0.1 或已确认的 0.0.0.0", badBind.statusLabel)
        assertFalse(host.enabled || host.canToggle || guest.enabled || guest.canToggle || badBind.enabled || badBind.canToggle)
    }
}
