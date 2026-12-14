package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.fastlane.FastLaneChannel
import io.github.nyzeep.orchestella.runtime.fastlane.FastLaneExitInfo
import io.github.nyzeep.orchestella.runtime.fastlane.FastLaneHandle
import io.github.nyzeep.orchestella.runtime.fastlane.FastLaneLaunchSpec
import io.github.nyzeep.orchestella.runtime.fastlane.FastLaneStopResult
import io.github.nyzeep.orchestella.runtime.fastlane.FastLaneVirtualMachineApi
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.AcceleratorFacts
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.BatteryState
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.PvmCompilerManifest
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.ThermalState
import io.github.nyzeep.orchestella.runtime.fastlane.distcc.axp1.Axp1Capabilities
import io.github.nyzeep.orchestella.runtime.fastlane.distcc.axp1.Axp1Connection
import io.github.nyzeep.orchestella.runtime.fastlane.distcc.axp1.Axp1Limits
import io.github.nyzeep.orchestella.runtime.fastlane.distcc.axp1.Axp1Role
import io.github.nyzeep.orchestella.runtime.fastlane.distcc.axp1.Axp1Transport
import io.github.nyzeep.orchestella.runtime.instance.duallane.LaneClock
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private const val TRIPLE = AcceleratorLaunchDispatcher.GUEST_COMPILER_TRIPLE
private val marker = "a".repeat(32)
private val manifest = PvmCompilerManifest.parse(
    """{"schema":1,"engine":"clang","compiler_version":"22.1.8",
        "target_triple":"$TRIPLE","vcpu_topology":"one_cpu","memory_mib":2048,
        "payload_binary":"libpvm_compiler_payload.so",
        "libs":[{"name":"libLLVM.so","size":16,"sha256":"${"a".repeat(64)}"}]}""",
).orElseThrow()

private fun platform(authorized: Boolean = true, battery: BatteryState = BatteryState.OK) =
    AcceleratorFacts.builder()
        .avfPresent(true).protectedOnly(authorized).protectedVmSupported(authorized)
        .payloadCompilerPresent(true).payloadCompilerVersion(manifest.compilerVersion())
        .payloadTargetTriple(TRIPLE).thermalState(ThermalState.NOMINAL).batteryState(battery).build()

class PvmCompileGateTest {
    @Test
    fun noFallbackToAnUnverifiedCompiler() {
        val payload = AccelExtensionResolver.Resolution(
            AccelExtensionRules.evaluate(true, 1, 1, "clang"), manifest, "app.apk", 1,
        )
        val candidate = PvmCompileGate.evaluate(platform(), payload) { true }
        assertEquals(PvmCompileGate.Status.CANDIDATE, candidate.status)
        assertTrue(candidate.facts.protectedVmSupported())
        val denied = listOf(
            PvmCompileGate.evaluate(platform(false), payload) { error("must not read pairing marker") },
            PvmCompileGate.evaluate(platform(battery = BatteryState.LOW), payload) { error("budget") },
            PvmCompileGate.evaluate(platform(), payload) { false },
            PvmCompileGate.evaluate(platform(), payload.copy(
                decision = AccelExtensionRules.evaluate(true, 1, 2, "clang"),
            )) { error("version") },
            PvmCompileGate.evaluate(platform(), payload.copy(
                decision = AccelExtensionRules.Decision(AccelExtensionRules.Status.UNTRUSTED, ""),
            )) { error("signature") },
        )
        assertEquals(listOf("NO_PLATFORM", "UNSAFE_BUDGET", "NO_PAIRING", "VERSION", "UNTRUSTED"),
            denied.map { it.status.name })
        denied.forEach {
            assertFalse(it.facts.protectedVmSupported())
            assertFalse(it.facts.nonProtectedSupported())
            assertFalse(it.status.detail().contains("DISTCC_HOSTS="))
        }
    }

    @Test
    fun markerMustBeBoundedAndMatchThePayloadFormat() {
        assertEquals(marker, AccelExtensionResolver.readMarker("$marker\r\n".byteInputStream()))
        for (value in listOf("", marker.uppercase(), " $marker", marker + "0", marker + " ".repeat(65))) {
            assertNull(AccelExtensionResolver.readMarker(value.byteInputStream()))
        }
    }
}

/** Substitute only the VM platform and payload peer. The real launch, listener,
 * ledger, fabric route, AXP1 negotiation and natural shutdown run in-process. */
