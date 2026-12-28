package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalEditorReentryTest {
    @Test
    fun forwardingRequiresTheSameSupportedRuntimeAsTheComponentPicker() {
        val uml = ExecutionStrategy.USER_MODE_KERNEL
        val software = ExecutionStrategy.SOFTWARE_VIRTUALIZATION
        for ((distro, version) in listOf("debian" to "13", "ubuntu" to "24.04")) {
            assertFalse(LocalEditorReadiness.supportsForwarding(uml, uml, distro, version))
            assertFalse(LocalEditorReadiness.supportsForwarding(software, uml, distro, version))
            assertFalse(LocalEditorReadiness.supportsForwarding(software, null, distro, version))
            assertFalse(LocalEditorReadiness.supportsForwarding(null, software, distro, version))
            assertTrue(LocalEditorReadiness.supportsForwarding(software, software, distro, version))
        }
        assertFalse(LocalEditorReadiness.supportsForwarding(software, software, "ubuntu", "26.04.1"))
        val full = "full-smp-arm64"
        fun allowed(stored: String?, live: String?, w04: Boolean = true, distro: String = "debian", version: String = "13") =
            LocalEditorReadiness.supportsForwarding(uml, uml, distro, version, stored, live, w04, "orchdev")
        assertTrue(allowed(full, full))
        assertFalse(LocalEditorReadiness.supportsForwarding(uml, uml, "debian", "13", full, full, true, "root"))
        assertFalse(LocalEditorReadiness.supportsForwarding(uml, uml, "debian", "13", full, full, true))
        assertFalse(allowed(full, full, false))
        assertFalse(allowed(full, full, version = "12"))
        assertFalse(allowed(full, full, distro = "ubuntu", version = "24.04"))
        assertFalse(allowed(full, "fast-up-arm64"))
        assertFalse(allowed(null, full))
        assertFalse(allowed("fast-up-arm64", full))
    }

    @Test
    fun aReadyLabelAloneOrAnotherServiceGenerationCannotAuthorizeTheEditor() {
        val generation = "a".repeat(32)
        val json = """{"version":1,"profile":"code-server","state":"ready","installed":true,"generation":"$generation","health":"authenticated-http","authenticationConfigured":true,"exposed":true}"""
        val valid = LocalEditorReadiness.parse(json)
        assertFalse(LocalEditorReadiness.guidance(valid, false).contains("已通过认证"))
        val lost = LocalEditorReadiness.parse("""{"version":1,"profile":"code-server","state":"failed","reason":"code-server-unhealthy"}""")
        assertTrue(LocalEditorReadiness.guidance(lost, true).contains("回环"))
        val restarted = LocalEditorReadiness.parse("""{"version":1,"profile":"code-server","state":"installed","reason":"restart-required"}""")
        assertTrue(LocalEditorReadiness.guidance(restarted, true).contains("重新验证"))
        assertTrue(LocalEditorReadiness.ready(valid, generation))
        assertFalse(LocalEditorReadiness.ready(valid, "b".repeat(32)))
        assertFalse(LocalEditorReadiness.ready(LocalEditorReadiness.parse(json.replace("authenticated-http", "unverified"))))
        assertFalse(LocalEditorReadiness.ready(LocalEditorReadiness.parse(json.replace("code-server", "desktop-labwc"))))
        assertFalse(LocalEditorReadiness.ready(LocalEditorReadiness.parse(json.replace("exposed\":true", "exposed\":false")), generation))
        assertFalse(LocalEditorReadiness.ready(LocalEditorReadiness.parse(null)))
    }

    @Test
    fun routeAndAdviceDistinguishMissingStoppedAndUnsupportedEditors() {
        val installed = LocalEditorReadiness.parse("""{"version":1,"profile":"code-server","state":"installed","installed":true}""")
        val missing = LocalEditorReadiness.parse("""{"version":1,"profile":"code-server","state":"planned"}""")
        assertTrue(LocalEditorReadiness.guidance(installed, true).contains("尚未启动"))
        assertTrue(LocalEditorReadiness.guidance(installed, true).contains("切换组件 → code-server"))
        assertTrue(LocalEditorReadiness.guidance(missing, true).contains("尚未安装"))
        assertTrue(LocalEditorReadiness.guidance(missing, true).contains("切换组件 → code-server"))
        val authUnverified = LocalEditorReadiness.parse("""{"version":1,"profile":"code-server","state":"failed","reason":"auth-unverified"}""")
        assertFalse(LocalEditorReadiness.ready(authUnverified))
        assertTrue(LocalEditorReadiness.guidance(authUnverified, true).contains("认证配置未通过"))
        assertTrue(LocalEditorReadiness.guidance(authUnverified, false).contains("不支持原生编辑器转发"))
        assertFalse(LocalEditorReadiness.guidance(authUnverified, false).contains("「功能」"))

        val serviceNotActive = LocalEditorReadiness.parse("""{"version":1,"profile":"code-server","state":"failed","reason":"service-not-active"}""")
        assertFalse(LocalEditorReadiness.ready(serviceNotActive))
        assertTrue(LocalEditorReadiness.guidance(serviceNotActive, true).contains("服务尚未运行"))
        assertTrue(LocalEditorReadiness.guidance(serviceNotActive, false).contains("不支持原生编辑器转发"))

        val portConflict = LocalEditorReadiness.parse("""{"version":1,"profile":"code-server","state":"failed","reason":"port-conflict"}""")
        assertFalse(LocalEditorReadiness.ready(portConflict))
        assertTrue(LocalEditorReadiness.guidance(portConflict, true).contains("端口已被占用"))
        assertTrue(LocalEditorReadiness.guidance(portConflict, false).contains("不支持原生编辑器转发"))
        assertFalse(LocalEditorReadiness.guidance(portConflict, false).contains("「功能」"))

        val portInUse = LocalEditorReadiness.parse("""{"version":1,"profile":"code-server","state":"failed","reason":"port-in-use"}""")
        assertTrue(LocalEditorReadiness.guidance(portInUse, true).contains("端口已被占用"))

        val ready = LocalEditorReadiness.parse("""{"version":1,"profile":"code-server","state":"ready","installed":true,"generation":"${"a".repeat(32)}","health":"authenticated-http","authenticationConfigured":true,"exposed":true}""")
        assertTrue(LocalEditorReadiness.ready(ready))
        assertTrue(LocalEditorReadiness.guidance(ready, true).contains("已通过认证检查"))
        assertTrue(LocalEditorReadiness.guidance(ready, false).contains("不支持原生编辑器转发"))
        assertTrue(LocalEditorReadiness.guidance(installed, false).contains("不支持原生编辑器转发"))
        assertFalse(LocalEditorReadiness.guidance(installed, false).contains("「功能」"))
    }

    @Test
    fun selectingAnotherInstanceRetiresItsOldScopeBeforeRecreation() {
        val events = mutableListOf<String>()
        var oldScopeAllowed = true
        LocalEditorReentry.select("instance-a", "instance-b", false,
            retire = { oldScopeAllowed = false; events.add("retire-a") },
            recreate = { assertFalse(oldScopeAllowed); events.add("recreate-b") },
            finish = { events.add("finish") })
        assertEquals(listOf("retire-a", "recreate-b"), events)
    }

    @Test
    fun selectingTheCurrentLiveInstancePreservesItsScope() {
        val events = mutableListOf<String>()
        LocalEditorReentry.select("instance-a", "instance-a", false,
            retire = { events.add("retire") },
            recreate = { events.add("recreate") },
            finish = { events.add("finish") })
        assertTrue(events.isEmpty())
    }

    @Test
    fun selectingTheCurrentClosedInstanceCreatesAFreshScopeAfterRetirement() {
        val events = mutableListOf<String>()
        LocalEditorReentry.select("instance-a", "instance-a", true,
            retire = { events.add("retire") },
            recreate = { events.add("recreate") },
            finish = { events.add("finish") })
        assertEquals(listOf("retire", "recreate"), events)
    }

    @Test
    fun missingOrBlankSelectionRetiresAndFinishesWithoutReopeningAnOrigin() {
        for (selection in listOf(null, "", "  ")) {
            val events = mutableListOf<String>()
            LocalEditorReentry.select("instance-a", selection, false,
                retire = { events.add("retire") },
                recreate = { events.add("recreate") },
                finish = { events.add("finish") })
            assertEquals(listOf("retire", "finish"), events)
        }
    }

    @Test
    fun repeatedInstanceSelectionsRetireEachScopeBeforePublishingTheNext() {
        val events = mutableListOf<String>()
        var current = "instance-a"
        for (selection in listOf("instance-b", "instance-c")) {
            LocalEditorReentry.select(current, selection, false,
                retire = { events.add("retire-$current") },
                recreate = { current = selection; events.add("recreate-$current") },
                finish = { events.add("finish") })
        }
        assertEquals(listOf("retire-instance-a", "recreate-instance-b",
            "retire-instance-b", "recreate-instance-c"), events)
    }
}
