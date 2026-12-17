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

    private class Engine(private val applied: Boolean, private val supported: Boolean = true) :
        PortForwardingEngine.Live {
        override fun isRunning() = true
        override fun isApplied(rule: PortForwardingRule) = applied
        override fun supportsRule(rule: PortForwardingRule) =
            supported && PortForwardingEngine.Live.supportsIpv4LoopbackTcp(rule)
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
        assertEquals("当前会话未启用", paused.statusLabel)
        assertFalse(paused.enabled)
        assertTrue(paused.canToggle)
        assertEquals("已保存，启动会话后应用", offline.statusLabel)
        assertFalse(offline.enabled || offline.canToggle)
    }

    @Test
    fun legacyUdpAndNonLoopbackAreNotPromisedEvenWhileOffline() {
        val legacy = listOf(
            PortForwardingRule.Builder(rule).protocol(Protocol.UDP).build(),
            PortForwardingRule.Builder(rule)
                .bindAddress(PortForwardingRule.LAN_EXPOSED_ADDRESS).allowLanExposure(true).build(),
        )
        for (candidate in legacy) {
            for (engine in listOf(null, Engine(true))) {
                val item = projectPortForwardRule("fixture", candidate, engine)
                assertEquals("仅支持 TCP 127.0.0.1", item.statusLabel)
                assertFalse(item.enabled || item.canToggle)
            }
        }
        assertEquals(PortProtocolValue.UDP, projectPortForwardRule("fixture", legacy.first(), null).protocol)
    }

    @Test
    fun runtimeAndCompileReservationsCannotBeToggled() {
        val reserved = PortForwardingRule.Builder(rule)
            .hostPort(PortForwardingRule.COMPILE_WORKER_HOST_PORT).build()
        val host = projectPortForwardRule("fixture", reserved, Engine(true))
        val guest = projectPortForwardRule("fixture", rule, Engine(true, supported = false))
        assertEquals("宿主编译通道保留端口", host.statusLabel)
        assertEquals("当前运行时不支持此规则", guest.statusLabel)
        assertFalse(host.enabled || host.canToggle || guest.enabled || guest.canToggle)
    }
}
