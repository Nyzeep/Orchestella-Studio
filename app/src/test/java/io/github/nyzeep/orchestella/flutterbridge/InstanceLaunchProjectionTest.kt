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
}
