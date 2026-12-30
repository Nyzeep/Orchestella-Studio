package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.EditorChecks
import io.github.nyzeep.orchestella.ProjectOpenRequest
import io.github.nyzeep.orchestella.ProjectIdentity
import io.github.nyzeep.orchestella.ProjectRoots
import io.github.nyzeep.orchestella.ProjectSummary
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkstationTasksTest {
    @Test
    fun wizardProgressIsBoundedAndCannotClaimCompletionOrForwardProviderText() {
        val values = mapOf("phase" to "Fetching", "progress" to 72, "status" to "provider/private")
        assertEquals(InstallProgress("one", "Fetching", 72), InstallProgress.from("one", values))
        assertNull(InstallProgress.from("one", values + ("progress" to 101))?.percent)
        assertNull(InstallProgress.from("one", values + ("phase" to "Ready")))
        assertNull(InstallProgress.from("one", values + ("phase" to "provider/private")))
        assertNull(InstallProgress.from(null, values))
    }

    @Test
    fun projectOpenRejectsArbitraryLocationsOtherInstancesAndStaleOrInterruptedRecords() {
        val id = UUID.randomUUID().toString()
        val token = "a".repeat(64)
        val args = mapOf("instanceId" to id, "projectToken" to token, "start" to true)
        val request = requireNotNull(ProjectOpenRequest.decode(args))
        val current = ProjectSummary(id, "同名项目", token, "template", "ready", true, false)
        assertTrue(request.start)
        assertTrue(request.matches(current))
        val privateFolder = ProjectIdentity(id, "volume", current.name, "digest", "readOnly", null, token, ProjectRoots.PRIVATE)
        assertTrue(request.privateProject(privateFolder))
        assertFalse(request.privateProject(privateFolder.copy(root = ProjectRoots.original(id), previewEntry = "index.html")))
        assertFalse(request.privateProject(privateFolder.copy(token = "b".repeat(64))))
        assertFalse(request.privateProject(null))
        assertFalse(request.matches(null))
        assertFalse(request.matches(current.copy(instanceId = UUID.randomUUID().toString())))
        assertFalse(request.matches(current.copy(token = "b".repeat(64))))
        assertFalse(request.matches(current.copy(pendingWriteback = true)))
        for (state in listOf("invalid", "revoked", "volumeChanged", "pending", "unknown")) {
            assertFalse(request.matches(current.copy(state = state)))
        }
        for (extra in listOf("path", "uri", "password", "port", "instance", "command")) {
            assertNull(ProjectOpenRequest.decode(args + (extra to "unsafe")))
        }
        assertNull(ProjectOpenRequest.decode(args + ("instanceId" to "../")))
        assertNull(ProjectOpenRequest.decode(args + ("projectToken" to "")))
        assertNull(ProjectOpenRequest.decode(args + ("start" to 1)))
    }

    @Test
    fun serviceReportsCannotProveAnotherBootOrGuestAndNeverCarryArbitraryText() {
        val checks = EditorChecks()
        val payload = """{"version":1,"profile":"code-server","state":"installed","installed":true}"""
        checks.observe("one", "boot", payload)
        assertEquals("installed", checks.state("one", "boot"))
        assertEquals("unknown", checks.state("one", "new"))
        assertEquals("unknown", checks.state("another", "boot"))
        checks.observe("one", "boot", "provider/private")
        assertEquals("unknown", checks.state("one", "boot"))
    }
}
