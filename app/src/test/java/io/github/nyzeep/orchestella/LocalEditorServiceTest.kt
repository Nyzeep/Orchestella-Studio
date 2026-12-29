package io.github.nyzeep.orchestella

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class LocalEditorServiceTest {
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
            "job_active":false,"editor_scoped":true,"runtime_verified":true}""".replace("\n", "")
        fun valid(value: String) = LocalEditorService.verified(value, "developer", launch)
        assertTrue(valid(probe))
        for ((key, wrong) in mapOf("generation" to "b".repeat(32), "authenticationConfigured" to false,
            "user" to "another", "architecture" to "x86_64", "exposed" to true, "job_active" to true,
            "distro_version" to "12", "distro" to "ubuntu", "service_origin" to "http://127.0.0.1:18080",
            "code_server_version" to "4.140.0", "health" to "unverified", "input_sha256" to "x",
            "runtime_verified" to false, "editor_scoped" to false, "profile" to "podman")) {
            assertFalse(key, valid(JSONObject(probe).put(key, wrong).toString()))
            assertFalse(key, valid(JSONObject(probe).apply { remove(key) }.toString()))
        }
        assertFalse(valid(probe.dropLast(1) + ""","exposed":false}"""))
    }
}
