package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.contract.services.EndpointPolicy
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class LocalEditorReentryTest {
    @Test fun codeServerLoginKeepsOnlyTheSelectedTargetWithItsEmptyReturnField() {
        val origin = EndpointPolicy.loopback("http", 39415)
        for (name in listOf("web-lab-abc123", "中文工程-abcdef", "星".repeat(85), null)) {
            val project = name?.let {
                ProjectIdentity("a", "volume", it, "digest", "template",
                    "public/index.html", "b".repeat(64), ProjectRoots.PRIVATE)
            }
            val target = EditorDestination(project)
            val start = URI(target.address(origin, "/"))
            val query = start.rawQuery.replace("%2F", "/")
            // The bundled 4.141.0 service replies to /?folder=… and /?ew=true with this relative URL.
            val login = start.resolve("./login?$query&to=")
            assertTrue(target.matches(login))
            assertTrue(target.matches(login, true))
            assertFalse(target.matches(start.resolve("./login")))
            val logout = URI(target.address(origin, "/logout"))
            // The redirect, main-frame interception and completion callback share the bound gate.
            for (resource in listOf(false, true, false)) {
                for (url in listOf(start, login, start.resolve("./login?${start.rawQuery}&to="),
                    logout, logout.resolve("./login?$query"), start.resolve("./?$query"))) {
                    assertTrue(target.allows(origin, url.toString(), resource))
                }
                for (url in listOf("./login", "./login?to=", "./login?to=&$query",
                    "./login?$query&to=&to=", "./login?$query&ew=true&to=", "./login?$query&to=%252F",
                    "./login?$query&to=//", "./login?$query&to=other", "./login?$query&to=#x",
                    "./login?$query&to=&folder=/elsewhere", "./login?folder=&to=", "./login?ew=1&to=",
                    "./logout?$query&to=", "./login/?$query&to=", "./?$query&to=",
                    "http://127.0.0.1:39416/login?$query&to=")) {
                    assertFalse(target.allows(origin, start.resolve(url).toString(), resource))
                }
                val other = EditorDestination(ProjectIdentity("b", "second", "other", "digest",
                    "readWrite", "public/index.html", "c".repeat(64), ProjectRoots.PRIVATE))
                assertFalse(other.allows(origin, login.toString(), resource))
                assertFalse(target.allows(origin, start.resolve("./login?folder=/mnt/oe-projects/other&to=").toString(), resource))
            }
        }
    }

    @Test fun sameInstanceWithADifferentProjectAlwaysRetiresThePageFirst() {
        val tokens = listOf(null, "a".repeat(64), "b".repeat(64))
        for (old in tokens) for (next in tokens) {
            val events = mutableListOf<String>()
            LocalEditorReentry.select("same", "same", false, { events.add("retire") },
                { events.add("recreate") }, { events.add("finish") }, old, next)
            assertEquals(if (old == next) emptyList<String>() else listOf("retire", "recreate"), events)
        }
    }

    @Test fun loginAndLogoutKeepTheExactDirectoryIncludingMaximumLengthChineseNames() {
        val origin = EndpointPolicy.loopback("http", 39415)
        val name = "星".repeat(85)
        val target = ProjectIdentity("a", "volume", name, "digest", "readWrite",
            "index.html", "b".repeat(64), ProjectRoots.PRIVATE)
        val scope = EditorDestination(target)
        for (path in listOf("/", "/login", "/login/", "/logout", "/logout/")) {
            val address = scope.address(origin, path)
            val uri = origin.requireAllowedEditorNavigation(address)
            assertTrue(uri.rawQuery.length < 1024)
            assertEquals("folder=${target.path}", uri.query)
            assertTrue(scope.matches(uri))
            assertTrue(scope.matches(origin.requireAllowedEditorResource(address)))
            for (query in listOf("", "?folder=/other", "?ew=true", "?workspace=/elsewhere.code-workspace",
                "?${uri.rawQuery}&ew=1")) {
                assertFalse(scope.matches(origin.requireAllowedEditorNavigation(origin.origin().resolve(path + query).toString())))
            }
        }
        val empty = EditorDestination(null)
        assertTrue(empty.address(origin, "/").endsWith("/?ew=true"))
        assertFalse(empty.matches(origin.origin()))
        assertThrows(ProjectProblem::class.java) { EditorDestination(target.copy(root = TerminalFileProtocol.DIRECTORY)) }
        assertThrows(ProjectProblem::class.java) { EditorDestination(target.copy(name = "../other")) }
        assertThrows(ProjectProblem::class.java) { EditorDestination(target.copy(name = "星".repeat(86))) }
        assertThrows(ProjectProblem::class.java) { EditorDestination(target.copy(token = "")) }
    }

    @Test fun logoutDiagnosisNeverConfusesAReleasedPortWithAVisibleLoginForm() {
        val attempt = EditorLogout(1L)
        assertEquals("not-sent", attempt.failure(true))
        attempt.requested(2L)
        assertEquals("response-unconfirmed", attempt.failure(true))
        attempt.loginLoaded(3L)
        assertEquals("form-unconfirmed", attempt.failure(true))
        assertEquals("port-released", attempt.failure(false))
        assertFalse(attempt.confirm(4L, active = false, passwordVisible = true))
        assertFalse(attempt.confirm(4L, active = true, passwordVisible = false))
        assertTrue(attempt.confirm(5L, active = true, passwordVisible = true))
        assertEquals(5L, attempt.confirmedAt)
        assertFalse(EditorLogout(1L).confirm(2L, active = true, passwordVisible = true))
    }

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
