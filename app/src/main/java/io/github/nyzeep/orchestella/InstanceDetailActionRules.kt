package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.contract.BridgeControl
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule
import io.github.nyzeep.orchestella.runtime.contract.Protocol
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import java.io.IOException

/** Decisions shared by the detail actions and their pure JVM regressions. */
internal object InstanceDetailActionRules {
    enum class ExitDecision { READY, WAITING, REPLACED, TIMED_OUT }

    fun canColdBackup(state: InstanceLifecycle.State, hasSession: Boolean, launching: Boolean): Boolean =
        ColdBackupGuard.canExport(state, hasSession, launching)

    fun exitDecision(state: InstanceLifecycle.State, hasSession: Boolean, launching: Boolean,
            sessionReplaced: Boolean, timedOut: Boolean): ExitDecision = when {
        sessionReplaced -> ExitDecision.REPLACED
        !hasSession && !launching && state == InstanceLifecycle.State.STOPPED -> ExitDecision.READY
        timedOut -> ExitDecision.TIMED_OUT
        else -> ExitDecision.WAITING
    }

    fun requestShutdown(session: ExecutionSession) {
        val client = session.bridgeClient() ?: throw IOException("运行会话没有控制连接")
        if (!client.isReady) throw IOException("控制连接尚未完成认证")
        if (!client.power(BridgeControl.PowerAction.POWEROFF).accepted()) {
            throw IOException("Linux 未接受关机请求")
        }
    }

    fun sshRule(rules: List<PortForwardingRule>): PortForwardingRule? = rules
        .filter { it.protocol() == Protocol.TCP && it.guestPort() == 22 }
        .minWithOrNull(compareBy<PortForwardingRule> {
            when (it.bindAddress()) {
                PortForwardingRule.LOOPBACK_ADDRESS -> 0
                PortForwardingRule.LAN_EXPOSED_ADDRESS -> 1
                else -> 2
            }
        }.thenBy { it.hostPort() }.thenBy { it.id() })

    fun sshHost(rule: PortForwardingRule): String =
        if (rule.bindAddress() == PortForwardingRule.LAN_EXPOSED_ADDRESS)
            PortForwardingRule.LOOPBACK_ADDRESS else rule.bindAddress()

    fun sshCommand(user: String, rules: List<PortForwardingRule>): String? {
        if (!user.matches(Regex("[a-z_][a-z0-9_-]{1,15}"))) return null
        val rule = sshRule(rules) ?: return null
        return "ssh -p ${rule.hostPort()} $user@${sshHost(rule)}"
    }
}
