package io.github.nyzeep.orchestella

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.function.BooleanSupplier

class LanSshServerLifecycleTest {

    private class FakeNetworkMonitor(initial: LanSshServer.Link?) : LanSshServer.NetworkMonitor {
        @Volatile
        private var current: LanSshServer.Link? = initial
        private val listeners = CopyOnWriteArrayList<LanSshServer.NetworkMonitor.Listener>()

        override fun currentLink(): LanSshServer.Link? = current

        override fun register(listener: LanSshServer.NetworkMonitor.Listener): AutoCloseable {
            listeners.add(listener)
            return AutoCloseable { listeners.remove(listener) }
        }

        fun emit(next: LanSshServer.Link?) {
            current = next
            for (listener in listeners) {
                listener.onLinkChanged(next)
            }
        }
    }

    private class FakeGuestBackend(override val marker: String) : LanSshServer.GuestHandle {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val aliveFlag = AtomicBoolean(true)
        val closeCalls = AtomicInteger(0)
        private val sockets = CopyOnWriteArrayList<Socket>()

        private val acceptThread = Thread({
            while (aliveFlag.get()) {
                try {
                    val client = server.accept()
                    sockets.add(client)
                    Thread({
                        try {
                            client.getOutputStream().write(
                                "SSH-2.0-OpenSSH_9.6 orch-$marker\r\n".toByteArray(StandardCharsets.US_ASCII),
                            )
                            client.getOutputStream().flush()
                            val inp = client.getInputStream()
                            val buf = ByteArray(256)
                            while (aliveFlag.get() && !client.isClosed) {
                                val n = inp.read(buf)
                                if (n < 0) break
                                client.getOutputStream().write(buf, 0, n)
                                client.getOutputStream().flush()
                            }
                        } catch (_: Exception) {
                        }
                    }, "fake-guest-echo").apply { isDaemon = true }.start()
                } catch (_: Exception) {
                    break
                }
            }
        }, "fake-guest-accept").apply {
            isDaemon = true
            start()
        }

        override fun localPort(): Int = server.localPort
        override fun fingerprint(): String = "SHA256:FakeHostKey_$marker"
        override fun alive(): Boolean = aliveFlag.get()

        override fun close() {
            if (aliveFlag.compareAndSet(true, false)) {
                closeCalls.incrementAndGet()
                runCatching { server.close() }
                for (s in sockets) runCatching { s.close() }
            }
        }
    }

    private class FakeRuntime(private val id: String) : LanSshServer.RuntimeLookup {
        @Volatile var generation = "gen-1"
        @Volatile var epoch = 1L
        @Volatile var valid = true
        @Volatile var stopIntent = PersistentTerminalSessionPool.StopIntent.NONE
        val inspectFailuresRemaining = AtomicInteger(0)
        @Volatile var beforeInspect: (() -> Unit)? = null
        @Volatile var beforeGuestOpen: (() -> Unit)? = null
        @Volatile var openGuestException: Exception? = null
        val openCount = AtomicInteger(0)
        val openedGuests = CopyOnWriteArrayList<FakeGuestBackend>()
        val openedAccesses = CopyOnWriteArrayList<LanSshPolicy.Access>()
        val onExitCallbacks = CopyOnWriteArrayList<Runnable>()

        override fun inspect(id: String): LanSshServer.RuntimeSnapshot {
            beforeInspect?.invoke()
            if (inspectFailuresRemaining.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) {
                throw java.io.IOException("需要已就绪的转发引擎和独立终端通道，请等待实例启动")
            }
            val capturedGen = generation
            val capturedEpoch = epoch
            return object : LanSshServer.RuntimeSnapshot {
                override val instanceId: String = id
                override val generation: String = capturedGen
                override val epoch: Long = capturedEpoch
                override val stopIntent: PersistentTerminalSessionPool.StopIntent
                    get() = this@FakeRuntime.stopIntent

                override fun isStillValid(): Boolean =
                    valid &&
                        this@FakeRuntime.stopIntent == PersistentTerminalSessionPool.StopIntent.NONE &&
                        this@FakeRuntime.generation == capturedGen &&
                        this@FakeRuntime.epoch == capturedEpoch

                override fun openGuest(
                    access: LanSshPolicy.Access,
                    script: String,
                    onExit: Runnable,
                ): LanSshServer.GuestHandle {
                    val idx = openCount.incrementAndGet()
                    beforeGuestOpen?.invoke()
                    openGuestException?.let { throw it }
                    openedAccesses.add(access)
                    onExitCallbacks.add(onExit)
                    return FakeGuestBackend("m$idx").also { openedGuests.add(it) }
                }
            }
        }

