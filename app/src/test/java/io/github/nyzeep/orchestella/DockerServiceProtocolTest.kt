package io.github.nyzeep.orchestella

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DockerServiceProtocolTest {
    private val id = "1a".repeat(32)
    private val handshake = "login...\r\nOE_DOCKER:READY\r\nOE_DOCKER:SETUP\r\n"
    private val wire = ByteArrayOutputStream()
    private val pauses = mutableListOf<Long>()

    private fun row(
        status: String = "running 0 healthy",
        access: String = "ok \"web\" \"web\",- 18080",
        target: String = id,
    ) = "OE_DOCKER:C $target /demo-web-1 $status $access\r\n"

    private fun reply(rows: String) = "OE_DOCKER:N \"web\"\r\n${rows}OE_DOCKER:END\r\n"

    private fun exchange(
        answer: String,
        action: String = "list",
        target: String? = null,
        current: () -> Boolean = { true },
    ) = DockerServiceProtocol.exchange((handshake + answer).byteInputStream(), wire, action, target, current) {
        pauses += it
    }

    @Test fun statusUsesOnlyBoundedQueriesAndNoConfigOrLogsAreReturned() {
        val record = exchange(reply(row())).single()
        assertEquals(DockerServiceProtocol.Container(id, "demo-web-1", "running", 0, "healthy", true, listOf(18080)), record)
        val request = wire.toString()
        assertTrue(request.contains("--filter label=io.orchestella.service=true"))
        assertTrue(request.contains("--host unix:///run/docker.sock"))
        assertTrue(request.contains("(not .Mounts)"))
        assertTrue(request.contains("(eq (len .HostConfig.SecurityOpt) 1)"))
        assertTrue(request.contains("no-new-privileges:true"))
        assertTrue(request.contains("{{json .Name}}"))
        assertTrue(request.contains("/proc/\$pid/comm"))
        assertFalse(request.contains("container start"))
        assertFalse(request.contains("container stop"))
        assertFalse(request.contains(".Config.Env"))
        assertFalse(request.contains("docker run"))
        assertTrue(request.lines().all { it.length < 1500 })
    }

    @Test fun invalidVerbsAndUntrustedIdsNeverReachThePty() {
        for ((action, target) in listOf(
            "exec" to id, "restart" to id, "list" to id, "start" to null,
            "stop" to "--all", "start" to id.take(12), "start" to "$id\n", "stop" to "$id;id",
        )) {
            assertThrows(IllegalArgumentException::class.java) { exchange("", action, target) }
            assertEquals(0, wire.size())
        }
    }

    @Test fun privilegedExternalAutoPublishedAndMultipleNetworksAreReadOnly() {
        for (access in listOf(
            "no \"web\" \"web\",-", "ok \"host\" \"host\",-", "ok \"web\" \"web\",\"other\",-",
            "ok \"web\" \"other\",-", "ok \"web\" \"web\",- external", "ok \"web\" \"web\",- 18080 external",
            "ok \"web\" \"web\",- 22", "ok \"web\" \"web\",- ", "ok \"web\" \"web\",- 99999",
            "ok web web,-", "ok \"web\\n\" \"web\\n\",-",
        )) {
            val response = reply(row("exited 1 none", access))
            assertFalse(exchange(response).single().controllable)
            assertThrows(IllegalStateException::class.java) { exchange(response, "start", id) }
        }
        assertFalse(wire.toString().contains("container start"))
    }

    @Test fun changesUseTheFullListedIdOnceAndRequireFreshState() {
        val running = reply(row("running 0 unhealthy"))
        val stopped = reply(row("exited 143 none"))
        assertEquals(143, exchange(running + "OE_DOCKER:CHANGED\n" + stopped, "stop", id).single().exitCode)
        assertEquals("unhealthy", exchange(stopped + "OE_DOCKER:CHANGED\n" + running, "start", id).single().health)
        val actions = wire.toString().lines().filter { it.startsWith("d container ") }.map { it.substringBefore(" >") }
        assertEquals(listOf("d container stop -t 10 $id", "d container start $id"), actions)
        wire.reset()
        assertThrows(IllegalStateException::class.java) { exchange(stopped + "OE_DOCKER:CHANGED\n" + stopped, "start", id) }
        assertEquals(1, wire.toString().lines().count { it.startsWith("d container start") })
        assertTrue(pauses.isEmpty())
    }

    private fun starting(other: String = "") = reply(row("created 0 none")) + "OE_DOCKER:CHANGED\n" +
        reply(other + row("running 0 starting"))

    private fun probe(status: String, target: String = id) = "OE_DOCKER:H $target $status\r\nOE_DOCKER:END\r\n"

    @Test fun initialProbeRechecksOnlyTheStartedIdAndKeepsTheRestOfTheList() {
        val other = "2".repeat(64)
        val answer = starting(row("running 0 unhealthy", target = other)) +
            probe("running starting") + probe("running healthy")
        val result = exchange(answer, "start", id)
        assertEquals(listOf(other, id), result.map { it.id })
        assertEquals(listOf("unhealthy", "healthy"), result.map { it.health })
        assertEquals(listOf(2_000L, 2_000L), pauses)
        val commands = wire.toString().lines().filter { it.startsWith("d container ") }
        assertEquals(1, commands.count { it.startsWith("d container start $id ") })
        val probes = commands.filter { it.startsWith("d container inspect ") }
        assertEquals(2, probes.size)
        assertTrue(probes.all { it.contains(" $id &&") && !it.contains(other) && !it.contains(".Log") })
    }

    @Test fun failedOrSlowChecksAreReportedWithoutRetriesOfTheStartCommand() {
        assertEquals("unhealthy", exchange(starting() + probe("running unhealthy"), "start", id).single().health)
        assertEquals(1, pauses.size)
        pauses.clear()
        assertEquals("starting", exchange(starting() + probe("running starting").repeat(2), "start", id).single().health)
        assertEquals(2, pauses.size)
        assertEquals(2, wire.toString().lines().count { it.startsWith("d container start") })
        pauses.clear()
        exchange(reply(row("running 0 starting")))
        exchange(reply(row("exited 0 none")) + "OE_DOCKER:CHANGED\n" + reply(row("running 0 none")), "start", id)
        assertTrue(pauses.isEmpty())
    }

    @Test fun aStaleSessionOrUnconfirmedProbeNeverProducesAHealthReceipt() {
        for (bad in listOf(
            "", probe("running healthy", "2".repeat(64)), probe("exited healthy"),
            probe("running unknown"), probe("running none"), probe("running healthy extra"),
            "OE_DOCKER:H $id running healthy\n", "OE_DOCKER:H $id running healthy\nunexpected\n",
        )) {
            wire.reset()
            assertThrows(IllegalStateException::class.java) { exchange(starting() + bad, "start", id) }
            assertEquals(1, wire.toString().lines().count { it.startsWith("d container start") })
        }
        wire.reset()
        pauses.clear()
        assertThrows(IllegalStateException::class.java) {
            exchange(starting() + probe("running healthy"), "start", id) { pauses.isEmpty() }
        }
        assertFalse(wire.toString().lines().any { it.startsWith("d container inspect ") })
    }

    @Test fun staleUnlistedDuplicateMalformedOrOversizedRepliesCannotAuthorizeAChange() {
        val running = row()
        for (input in listOf(
            "", reply(""), reply(row(target = "2".repeat(64))), reply(running + running),
            reply(row("paused 0 none")), reply(row("exited 0 none")), reply(row("running 0 unknown")),
            reply("malformed\n"), reply("x".repeat(1024)), reply("OE_DOCKER:N web\n".repeat(2600)),
        )) {
            assertThrows(RuntimeException::class.java) { exchange(input, "stop", id) }
        }
        var send = 0
        assertThrows(IllegalStateException::class.java) {
            exchange(reply(running), "stop", id) { ++send < 4 }
        }
        assertFalse(wire.toString().contains("container stop"))
    }
}
