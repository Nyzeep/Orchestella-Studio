package io.github.nyzeep.orchestella.flutterbridge

import org.junit.Assert.assertEquals
import org.junit.Test

class ProcessMonitorTest {
    @Test
    fun onlyAnExplicitSupportedSwitchEstablishesTheMonitorState() {
        assertEquals("PROCESS_MONITOR_UNSUPPORTED", processMonitorCode(30) { throw AssertionError() })
        assertEquals("PROCESS_MONITOR_UNKNOWN", processMonitorCode(31) { throw AssertionError() })
        assertEquals("PROCESS_MONITOR_ON", processMonitorCode(32) { "true" })
        assertEquals("PROCESS_MONITOR_OFF", processMonitorCode(36) { "FALSE" })
        for (value in listOf(null, "", "1", "0", " false ", "content://example/private")) {
            assertEquals("PROCESS_MONITOR_UNKNOWN", processMonitorCode(35) { value })
        }
        assertEquals("PROCESS_MONITOR_UNKNOWN", processMonitorCode(35) { throw SecurityException("private") })
        assertEquals("PROCESS_MONITOR_UNKNOWN", processMonitorCode(36) { error("unavailable") })
    }
}
