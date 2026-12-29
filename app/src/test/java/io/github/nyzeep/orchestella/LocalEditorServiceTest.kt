package io.github.nyzeep.orchestella

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class LocalEditorServiceTest {
    @Test fun onlyAnUnambiguousReadFailureInThePinnedServiceCanBeRechecked() {
        val current = "d".repeat(32)
        val original = """{"version":1,"profile":"code-server","state":"failed","installed":true,
            "generation":"none","reason":"command-timeout","phase":"verification-pending",
            "job_id":"$current","job_active":false,"job_active_verified":true,
            "health":"unverified","authenticationConfigured":false,"guest_relay":false,"exposed":false,
            "user":"developer","distro":"debian","distro_version":"13","architecture":"arm64",
            "input_sha256":"e5cc78da1d631c6cf6162f9b18eeaa8ee9d3239e1a88bb99d0602cdc5fa1852d",
            "code_server_version":"4.141.0","service_origin":"http://127.0.0.1:8080",
            "runtime_verified":false,"editor_scoped":false,"editor_data_version":1}""".replace("\n", "")
        fun check(value: String? = original, kind: String = "ok-features", accepted: Boolean = true) =
            LocalEditorService.checkProbe(accepted, kind, value, "developer", current)
        assertEquals(EditorCheck.PROBE_PENDING, check())
        assertEquals(EditorCheck.PROBE_PENDING, check(original.replace("command-timeout", "command-failed")))
        assertEquals(EditorCheck.UNAVAILABLE, check(null, "features-unavailable", false))
        assertEquals(EditorCheck.REJECTED, check(original, "features-unavailable", false))
        assertEquals(EditorCheck.REJECTED, check(null, "timeout", false))
        assertEquals(EditorCheck.REJECTED, check(null))
        assertEquals(EditorCheck.REJECTED, check(original.dropLast(1) + ""","exposed":false}"""))
        for ((key, mismatch) in mapOf("phase" to "restart-required", "generation" to current, "job_id" to "e".repeat(32),
            "health" to "authenticated-http", "user" to "root", "editor_data_version" to 2, "guest_relay" to true,
            "job_active" to true, "job_active_verified" to false, "runtime_verified" to true, "exposed" to true,
            "reason" to "auth-unverified", "authenticationConfigured" to true, "service_origin" to "http://localhost:8080")) {
            assertEquals(key, EditorCheck.REJECTED, check(JSONObject(original).put(key, mismatch).toString()))
            assertEquals(key, EditorCheck.REJECTED, check(JSONObject(original).apply { remove(key) }.toString()))
        }
    }

    @Test fun onlyAnIndependentNewBootCanOfferAnExplicitRestartOfThePriorInstallation() {
        val earlier = "aaaabbbb-1111-2222-3333-abcdef012345"
        val current = "ccccdddd-1111-2222-3333-abcdef012345"
        val job = "a".repeat(32)
        // PROBE after powering down a verified editor without an explicit service STOP.
        val state = """{"version":1,"profile":"code-server","state":"installed","installed":true,
            "phase":"authenticated-http","reason":"restart-required","verified_boot":"$earlier",
            "generation":"none","health":"unverified","user":"developer","job_id":"$job",
            "job_active":false,"job_active_verified":true,"authenticationConfigured":false,
            "runtime_verified":false,"editor_scoped":false,"editor_data_version":1,"editor_unit_current":true,
            "code_server_version":"4.141.0","service_origin":"http://127.0.0.1:8080","exposed":false,
            "guest_relay":false,"distro":"debian","distro_version":"13","architecture":"arm64",
            "input_sha256":"e5cc78da1d631c6cf6162f9b18eeaa8ee9d3239e1a88bb99d0602cdc5fa1852d"}""".replace("\n", "")
        fun offer(value: String, boot: String = current) = LocalEditorService.startRevision(value, "developer") { boot }
        assertNull(LocalEditorService.startRevision(state, "developer"))
        assertFalse(LocalEditorService.stopped(state))
        assertFalse(LocalEditorService.verified(state, "developer", job))
        assertEquals(LocalEditorService.StartRevision(job, earlier, current), offer(state))
        assertNull(offer(state, earlier))
        assertNull(offer(state, "unknown"))
        assertNull(offer(state, "00000000-0000-0000-0000-000000000000"))
        for ((key, wrong) in mapOf(
            "state" to "failed", "phase" to "stopped", "verified_boot" to "unknown", "reason" to "service-not-active",
            "job_active" to true, "job_active_verified" to false, "installed" to false, "generation" to job,
            "health" to "authenticated-http", "editor_unit_current" to false, "exposed" to true, "guest_relay" to true,
            "runtime_verified" to true, "editor_scoped" to true, "authenticationConfigured" to true,
            "editor_data_version" to 2, "code_server_version" to "4.140.0", "input_sha256" to "other",
            "service_origin" to "http://127.0.0.1:8081", "distro" to "ubuntu", "distro_version" to "12",
            "profile" to "podman", "architecture" to "x86_64", "user" to "root", "job_id" to "none"
        )) {
            assertNull(key, offer(JSONObject(state).put(key, wrong).toString()))
            assertNull(key, offer(JSONObject(state).apply { remove(key) }.toString()))
        }
        assertNull(offer(state.dropLast(1) + ""","job_active":false}"""))
    }

    @Test fun coldStartRequiresAnIdleVerifiedInstallationOrConfirmedStop() {
        val job = "a".repeat(32)
        val state = """{"version":1,"profile":"code-server","state":"installed","installed":true,"phase":"stopped",
            "job_id":"$job","job_active_verified":true,"job_active":false,"editor_unit_current":true,
            "generation":"none","reason":"none","user":"developer","distro":"debian","distro_version":"13",
            "architecture":"arm64","exposed":false,"authenticationConfigured":false,
            "input_sha256":"e5cc78da1d631c6cf6162f9b18eeaa8ee9d3239e1a88bb99d0602cdc5fa1852d"}""".replace("\n", "")
        fun eligible(json: String) = LocalEditorService.startRevision(json, "developer") == job
        assertTrue(eligible(state))
        assertTrue(eligible(state.replace("stopped", "complete")))
        for ((key, wrong) in mapOf("generation" to job, "job_active" to true, "editor_unit_current" to false,
            "job_active_verified" to false, "reason" to "restart-required", "state" to "starting",
            "phase" to "recovery-required", "user" to "root", "job_id" to "none", "exposed" to true)) {
            assertFalse(key, eligible(JSONObject(state).put(key, wrong).toString()))
        }
    }

    @Test fun closingTheWindowOrPendingStopDoesNotProveServiceShutdown() {
        val receipt = """{"version":1,"profile":"code-server","state":"installed","installed":true,
            "generation":"none","phase":"stopped","exposed":false,"authenticationConfigured":false,
            "job_active_verified":true,"job_active":false}""".replace("\n", "")
        assertTrue(LocalEditorService.stopped(receipt))
        for ((key, value) in mapOf("phase" to "stop", "job_active_verified" to false, "job_active" to true,
            "authenticationConfigured" to true, "generation" to "a".repeat(32), "exposed" to true)) {
            assertFalse(LocalEditorService.stopped(JSONObject(receipt).put(key, value).toString()))
        }
    }

    @Test fun onlyThePinnedAuthenticatedPrivateServiceMayRenew() {
        val launch = "a".repeat(32)
        val probe = """{"version":1,"profile":"code-server","state":"ready","installed":true,"generation":"$launch",
            "distro":"debian","distro_version":"13","architecture":"arm64","user":"developer",
            "code_server_version":"4.141.0","service_origin":"http://127.0.0.1:8080",
            "input_sha256":"e5cc78da1d631c6cf6162f9b18eeaa8ee9d3239e1a88bb99d0602cdc5fa1852d",
            "health":"authenticated-http","authenticationConfigured":true,"exposed":false,
            "editor_unit_current":true,"job_active_verified":true,"reason":"none","guest_relay":false,
            "phase":"authenticated-http","editor_data_version":1,
            "job_active":false,"editor_scoped":true,"runtime_verified":true}""".replace("\n", "")
        fun valid(value: String) = LocalEditorService.verified(value, "developer", launch)
        assertTrue(valid(probe))
        for ((key, wrong) in mapOf("generation" to "b".repeat(32), "authenticationConfigured" to false,
            "user" to "another", "architecture" to "x86_64", "exposed" to true, "job_active" to true,
            "distro_version" to "12", "distro" to "ubuntu", "service_origin" to "http://127.0.0.1:18080",
            "code_server_version" to "4.140.0", "health" to "unverified", "input_sha256" to "x",
            "editor_unit_current" to false, "job_active_verified" to false, "reason" to "auth-unverified",
            "phase" to "verification-pending", "editor_data_version" to 2, "guest_relay" to true,
            "runtime_verified" to false, "editor_scoped" to false, "profile" to "podman")) {
            assertFalse(key, valid(JSONObject(probe).put(key, wrong).toString()))
            assertFalse(key, valid(JSONObject(probe).apply { remove(key) }.toString()))
        }
        assertFalse(valid(probe.dropLast(1) + ""","exposed":false}"""))
    }
}
