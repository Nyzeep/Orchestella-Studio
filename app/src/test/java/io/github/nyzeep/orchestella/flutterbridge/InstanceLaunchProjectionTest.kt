package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle.State
import org.junit.Assert.assertEquals
import org.junit.Test

class InstanceLaunchProjectionTest {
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