        override fun currentStopIntent(id: String): PersistentTerminalSessionPool.StopIntent = stopIntent
    }

    private class LoopbackTestEndpointOps : LanSshRelay.EndpointOps {
        @Volatile var lastBoundSubnet: LanSshPolicy.Subnet? = null
        val activeListeners = CopyOnWriteArrayList<ServerSocket>()

        override fun bind(subnet: LanSshPolicy.Subnet, port: Int, backlog: Int): ServerSocket {
            lastBoundSubnet = subnet
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), backlog)
            activeListeners.add(ss)
            return ss
        }

        override fun permits(subnet: LanSshPolicy.Subnet, client: Socket): Boolean = true
    }

    private fun link(id: String, ip: String): LanSshServer.Link =
        LanSshServer.Link(id, "wlan0", InetAddress.getByName(ip) as Inet4Address, 24)

    private fun validEd25519Key(): String {
        val out = ByteArrayOutputStream()
        val type = "ssh-ed25519".toByteArray(StandardCharsets.US_ASCII)
        out.write(byteArrayOf(0, 0, 0, type.size.toByte()))
        out.write(type)
        out.write(byteArrayOf(0, 0, 0, 32))
        out.write(ByteArray(32) { (it + 7).toByte() })
        val b64 = java.util.Base64.getEncoder().encodeToString(out.toByteArray())
        return "ssh-ed25519 $b64 test@lan"
    }

    private fun waitUntil(timeoutMs: Long = 3000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(20)
        }
        assertTrue("Condition timed out after ${timeoutMs}ms", predicate())
    }

    @Test
    fun tracksClientsAndDisconnectsSingleClientWithoutClosingOthers() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val registry = ServerLeaseRegistry()
        val runtime = FakeRuntime("inst-1")
        val monitor = FakeNetworkMonitor(link("n1", "192.168.10.2"))
        val ops = LoopbackTestEndpointOps()
        val now = AtomicLong(1000L)
        val coordinator = LanSshServer.Coordinator(
            runtimeLookup = runtime,
            leaseRegistry = registry,
            scheduler = scheduler,
            clockMs = { now.get() },
            endpointOps = ops,
            scriptSupplier = { "# test script" },
        )
        try {
            val grant = coordinator.prepare(
                id = "inst-1",
                account = "dev",
                port = 2222,
                publicKey = validEd25519Key(),
                monitor = monitor,
            )
            val lease = coordinator.reserve(monitor, grant)
            coordinator.start(lease)

            assertEquals(1, registry.lanSshLeaseCount())
            assertEquals("READY", coordinator.status("inst-1")["networkState"])

            val port = ops.activeListeners.last().localPort
            val c1 = Socket("127.0.0.1", port)
            val c2 = Socket("127.0.0.1", port)
            try {
                c1.soTimeout = 2000
                c2.soTimeout = 2000
                val bannerBuf = ByteArray(64)
                assertTrue(c1.getInputStream().read(bannerBuf) > 0)
                assertTrue(c2.getInputStream().read(bannerBuf) > 0)

                waitUntil {
                    @Suppress("UNCHECKED_CAST")
                    (coordinator.listConnections("inst-1")["connections"] as List<Map<String, Any?>>).size == 2 &&
                        registry.totalLanSshClients() == 2
                }
                assertEquals(2, registry.totalLanSshClients())

                @Suppress("UNCHECKED_CAST")
                val conns = coordinator.listConnections("inst-1")["connections"] as List<Map<String, Any?>>
                val firstId = conns.first { (it["remotePort"] as Int) == c1.localPort }["id"] as String
                coordinator.disconnectClient("inst-1", firstId, grant.token)

                waitUntil {
                    @Suppress("UNCHECKED_CAST")
                    (coordinator.listConnections("inst-1")["connections"] as List<Map<String, Any?>>).size == 1 &&
                        registry.totalLanSshClients() == 1
                }
                assertEquals(1, registry.totalLanSshClients())

                // Second client still echoes through the guest.
                c2.getOutputStream().write("PING".toByteArray(StandardCharsets.US_ASCII))
                c2.getOutputStream().flush()
                val echo = ByteArray(4)
                assertEquals(4, c2.getInputStream().read(echo))
                assertEquals("PING", String(echo, StandardCharsets.US_ASCII))
            } finally {
                runCatching { c1.close() }
                runCatching { c2.close() }
            }
        } finally {
            coordinator.stop("inst-1", null)
            for (g in runtime.openedGuests) runCatching { g.close() }
            scheduler.shutdownNow()
        }
    }

    @Test
    fun rebindsOnIpChangeAndRecoversFromTotalLanDropWithoutKillingGuest() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val registry = ServerLeaseRegistry()
        val runtime = FakeRuntime("inst-2")
        val monitor = FakeNetworkMonitor(link("n1", "192.168.10.2"))
        val ops = LoopbackTestEndpointOps()
        val now = AtomicLong(1000L)
        val coordinator = LanSshServer.Coordinator(
            runtimeLookup = runtime,
            leaseRegistry = registry,
            scheduler = scheduler,
            clockMs = { now.get() },
            endpointOps = ops,
            scriptSupplier = { "# test script" },
        )
        try {
            val grant = coordinator.prepare(
                id = "inst-2",
                account = "dev",
                port = 2222,
                publicKey = validEd25519Key(),
                monitor = monitor,
            )
            val lease = coordinator.reserve(monitor, grant)
            coordinator.start(lease)

            // IP change on Wi-Fi should rebind relay & update Grant.link without closing guest.
            monitor.emit(link("n1", "192.168.20.9"))
            @Suppress("UNCHECKED_CAST")
            val activeAfterRebind = coordinator.status("inst-2")["active"] as Map<String, Any?>
            assertEquals("192.168.20.9", activeAfterRebind["address"])
            assertEquals("READY", coordinator.status("inst-2")["networkState"])
            assertEquals("192.168.20.9", ops.lastBoundSubnet?.address?.hostAddress)
            assertEquals(0, runtime.openedGuests.single().closeCalls.get())

            // Total LAN loss enters WAITING_FOR_NETWORK and preserves guest.
            monitor.emit(null)
            assertEquals("WAITING_FOR_NETWORK", coordinator.status("inst-2")["networkState"])
            assertEquals(0, runtime.openedGuests.single().closeCalls.get())

            // LAN comes back with a new address -> rebinds and returns to READY.
            monitor.emit(link("n2", "192.168.30.15"))
            @Suppress("UNCHECKED_CAST")
            val activeRecovered = coordinator.status("inst-2")["active"] as Map<String, Any?>
            assertEquals("192.168.30.15", activeRecovered["address"])
            assertEquals("READY", coordinator.status("inst-2")["networkState"])
            assertEquals(0, runtime.openedGuests.single().closeCalls.get())
        } finally {
            coordinator.stop("inst-2", null)
            for (g in runtime.openedGuests) runCatching { g.close() }
            scheduler.shutdownNow()
        }
    }

    @Test
    fun watchdogRestartReprovisionsFreshGuestWhenArmedAndDisarmsOnExplicitStop() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val registry = ServerLeaseRegistry()
        val runtime = FakeRuntime("inst-3")
        val monitor = FakeNetworkMonitor(link("n1", "192.168.10.2"))
        val ops = LoopbackTestEndpointOps()
        val now = AtomicLong(1000L)
        val coordinator = LanSshServer.Coordinator(
            runtimeLookup = runtime,
            leaseRegistry = registry,
            scheduler = scheduler,
            clockMs = { now.get() },
            endpointOps = ops,
            scriptSupplier = { "# test script" },
        )
        try {
            val grant = coordinator.prepare(
                id = "inst-3",
                account = "dev",
                port = 2222,
                publicKey = validEd25519Key(),
                allowTcpForwarding = true,
                permitOpenTargets = listOf("127.0.0.1:8080"),
                maxClients = 4,
                idleTimeoutMs = 120_000L,
                autoResumeOnRestart = true,
                monitor = monitor,
            )
            val lease = coordinator.reserve(monitor, grant)
            coordinator.start(lease)
            val firstToken = grant.token

            // Simulate unexpected runtime crash (StopIntent.NONE).
            runtime.valid = false
            runtime.onExitCallbacks[0].run()
            waitUntil {
                coordinator.status("inst-3")["active"] == null &&
                    registry.lanSshLeaseCount() == 0
            }
            assertEquals(0, registry.lanSshLeaseCount())
            assertTrue(coordinator.isAutoResumeArmed("inst-3"))

            // Watchdog brings the instance back with new generation & epoch.
            runtime.generation = "gen-2"
            runtime.epoch = 2L
            runtime.valid = true
            assertTrue(coordinator.onInstanceRestarted("inst-3", monitor))

            assertEquals(2, runtime.openCount.get())
            assertEquals(1, registry.lanSshLeaseCount())
            assertEquals("READY", coordinator.status("inst-3")["networkState"])
            val secondToken = coordinator.activeGrantToken("inst-3")
            assertNotNull(secondToken)
            assertNotEquals(firstToken, secondToken)
            assertNotEquals(runtime.openedGuests[0].marker, runtime.openedGuests[1].marker)
            assertTrue(runtime.openedAccesses[1].allowTcpForwarding)
            assertEquals(listOf("127.0.0.1:8080"), runtime.openedAccesses[1].permitOpenTargets)

            // Intentional stop disarms auto-resume so future restarts stay stopped.
            coordinator.stop("inst-3", secondToken)
            assertFalse(coordinator.isAutoResumeArmed("inst-3"))
            assertNull(coordinator.status("inst-3")["active"])
            assertFalse(coordinator.onInstanceRestarted("inst-3", monitor))
            assertEquals(2, runtime.openCount.get())

            // Explicit stop intent captured before runtime exits also disarms auto-resume.
            val grant2 = coordinator.prepare(
                id = "inst-3",
                account = "dev",
                port = 2222,
                publicKey = validEd25519Key(),
                autoResumeOnRestart = true,
                monitor = monitor,
            )
            val lease2 = coordinator.reserve(monitor, grant2)
            coordinator.start(lease2)
            assertTrue(coordinator.isAutoResumeArmed("inst-3"))
            runtime.stopIntent = PersistentTerminalSessionPool.StopIntent.GRACEFUL
            runtime.valid = false
            runtime.onExitCallbacks.last().run()
            // Even if session registry clears immediately after onExit fires:
            runtime.stopIntent = PersistentTerminalSessionPool.StopIntent.NONE
            waitUntil { coordinator.status("inst-3")["active"] == null }
            assertFalse(coordinator.isAutoResumeArmed("inst-3"))
        } finally {
            coordinator.stop("inst-3", null)
            for (g in runtime.openedGuests) runCatching { g.close() }
            scheduler.shutdownNow()
        }
    }

    @Test
    fun rebindBindFailurePreservesBindErrorAndDoesNotFalselyArmCrashRecovery() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val registry = ServerLeaseRegistry()
        val runtime = FakeRuntime("inst-bind-fail")
        val monitor = FakeNetworkMonitor(link("n1", "192.168.10.2"))
        val failNextBind = AtomicBoolean(false)
        val ops = object : LanSshRelay.EndpointOps {
            override fun bind(subnet: LanSshPolicy.Subnet, port: Int, backlog: Int): ServerSocket {
                if (failNextBind.get()) {
                    throw java.net.BindException("port busy on new interface")
                }
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), backlog)
                return ss
            }

            override fun permits(subnet: LanSshPolicy.Subnet, client: Socket): Boolean = true
        }
        val coordinator = LanSshServer.Coordinator(
            runtimeLookup = runtime,
            leaseRegistry = registry,
            scheduler = scheduler,
            clockMs = { 1000L },
            endpointOps = ops,
            scriptSupplier = { "# test script" },
        )
        try {
            val grant = coordinator.prepare(
                id = "inst-bind-fail",
                account = "dev",
                port = 2222,
                publicKey = validEd25519Key(),
                autoResumeOnRestart = true,
                monitor = monitor,
            )
            val lease = coordinator.reserve(monitor, grant)
            coordinator.start(lease)
            assertTrue(coordinator.isAutoResumeArmed("inst-bind-fail"))

            failNextBind.set(true)
            monitor.emit(link("n2", "192.168.20.9"))
            waitUntil { coordinator.status("inst-bind-fail")["active"] == null }
            assertFalse(coordinator.isAutoResumeArmed("inst-bind-fail"))
            assertEquals(
                "新网络端口绑定失败，局域网接入已关闭",
                coordinator.status("inst-bind-fail")["message"],
            )
        } finally {
            coordinator.stop("inst-bind-fail", null)
            for (g in runtime.openedGuests) runCatching { g.close() }
            scheduler.shutdownNow()
        }
    }

    @Test
    fun restartWhileOfflineArmsNetworkWatcherAndAutoResumesWhenLanReturns() {
        val scheduler = Executors.newScheduledThreadPool(2)
        val registry = ServerLeaseRegistry()
        val runtime = FakeRuntime("inst-offline-resume")
        val monitor = FakeNetworkMonitor(link("n1", "192.168.10.2"))
        val ops = LoopbackTestEndpointOps()
        val coordinator = LanSshServer.Coordinator(
            runtimeLookup = runtime,
            leaseRegistry = registry,
            scheduler = scheduler,
            clockMs = { 1000L },
            endpointOps = ops,
            readinessRetryDelayMs = 25L,
            readinessMaxRetries = 8,
            pendingNetworkPollMs = 50L,
            pendingNetworkTimeoutMs = 10_000L,
            scriptSupplier = { "# test script" },
        )
        try {
            val grant = coordinator.prepare(
                id = "inst-offline-resume",
                account = "dev",
                port = 2222,
                publicKey = validEd25519Key(),
                autoResumeOnRestart = true,
                monitor = monitor,
            )
            val lease = coordinator.reserve(monitor, grant)
            coordinator.start(lease)

            // Crash while Wi-Fi is down.
            monitor.emit(null)
            runtime.valid = false
            runtime.onExitCallbacks[0].run()
            waitUntil { coordinator.status("inst-offline-resume")["active"] == null }
            assertTrue(coordinator.isAutoResumeArmed("inst-offline-resume"))

            // Watchdog restarts instance while device is STILL offline.
            runtime.generation = "gen-2"
            runtime.epoch = 2L
            runtime.valid = true
            assertFalse(coordinator.onInstanceRestarted("inst-offline-resume", monitor))
            assertTrue(coordinator.hasPendingRecovery("inst-offline-resume"))
            assertEquals("WAITING_FOR_NETWORK", coordinator.status("inst-offline-resume")["networkState"])

            // Wi-Fi reconnects -> watcher automatically resumes LAN SSH!
            monitor.emit(link("n2", "192.168.40.8"))
            waitUntil {
                coordinator.status("inst-offline-resume")["active"] != null &&
                    coordinator.status("inst-offline-resume")["networkState"] == "READY"
            }
            assertEquals(2, runtime.openCount.get())
            assertEquals(1, registry.lanSshLeaseCount())
            assertFalse(coordinator.hasPendingRecovery("inst-offline-resume"))
            @Suppress("UNCHECKED_CAST")
            val active = coordinator.status("inst-offline-resume")["active"] as Map<String, Any?>
            assertEquals("192.168.40.8", active["address"])

            // Explicit stop while waiting for network cancels watcher and prevents late resume.
            monitor.emit(null)
            runtime.valid = false
            runtime.onExitCallbacks.last().run()
            waitUntil { coordinator.status("inst-offline-resume")["active"] == null }
            runtime.generation = "gen-3"
            runtime.epoch = 3L
            runtime.valid = true
            assertFalse(coordinator.onInstanceRestarted("inst-offline-resume", monitor))
            assertTrue(coordinator.hasPendingRecovery("inst-offline-resume"))
            coordinator.onExplicitStop("inst-offline-resume")
            assertFalse(coordinator.hasPendingRecovery("inst-offline-resume"))
            assertFalse(coordinator.isAutoResumeArmed("inst-offline-resume"))
            monitor.emit(link("n3", "192.168.50.9"))
            Thread.sleep(120)
            assertNull(coordinator.status("inst-offline-resume")["active"])
            assertEquals(2, runtime.openCount.get())
        } finally {
            coordinator.stop("inst-offline-resume", null)
            for (g in runtime.openedGuests) runCatching { g.close() }
            scheduler.shutdownNow()
        }
    }

    @Test
    fun restartWithTransientNotReadyRuntimeRetriesBoundedlyAndRecovers() {
        val scheduler = Executors.newScheduledThreadPool(2)
        val registry = ServerLeaseRegistry()
        val runtime = FakeRuntime("inst-notready-resume")
        val monitor = FakeNetworkMonitor(link("n1", "192.168.10.2"))
        val ops = LoopbackTestEndpointOps()
        val coordinator = LanSshServer.Coordinator(
            runtimeLookup = runtime,
            leaseRegistry = registry,
            scheduler = scheduler,
            clockMs = { 1000L },
            endpointOps = ops,
            readinessRetryDelayMs = 25L,
            readinessMaxRetries = 8,
            pendingNetworkPollMs = 50L,
            pendingNetworkTimeoutMs = 10_000L,
            scriptSupplier = { "# test script" },
        )
        try {
            val grant = coordinator.prepare(
                id = "inst-notready-resume",
                account = "dev",
                port = 2222,
                publicKey = validEd25519Key(),
                autoResumeOnRestart = true,
                monitor = monitor,
            )
            val lease = coordinator.reserve(monitor, grant)
            coordinator.start(lease)

            runtime.valid = false
            runtime.onExitCallbacks[0].run()
            waitUntil { coordinator.status("inst-notready-resume")["active"] == null }

            // First 3 inspect() calls fail because forwarding engine / PTY / loopbackEpoch isn't ready yet.
            runtime.generation = "gen-2"
            runtime.epoch = 2L
            runtime.valid = true
            runtime.inspectFailuresRemaining.set(3)

            assertFalse(coordinator.onInstanceRestarted("inst-notready-resume", monitor))
            waitUntil {
                coordinator.status("inst-notready-resume")["active"] != null &&
                    coordinator.status("inst-notready-resume")["networkState"] == "READY"
            }
            assertEquals(2, runtime.openCount.get())
            assertEquals(1, registry.lanSshLeaseCount())
            assertFalse(coordinator.hasPendingRecovery("inst-notready-resume"))
        } finally {
            coordinator.stop("inst-notready-resume", null)
            for (g in runtime.openedGuests) runCatching { g.close() }
            scheduler.shutdownNow()
        }
    }

    @Test
    fun restartBeforeStaleLeaseOnExitTearsDownZombieLeaseAndRecovers() {
        val scheduler = Executors.newScheduledThreadPool(2)
        val registry = ServerLeaseRegistry()
        val runtime = FakeRuntime("inst-zombie")
        val monitor = FakeNetworkMonitor(link("n1", "192.168.10.2"))
        val ops = LoopbackTestEndpointOps()
        val coordinator = LanSshServer.Coordinator(
            runtimeLookup = runtime,
            leaseRegistry = registry,
            scheduler = scheduler,
            clockMs = { 1000L },
            endpointOps = ops,
            readinessRetryDelayMs = 25L,
            readinessMaxRetries = 5,
            pendingNetworkPollMs = 50L,
            pendingNetworkTimeoutMs = 10_000L,
            scriptSupplier = { "# test script" },
        )
        try {
            val grant = coordinator.prepare(
                id = "inst-zombie",
                account = "dev",
                port = 2222,
                publicKey = validEd25519Key(),
                autoResumeOnRestart = true,
                monitor = monitor,
            )
            val lease = coordinator.reserve(monitor, grant)
            coordinator.start(lease)
            val firstToken = grant.token

            // Watchdog restarts VM with gen-2 BEFORE old guest PTY onExit callback fires!
            runtime.generation = "gen-2"
            runtime.epoch = 2L
            runtime.valid = true
            assertFalse("stale lease has not fired onExit yet", lease.isEnded())

            assertTrue(
                "onInstanceRestarted must replace invalid zombie lease from gen-1",
                coordinator.onInstanceRestarted("inst-zombie", monitor),
            )
            assertEquals(2, runtime.openCount.get())
            assertEquals("READY", coordinator.status("inst-zombie")["networkState"])
            assertNotEquals(firstToken, coordinator.activeGrantToken("inst-zombie"))
            assertEquals(1, runtime.openedGuests[0].closeCalls.get())
        } finally {
            coordinator.stop("inst-zombie", null)
            for (g in runtime.openedGuests) runCatching { g.close() }
            scheduler.shutdownNow()
        }
    }

    @Test
    fun explicitStopDuringRecoveryLookupCannotPublishANewLease() {
        stopWhileRecovering(duringOpen = false)
    }

    @Test
    fun explicitStopDuringFailedGuestOpenCannotRearmRecovery() {
        stopWhileRecovering(duringOpen = true)
    }

    private fun stopWhileRecovering(duringOpen: Boolean) {
        val id = "inst-stop-race"
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val registry = ServerLeaseRegistry()
        val runtime = FakeRuntime(id)
        val monitor = FakeNetworkMonitor(link("n1", "192.168.10.2"))
        val ops = LoopbackTestEndpointOps()
        val coordinator = LanSshServer.Coordinator(
            runtimeLookup = runtime, leaseRegistry = registry, scheduler = scheduler,
            clockMs = { 1000L }, endpointOps = ops, scriptSupplier = { "# test" },
        )
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val block = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        try {
            val grant = coordinator.prepare(id, "dev", 2222, validEd25519Key(),
                autoResumeOnRestart = true, monitor = monitor)
            coordinator.start(coordinator.reserve(monitor, grant))
            runtime.generation = "gen-2"
            if (duringOpen) {
                runtime.beforeGuestOpen = block
                runtime.openGuestException = java.io.IOException("guest busy")
            } else {
                runtime.beforeInspect = block
            }
            val recovery = scheduler.submit<Boolean> { coordinator.onInstanceRestarted(id, monitor) }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            coordinator.stop(id, null)
            release.countDown()
            assertFalse(recovery.get(3, TimeUnit.SECONDS))
            // Drain any deferred cleanup before checking that no retry resurrected the grant.
            scheduler.submit {}.get(3, TimeUnit.SECONDS)
            assertFalse(coordinator.isAutoResumeArmed(id))
            assertFalse(coordinator.hasPendingRecovery(id))
            assertNull(coordinator.activeGrantToken(id))
            assertEquals(0, registry.lanSshLeaseCount())
            assertEquals(1, ops.activeListeners.size)
            assertEquals(if (duringOpen) 2 else 1, runtime.openCount.get())
        } finally {
            release.countDown()
            coordinator.stop(id, null)
            scheduler.shutdownNow()
        }
    }

    @Test
    fun offlineRecoveryDoesNotLoopInfinitelyOnFailureAndReportsExpiry() {
        val scheduler = Executors.newScheduledThreadPool(2)
        val registry = ServerLeaseRegistry()
        val runtime = FakeRuntime("inst-bounded")
        val monitor = FakeNetworkMonitor(link("n1", "192.168.10.2"))
        val ops = LoopbackTestEndpointOps()
        val coordinator = LanSshServer.Coordinator(
            runtimeLookup = runtime,
            leaseRegistry = registry,
            scheduler = scheduler,
            clockMs = { 1000L },
            endpointOps = ops,
            readinessRetryDelayMs = 20L,
            readinessMaxRetries = 2,
            pendingNetworkPollMs = 25L,
            pendingNetworkTimeoutMs = 250L,
            scriptSupplier = { "# test script" },
        )
        try {
            val grant = coordinator.prepare(
                id = "inst-bounded",
                account = "dev",
                port = 2222,
                publicKey = validEd25519Key(),
                autoResumeOnRestart = true,
                monitor = monitor,
            )
            val lease = coordinator.reserve(monitor, grant)
            coordinator.start(lease)

            // 1. Offline restart -> network returns -> transient openGuest failure must terminate
            // cleanly after 1 + readinessMaxRetries attempts (never reset infinitely by pollFuture!).
            monitor.emit(null)
            runtime.valid = false
            runtime.onExitCallbacks[0].run()
            waitUntil { coordinator.status("inst-bounded")["active"] == null }
            runtime.generation = "gen-2"
            runtime.epoch = 2L
            runtime.valid = true
            val privateText = "private notes.zip archive import cancelled"
            runtime.openGuestException = java.io.IOException(privateText)
            assertFalse(coordinator.onInstanceRestarted("inst-bounded", monitor))
            assertTrue(coordinator.hasPendingRecovery("inst-bounded"))

            val opensBefore = runtime.openCount.get()
            monitor.emit(link("n2", "192.168.40.8"))
            waitUntil { !coordinator.hasPendingRecovery("inst-bounded") }
            Thread.sleep(100)
            assertEquals(
                "bounded retries must stop at 1 initial + 2 retries without poll loop reset",
                opensBefore + 3,
                runtime.openCount.get(),
            )

            // 2. Permanent PrerequisiteException fails closed immediately on first attempt (0 retries).
            assertEquals(LanSshServer.Notice.SERVICE_FAILED.text, coordinator.status("inst-bounded")["message"])
            runtime.beforeInspect = { throw java.io.IOException(privateText) }
            assertFalse(coordinator.onInstanceRestarted("inst-bounded", monitor))
            waitUntil { !coordinator.hasPendingRecovery("inst-bounded") }
            assertEquals(LanSshServer.Notice.RUNTIME_FAILED.text, coordinator.status("inst-bounded")["message"])
            runtime.beforeInspect = null
            runtime.openGuestException = LanSshGuest.PrerequisiteException("server", "no sshd")
            val opensBeforePrereq = runtime.openCount.get()
            assertFalse(coordinator.onInstanceRestarted("inst-bounded", monitor))
            assertFalse(coordinator.hasPendingRecovery("inst-bounded"))
            assertEquals(opensBeforePrereq + 1, runtime.openCount.get())

            // 3. Offline expiry timeout cleans up pending recovery and updates user-visible notice.
            runtime.openGuestException = null
            monitor.emit(null)
            assertFalse(coordinator.onInstanceRestarted("inst-bounded", monitor))
            assertTrue(coordinator.hasPendingRecovery("inst-bounded"))
            waitUntil(1500L) { !coordinator.hasPendingRecovery("inst-bounded") }
            assertEquals("STOPPED", coordinator.status("inst-bounded")["networkState"])
            assertTrue(
                (coordinator.status("inst-bounded")["message"] as String?).orEmpty().contains("超时"),
            )
        } finally {
            coordinator.stop("inst-bounded", null)
            for (g in runtime.openedGuests) runCatching { g.close() }
            scheduler.shutdownNow()
        }
    }

    @Test
    fun blockingRecoveryExecutesOnDedicatedExecutorWithoutStarvingScheduler() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val recoveryExec = Executors.newSingleThreadExecutor()
        val registry = ServerLeaseRegistry()
        val runtime = FakeRuntime("inst-offload")
        val monitor = FakeNetworkMonitor(link("n1", "192.168.10.2"))
        val ops = LoopbackTestEndpointOps()
        val coordinator = LanSshServer.Coordinator(
            runtimeLookup = runtime,
            leaseRegistry = registry,
            scheduler = scheduler,
            recoveryExecutor = recoveryExec,
            clockMs = { 1000L },
            endpointOps = ops,
            readinessRetryDelayMs = 20L,
            readinessMaxRetries = 4,
            pendingNetworkPollMs = 40L,
            pendingNetworkTimeoutMs = 10_000L,
            scriptSupplier = { "# test script" },
        )
        val enteredOpen = CountDownLatch(1)
        val releaseOpen = CountDownLatch(1)
        try {
            val grant = coordinator.prepare(
                id = "inst-offload",
                account = "dev",
                port = 2222,
                publicKey = validEd25519Key(),
                autoResumeOnRestart = true,
                monitor = monitor,
            )
            coordinator.start(coordinator.reserve(monitor, grant))

            monitor.emit(null)
            runtime.valid = false
            runtime.onExitCallbacks[0].run()
            waitUntil { coordinator.status("inst-offload")["active"] == null }

            runtime.generation = "gen-2"
            runtime.epoch = 2L
            runtime.valid = true
            runtime.beforeGuestOpen = {
                enteredOpen.countDown()
                check(releaseOpen.await(5, TimeUnit.SECONDS))
            }

            assertFalse(coordinator.onInstanceRestarted("inst-offload", monitor))
            monitor.emit(link("n2", "192.168.40.8"))
            assertTrue("recovery must start on dedicated executor", enteredOpen.await(2, TimeUnit.SECONDS))

            // While recovery is blocked inside openGuest, the single-threaded lifecycle scheduler
            // must remain completely responsive for immediate tasks / lease watchdogs.
            val schedulerResponsive = CountDownLatch(1)
            scheduler.execute { schedulerResponsive.countDown() }
            assertTrue(
                "single-threaded cleanup scheduler must not be blocked by in-flight SSH recovery",
                schedulerResponsive.await(500, TimeUnit.MILLISECONDS),
            )

            releaseOpen.countDown()
            waitUntil {
                coordinator.status("inst-offload")["active"] != null &&
                    coordinator.status("inst-offload")["networkState"] == "READY"
            }
        } finally {
            releaseOpen.countDown()
            coordinator.stop("inst-offload", null)
            for (g in runtime.openedGuests) runCatching { g.close() }
            recoveryExec.shutdownNow()
            scheduler.shutdownNow()
        }
    }
}
