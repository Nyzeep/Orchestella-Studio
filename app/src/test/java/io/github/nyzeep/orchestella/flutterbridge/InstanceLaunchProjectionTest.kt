package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.UmlInstanceLauncher.ProvisionProgress
import io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner.ProvisionPhase
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle.State
import org.junit.Assert.assertEquals
import org.junit.Test

class InstanceLaunchProjectionTest {
    @Test fun firstBootShowsTheLastReportedPhaseAndActualElapsedTime() {
        val start = 50_000_000_000L
        assertEquals("首次装配 · 校验镜像 · 已用0秒",
            firstBootDetail(ProvisionProgress(ProvisionPhase.VERIFYING_SEED, start), start))
        assertEquals("首次装配 · 解包和配置系统 · 已用6分12秒",
            firstBootDetail(ProvisionProgress(ProvisionPhase.EXTRACTING, start), start + 372_900_000_000L))
        assertEquals("首次装配 · 同步磁盘 · 已用6分19秒",
            firstBootDetail(ProvisionProgress(ProvisionPhase.SYNCING, start), start + 379_000_000_000L))
    }

    @Test fun pendingUmlLaunchIsDistinctFromOrphanedSession() {
        assertEquals(InstanceStatus.PREPARING, projectedInstanceStatus(State.STOPPED, false, true))
        assertEquals(InstanceStatus.PREPARING, projectedInstanceStatus(State.RUNNING, false, true))
        assertEquals(InstanceStatus.RUNNING, projectedInstanceStatus(State.RUNNING, true, true))
        assertEquals(InstanceStatus.DISCONNECTED, projectedInstanceStatus(State.RUNNING, false, false))
        assertEquals(InstanceStatus.ERROR, projectedInstanceStatus(State.CRASHED, false, true))
    }

    @Test fun runningQemuDoesNotClaimReadinessBeforeTheFirstShellPrompt() {
        assertEquals("虚拟机已启动，正在准备 Linux", qemuTerminalStatusDetail(false, false))
        assertEquals("虚拟机已启动，等待终端提示符", qemuTerminalStatusDetail(false, true))
        assertEquals("终端已就绪，可输入命令", qemuTerminalStatusDetail(true, true))
        // The live prompt is stronger evidence than asynchronous persistence.
        assertEquals("终端已就绪，可输入命令", qemuTerminalStatusDetail(true, false))
    }
}