class PvmRouteHarness(private val ready: Boolean) : FastLaneVirtualMachineApi, AutoCloseable {
    private val host = UmlCompileBridgeWiring.LOOPBACK_V4
    private val peer = ServerSocket(0, 1, host)
    private val starts = AtomicInteger()
    private val connections = AtomicInteger()
    private val stopped = CountDownLatch(1)
    private var port = 0
    val facts = platform()
    val clock = object : LaneClock {
        var nanos = 0L
        override fun nanoTime() = nanos
        override fun sleep(millis: Long) { nanos += millis * 1_000_000L }
    }
    val lane = UmlFaceRideAlong(
        backend = { _, _, _ -> null },
        compileBridge = UmlCompileBridgeWiring(true, { line ->
            if (line.startsWith("fabric submitter listening")) port = line.substringAfterLast(':').toInt()
        }, listenerPort = 0),
        log = {},
    )

    private var owner = "probe"

    fun starter(id: String): PvmPayloadLaneStarter {
        owner = id
        return PvmPayloadLaneStarter(id, manifest, TRIPLE, this, 200L, 200L, null, marker)
    }

    override fun start(spec: FastLaneLaunchSpec): FastLaneHandle {
        starts.incrementAndGet()
        return object : FastLaneHandle {
            override fun instanceId() = spec.instanceId()
            override fun status() = if (stopped.count == 0L) 0 else 1
            override fun waitForExit() = FastLaneExitInfo.normal(0L)
            override fun payloadReady() = ready
            override fun stopRuntime(graceMs: Long): FastLaneStopResult {
                stopped.countDown()
                return FastLaneStopResult.CONFIRMED
            }
            override fun close() {}
            override fun notes(): List<String> = emptyList()
        }
    }

    private fun channel(socket: Socket) = object : FastLaneChannel {
        override fun inputStream() = socket.getInputStream()
        override fun outputStream() = socket.getOutputStream()
        override fun close() = socket.close()
    }

    override fun connect(handle: FastLaneHandle, port: Int): FastLaneChannel {
        check(ready && handle.payloadReady())
        connections.incrementAndGet()
        return channel(Socket(host, peer.localPort))
    }

    fun verifySubmission() {
        assertEquals(1, starts.get())
        assertTrue(port > 0)
        // A late watcher or a concurrent second request must neither tear
        // down the current listener nor redirect its next job.
        lane.disarm("other-instance")
        lane.bindFabric("other-instance", FabricOrchestrator(false, { emptyMap() }, emptyMap()))
        val request = "job bytes".toByteArray()
        val response = "reply bytes".toByteArray()
        val served = CountDownLatch(1)
        if (ready) thread(isDaemon = true) {
            peer.accept().use { guest ->
                guest.soTimeout = 5000
                val connection = Axp1Connection.accept(
                    Axp1Transport.of(channel(guest)), Axp1Role.GUEST, marker,
                    Axp1Capabilities.builder().distcc(true).compilerTriple(TRIPLE).maxFrame(1 shl 20).build(),
                    Axp1Limits(3000, 4 shl 20, 1 shl 20),
                )
                check(request.contentEquals(connection.dataInput().readNBytes(request.size)))
                connection.dataOutput().write(response)
                connection.closeWrite()
                served.countDown()
                stopped.await(8, TimeUnit.SECONDS)
            }
        }
        Socket(host, port).use { client ->
            client.soTimeout = 8000
            client.getOutputStream().write(request)
            client.shutdownOutput()
            val actual = client.getInputStream().readBytes()
            if (ready) {
                assertTrue(response.contentEquals(actual))
                assertTrue(served.await(2, TimeUnit.SECONDS))
            } else {
                assertTrue(actual.isEmpty())
            }
        }
        assertEquals(if (ready) 1 else 0, connections.get())
        assertEquals("a refused job must not stop QEMU's companion", 1L, stopped.count)
    }

    fun verifyShutdown() {
        assertTrue(stopped.await(8, TimeUnit.SECONDS))
        // Prove no listener remains accepting connections before checking rebind.
        assertThrows(IOException::class.java) { Socket(host, port).use {} }
        // Match DistccTcpVsockBridge's SO_REUSEADDR bind so a client connection
        // closed by the server during verifySubmission() (TIME_WAIT on Linux)
        // does not cause a false BindException while an active listener still fails.
        ServerSocket().use { rebind ->
            rebind.reuseAddress = true
            rebind.bind(InetSocketAddress(host, port), 1)
            assertEquals(port, rebind.localPort)
        }
    }

    override fun close() {
        lane.disarm(owner)
        peer.close()
    }
}
