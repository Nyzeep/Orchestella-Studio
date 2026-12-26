package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.contract.BridgeControl
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine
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
        ArchPowerGuard.power(session, false) { shutdownChecked(session) }
    }

    private fun shutdownChecked(session: ExecutionSession) {
        val client = session.bridgeClient() ?: throw IOException("运行会话没有控制连接")
        if (!client.isControlAuthenticated) throw IOException("控制连接尚未完成认证")
        if (!client.power(BridgeControl.PowerAction.POWEROFF).accepted()) {
            throw IOException("Linux 未接受关机请求")
        }
    }

    // Rendering details must never open sockets. A LAN template has no phone loopback endpoint.
    fun sshCommand(
        user: String, rules: List<PortForwardingRule>,
        strategy: FullLinuxContract.ExecutionStrategy? = null, engine: PortForwardingEngine.Live? = null,
    ): String? {
        if (!user.matches(Regex("[a-z_][a-z0-9_-]{1,15}"))) return null
        val rule = if (strategy == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL) {
            LocalSshCheck.select(rules, engine)
        } else rules.filter(LocalSshCheck::local).minByOrNull { it.hostPort() }
        return rule?.let { "ssh -p ${it.hostPort()} $user@${it.bindAddress()}" }
    }
}
