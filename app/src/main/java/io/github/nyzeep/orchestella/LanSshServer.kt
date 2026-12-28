package io.github.nyzeep.orchestella

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMethodCodec
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine
import java.io.Closeable
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.BindException
import java.net.Inet4Address
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.BooleanSupplier
import java.util.function.IntConsumer
import java.util.function.LongSupplier
import java.util.function.Predicate

/**
 * Process-local, per-launch grants. Neither an Activity recreation nor a VM
 * reboot can issue a new grant. Saved loopback rules never appear on LAN.
 */
internal object LanSshServer {
    internal enum class Notice(val text: String) {
        EXIT("实例 SSH 已退出，局域网接入已关闭"),
        LISTENER("监听意外关闭，请重新检查端口"),
        CHANGED("实例或网络已变化，局域网接入已关闭"),
        REBIND("新网络端口绑定失败，局域网接入已关闭"),
        CANCELLED("已取消局域网 SSH 的启动"),
        OFFLINE("局域网已断开，正在等待可信 Wi-Fi 或有线私网恢复"),
        WAIT_RESTART("实例异常退出，等待重启后自动恢复局域网 SSH"),
        CLEANUP("局域网已关闭，本机临时转发清理未确认，请正常关闭实例"),
        RUNTIME_WAIT("实例已恢复，正在等待转发引擎与终端通道就绪后自动恢复 SSH"),
        NETWORK_WAIT("实例已恢复，等待局域网重新连接后重试 SSH"),
        SERVICE_WAIT("实例已恢复，正在等待 SSH 服务就绪后重试"),
        EXPIRED("等待局域网重连超时，请手动重新开启局域网 SSH"),
        RUNTIME_FAILED("无法确认实例和转发通道已就绪，请核对状态后手动开启局域网 SSH"),
        SERVICE_FAILED("自动恢复局域网 SSH 失败，请检查服务与网络后手动开启"),
    }

    private class InvalidAccess(val field: String) : IOException("SSH_INVALID_INPUT")

    private fun invalidAccess(error: IllegalArgumentException): IOException {
        val reason = error.message.orEmpty()
        return InvalidAccess(when {
            reason.startsWith("请填写") -> "account"
            reason.startsWith("端口须") -> "port"
            reason.startsWith("最大并发") -> "clients"
            reason.startsWith("空闲超时") -> "idle"
            reason.contains("转发") -> "forward"
            reason.contains("子网") || reason.contains("IPv4") -> "subnet"
            else -> "key"
        })
    }
    private const val TTL_MS = 120_000L
    private val cleanup: ScheduledExecutorService = Executors.newScheduledThreadPool(2) { task ->
        Thread(task, "ssh-lan-lifecycle").apply { isDaemon = true }
    }

    // A guest may take several seconds to initialise. Never hold Flutter's
    // serial channel while another running instance needs an immediate stop.
    private val starts: ExecutorService = ThreadPoolExecutor(
        0, 2, 15L, TimeUnit.SECONDS, SynchronousQueue(),
        { task -> Thread(task, "ssh-lan-start").apply { isDaemon = true } },
    )

    // Dedicated recovery executor so crash-watchdog auto-resume (which may wait
    // on guest PTY handshake / SSH probe) never blocks the single-threaded crash watchdog.
    private val recoveryStarts: ExecutorService = ThreadPoolExecutor(
        4, 4, 30L, TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue(16),
        { task -> Thread(task, "ssh-lan-recovery").apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }

    enum class NetworkState {
        STARTING,
        READY,
        WAITING_FOR_NETWORK,
        STOPPED,
    }

    data class Link(
        val networkId: String,
        val device: String,
        val address: Inet4Address,
        val prefix: Int,
    ) {
        val subnet = LanSshPolicy.Subnet(address, prefix)
    }

    interface NetworkMonitor {
        interface Listener {
            fun onLinkChanged(link: Link?)
        }

        fun currentLink(): Link?
        fun register(listener: Listener): AutoCloseable
    }

    class AndroidNetworkMonitor(private val cm: ConnectivityManager) : NetworkMonitor {
        override fun currentLink(): Link? {
            val network = cm.activeNetwork ?: return null
            if (!allowed(cm.getNetworkCapabilities(network))) return null
            return link(network, cm.getLinkProperties(network))
        }

        override fun register(listener: NetworkMonitor.Listener): AutoCloseable {
            val callback = object : ConnectivityManager.NetworkCallback() {
                // The default-network callbacks are ordered. A synchronous manager
                // query from a callback can still describe the previous network.
                private var active: Network? = null
                private var capabilities: NetworkCapabilities? = null
                private var properties: LinkProperties? = null

                override fun onLost(network: Network) {
                    if (active != network) return
                    active = null
                    listener.onLinkChanged(null)
                }

                override fun onAvailable(network: Network) {
                    if (active != null && active != network) listener.onLinkChanged(null)
                    active = network
                    capabilities = null
                    properties = null
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (active != network) return
                    capabilities = caps
                    publish(network)
                }

                override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) {
                    if (active != network) return
                    properties = props
                    publish(network)
                }

                private fun publish(network: Network) {
                    val caps = capabilities ?: return
                    if (!allowed(caps)) listener.onLinkChanged(null)
                    else properties?.let { listener.onLinkChanged(link(network, it)) }
                }
            }
            cm.registerDefaultNetworkCallback(callback)
            return AutoCloseable { runCatching { cm.unregisterNetworkCallback(callback) } }
        }
    }

    interface GuestHandle : Closeable {
        fun localPort(): Int
        val marker: String
        fun fingerprint(): String?
        fun alive(): Boolean
        fun renew(): Boolean = alive()
    }

    interface RuntimeSnapshot {
        val instanceId: String
        val generation: String
        val epoch: Long
        val stopIntent: PersistentTerminalSessionPool.StopIntent
        fun isStillValid(): Boolean
        fun openGuest(access: LanSshPolicy.Access, script: String, onExit: Runnable): GuestHandle
    }

    interface RuntimeLookup {
        fun inspect(id: String): RuntimeSnapshot
        fun currentStopIntent(id: String): PersistentTerminalSessionPool.StopIntent
    }

    private fun allowed(caps: NetworkCapabilities?): Boolean = caps != null &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
        (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))

    private fun link(network: Network, properties: LinkProperties?): Link? {
        val device = properties?.interfaceName?.takeIf { it.isNotBlank() } ?: return null
        val candidate = properties.linkAddresses.singleOrNull {
            it.address is Inet4Address && it.address.isSiteLocalAddress
        } ?: return null
        return runCatching {
            Link(
                network.networkHandle.toString(),
                device,
                candidate.address as Inet4Address,
                candidate.prefixLength,
            )
        }.getOrNull()
    }

    // Unlike a restarted QEMU gateway, UML preserves its adapter across
    // reconnects. Only the authenticated loopback epoch identifies the route.
    private fun epoch(engine: PortForwardingEngine.Live): Long =
        (engine as? UmlPasstNetwork)?.loopbackEpoch() ?: 1L

    private fun live(id: String): ExecutionSession {
        val session = ExecutionSessionRegistry.get(id) ?: throw IOException("请先启动所选实例")
        if (ExecutionSessionRegistry.stopIntent(id, session) != PersistentTerminalSessionPool.StopIntent.NONE ||
            (session is RuntimeOwnedSession && !session.isRuntimeAlive)
        ) throw IOException("实例正在停止，请等待重新启动")
        return session
    }

    private class AndroidRuntimeSnapshot(
        override val instanceId: String,
        override val generation: String,
        override val epoch: Long,
        session: ExecutionSession,
        engine: PortForwardingEngine.Live,
    ) : RuntimeSnapshot {
        private val sessionRef = WeakReference(session)
        private val engineRef = WeakReference(engine)

        override val stopIntent: PersistentTerminalSessionPool.StopIntent
            get() {
                val current = ExecutionSessionRegistry.get(instanceId)
                    ?: return PersistentTerminalSessionPool.StopIntent.NONE
                return ExecutionSessionRegistry.stopIntent(instanceId, current)
            }

        override fun isStillValid(): Boolean = runCatching {
            val expectedSession = sessionRef.get() ?: return false
            val expectedEngine = engineRef.get() ?: return false
            live(instanceId) === expectedSession &&
                ExecutionSessionRegistry.generation(instanceId, expectedSession) == generation &&
                expectedSession.portForwardingEngine() === expectedEngine &&
                expectedEngine.isRunning &&
                epoch(expectedEngine) == epoch
        }.getOrDefault(false)

        override fun openGuest(
            access: LanSshPolicy.Access,
            script: String,
            onExit: Runnable,
        ): GuestHandle {
            val expectedSession = sessionRef.get() ?: throw IOException("实例会话已失效")
            val expectedEngine = engineRef.get() ?: throw IOException("转发引擎已失效")
            if (live(instanceId) !== expectedSession ||
                expectedSession.portForwardingEngine() !== expectedEngine
            ) {
                throw IOException("实例或转发引擎已更换，请重新确认")
            }
            val guest = LanSshGuest.open(expectedSession, expectedEngine, access, script, onExit)
            return object : GuestHandle {
                override fun localPort(): Int = guest.localPort()
                override val marker: String get() = guest.marker
                override fun fingerprint(): String? = guest.fingerprint()
                override fun alive(): Boolean = guest.alive()
                override fun renew(): Boolean = guest.renew()
                override fun close() = guest.close()
            }
        }
    }

    private object AndroidRuntimeLookup : RuntimeLookup {
        override fun inspect(id: String): RuntimeSnapshot {
            val session = live(id)
            val engine = session.portForwardingEngine()
            if (engine?.isRunning != true || session.secondaryTerminals()?.available() != true) {
                throw IOException("需要已就绪的转发引擎和独立终端通道，请等待实例启动")
            }
            val route = epoch(engine)
            if (route <= 0L) throw IOException("实例网络仍在连接，请稍后重试")
            val generation = ExecutionSessionRegistry.generation(id, session) ?: throw IOException("实例已变化")
            return AndroidRuntimeSnapshot(id, generation, route, session, engine)
        }

        override fun currentStopIntent(id: String): PersistentTerminalSessionPool.StopIntent {
            val session = ExecutionSessionRegistry.get(id)
                ?: return PersistentTerminalSessionPool.StopIntent.NONE
            return ExecutionSessionRegistry.stopIntent(id, session)
        }
    }

    internal class Grant(
        val id: String,
        val access: LanSshPolicy.Access,
        @Volatile var link: Link,
        val runtime: RuntimeSnapshot,
        val token: String = UUID.randomUUID().toString(),
        val created: Long = SystemClock.elapsedRealtime(),
    ) {
        fun summary(): Map<String, Any?> = mapOf(
            "instanceId" to id,
            "address" to link.address.hostAddress,
            "port" to access.port,
            "account" to access.account,
            "clientFingerprint" to access.fingerprint,
            "token" to token,
            "allowTcpForwarding" to access.allowTcpForwarding,
            "permitOpenTargets" to access.permitOpenTargets,
            "maxClients" to access.maxClients,
            "idleTimeoutMs" to access.idleTimeoutMs,
            "autoResumeOnRestart" to access.autoResumeOnRestart,
        )
    }

    internal class Coordinator(
        private val runtimeLookup: RuntimeLookup = AndroidRuntimeLookup,
        private val leaseRegistry: ServerLeaseRegistry = ServerLeaseRegistry.getInstance(),
        private val scheduler: ScheduledExecutorService = cleanup,
        private val recoveryExecutor: ExecutorService = scheduler,
        private val clockMs: () -> Long = SystemClock::elapsedRealtime,
        private val prober: (Int, String, BooleanSupplier) -> Unit = { port, marker, valid ->
            LanSshRelay.probe(port, marker, valid)
        },
        private val endpointOps: LanSshRelay.EndpointOps? = null,
        private val readinessRetryDelayMs: Long = 500L,
        private val readinessMaxRetries: Int = 20,
        private val pendingNetworkPollMs: Long = 2_000L,
        private val pendingNetworkTimeoutMs: Long = 10L * 60_000L,
        private val scriptSupplier: () -> String,
    ) {
        private val leases = ConcurrentHashMap<String, Lease>()
        private val notices = ConcurrentHashMap<String, Notice>()
        private val resumeProfiles = ConcurrentHashMap<String, LanSshPolicy.Access>()
        private val pendingRecoveries = ConcurrentHashMap<String, PendingRecovery>()
        // Serialize revocation with lease publication. Never wait on guest, network or lease
        // callbacks under this lock: a user stop must work even during a blocked handshake.
        private val authorizationLock = Any()

        private inner class PendingRecovery(
            val instanceId: String,
            val monitor: NetworkMonitor,
            val access: LanSshPolicy.Access,
        ) {
            val cancelled = AtomicBoolean(false)
            val inFlight = AtomicBoolean(false)
            val waitingForNetwork = AtomicBoolean(false)
            @Volatile var networkRegistration: AutoCloseable? = null
            @Volatile var retryFuture: ScheduledFuture<*>? = null
            @Volatile var pollFuture: ScheduledFuture<*>? = null
            @Volatile var expiryFuture: ScheduledFuture<*>? = null

            fun isCurrent(): Boolean = !cancelled.get() &&
                pendingRecoveries[instanceId] === this && resumeProfiles[instanceId] === access

            // Registrations may complete after stop() detached the pending task. Publish
            // under the same lock as cancellation, or dispose of the late result.
            fun installIfCurrent(install: () -> Unit): Boolean = synchronized(authorizationLock) {
                if (!isCurrent()) return@synchronized false
                install()
                true
            }

            fun cancel() {
                synchronized(authorizationLock) {
                    if (!cancelled.compareAndSet(false, true)) return
                    pendingRecoveries.remove(instanceId, this)
                }
                waitingForNetwork.set(false)
                retryFuture?.cancel(false)
                retryFuture = null
                pollFuture?.cancel(false)
                pollFuture = null
                expiryFuture?.cancel(false)
                expiryFuture = null
                val reg = networkRegistration
                networkRegistration = null
                runCatching { reg?.close() }
            }
        }

        inner class Lease(
            val grant: Grant,
            private val monitor: NetworkMonitor,
            private val recoveryCurrent: (() -> Boolean)? = null,
        ) : NetworkMonitor.Listener {
            private val ended = AtomicBoolean()
            private val revoking = AtomicBoolean()
            @Volatile private var stopRequested = false
            @Volatile private var endedByGuestExit = false
            private var monitorRegistration: AutoCloseable? = null
            @Volatile private var guest: GuestHandle? = null
            @Volatile private var relay: LanSshRelay? = null
            @Volatile private var ready = false
            @Volatile private var networkState: NetworkState = NetworkState.STARTING
            private var watchdog: ScheduledFuture<*>? = null

            fun isEnded(): Boolean = ended.get()

            fun networkStateName(): String =
                if (ended.get()) NetworkState.STOPPED.name else networkState.name

            fun connections(): List<Map<String, Any?>> =
                relay?.listConnections()?.map { it.toMap() } ?: emptyList()

            fun disconnectClient(connectionId: String): Boolean {
                val activeRelay = relay ?: return false
                val disconnected = activeRelay.disconnectClient(connectionId)
                if (disconnected) {
                    leaseRegistry.updateLanSshClientCount(grant.id, activeRelay.activeClientCount())
                }
                return disconnected
            }

            fun status(): Map<String, Any?>? {
                if (ended.get()) return null
                val base = grant.summary() + mapOf(
                    "networkState" to networkState.name,
                    "rejectedCount" to (relay?.rejectedCount() ?: 0L),
                )
                if (!ready && networkState == NetworkState.STARTING) {
                    return base + ("starting" to true)
                }
                return base + mapOf(
                    "hostFingerprint" to guest?.fingerprint(),
                    "connections" to connections(),
                )
            }

            private fun instanceValid(): Boolean = !stopRequested && !ended.get() && runCatching {
                grant.runtime.isStillValid() && guest?.alive() != false
            }.getOrDefault(false)

            private fun valid(): Boolean = instanceValid() &&
                networkState == NetworkState.READY &&
                grant.link == monitor.currentLink()

            @Synchronized
            fun start(script: String) {
                if (stopRequested || ended.get() || recoveryCurrent?.invoke() == false ||
                    !grant.runtime.isStillValid() || grant.link != monitor.currentLink()
                ) {
                    throw IOException("网络或实例已变化，请重新确认")
                }
                monitorRegistration = monitor.register(this)
                guest = grant.runtime.openGuest(grant.access, script, Runnable {
                    revoke(Notice.EXIT, intentional = false, guestExited = true)
                })
                val service = checkNotNull(guest)
                val readySupplier = BooleanSupplier {
                    !stopRequested && !ended.get() && recoveryCurrent?.invoke() != false &&
                        grant.runtime.isStillValid() &&
                        guest?.alive() != false &&
                        grant.link == monitor.currentLink()
                }
                prober(service.localPort(), service.marker, readySupplier)
                if (!readySupplier.asBoolean) throw IOException("网络或实例已变化，未开放端口")

                val peerFilter = Predicate<InetAddress> { addr ->
                    val subnets = grant.access.allowedSubnets
                    subnets.isEmpty() || subnets.any { it.contains(addr) }
                }
                val listener = LanSshRelay(
                    grant.link.subnet,
                    grant.access.port,
                    service.localPort(),
                    service.marker,
                    grant.access.maxClients,
                    grant.access.idleTimeoutMs,
                    peerFilter,
                    endpointOps,
                    LongSupplier { clockMs() },
                    BooleanSupplier { valid() },
                    Runnable { revoke(Notice.LISTENER, intentional = false) },
                    IntConsumer { count -> leaseRegistry.updateLanSshClientCount(grant.id, count) },
                )
                relay = listener
                if (!readySupplier.asBoolean) throw IOException("网络或实例已变化，未开放端口")
                synchronized(authorizationLock) {
                    if (stopRequested || ended.get() || leases[grant.id] !== this ||
                        recoveryCurrent?.invoke() == false
                    ) throw IOException("局域网 SSH 启动已取消")
                    if (grant.access.autoResumeOnRestart) {
                        resumeProfiles[grant.id] = grant.access
                    } else {
                        resumeProfiles.remove(grant.id)
                    }
                    networkState = NetworkState.READY
                    ready = true
                }
                leaseRegistry.registerLanSsh(grant.id, 0)
                listener.start()

                // EOF and network callbacks normally close immediately. This also
                // covers orderly stop intent, replacement of the QEMU gateway, and missed link polls.
                watchdog = scheduler.scheduleWithFixedDelay({
                    if (!instanceValid() || !service.renew()) {
                        revoke(Notice.CHANGED, intentional = false, guestExited = true)
                        return@scheduleWithFixedDelay
                    }
                    val observedLink = monitor.currentLink()
                    if ((networkState == NetworkState.READY && observedLink != grant.link) ||
                        (networkState == NetworkState.WAITING_FOR_NETWORK && observedLink != null)
                    ) {
                        onLinkChanged(observedLink)
                    }
                }, 2, 2, TimeUnit.SECONDS)
            }

            @Synchronized
            override fun onLinkChanged(link: Link?) {
                if (ended.get() || !ready) return
                if (link == null) {
                    if (networkState != NetworkState.WAITING_FOR_NETWORK) {
                        networkState = NetworkState.WAITING_FOR_NETWORK
                        notices[grant.id] = Notice.OFFLINE
                        relay?.suspendListener()
                        leaseRegistry.updateLanSshClientCount(grant.id, 0)
                    }
                    return
                }
                if (link == grant.link && networkState == NetworkState.READY) {
                    return
                }
                try {
                    grant.link = link
                    relay?.rebind(link.subnet)
                    networkState = NetworkState.READY
                    notices.remove(grant.id)
                    leaseRegistry.updateLanSshClientCount(grant.id, relay?.activeClientCount() ?: 0)
                } catch (_: IOException) {
                    revoke(Notice.REBIND, intentional = false)
                } catch (_: RuntimeException) {
                    revoke(Notice.REBIND, intentional = false)
                }
            }

            fun markStopRequested() {
                stopRequested = true
            }

            fun requestStop() {
                if (ready) stop(null, intentional = true) else revoke(Notice.CANCELLED, intentional = true)
            }

            private fun revoke(reason: Notice, intentional: Boolean, guestExited: Boolean = false) {
                if (guestExited && !intentional) {
                    endedByGuestExit = true
                }
                if (!revoking.compareAndSet(false, true)) return
                // Capture stop intent and update auto-resume/notice synchronously BEFORE
                // flipping ended=true so status()["active"] == null never exposes stale state.
                val observedStopIntent = runtimeLookup.currentStopIntent(grant.id)
                val willPreserveAutoResume =
                    (guestExited || endedByGuestExit || recoveryCurrent?.invoke() == true) &&
                        !stopRequested &&
                        !intentional &&
                        observedStopIntent == PersistentTerminalSessionPool.StopIntent.NONE &&
                        grant.access.autoResumeOnRestart &&
                        resumeProfiles[grant.id] === grant.access
                if (!willPreserveAutoResume) {
                    resumeProfiles.remove(grant.id, grant.access)
                    notices[grant.id] = reason
                }
                ended.set(true)
                // Close accepted peers synchronously, without blocking a connectivity
                // callback on a guest command or on gateway IPC.
                relay?.close()
                scheduler.execute {
                    stop(
                        reason,
                        intentional = intentional,
                        capturedStopIntent = observedStopIntent,
                        guestExited = guestExited,
                    )
                }
            }

            @Synchronized
            fun stop(
                reason: Notice? = null,
                intentional: Boolean = false,
                capturedStopIntent: PersistentTerminalSessionPool.StopIntent? = null,
                guestExited: Boolean = false,
            ) {
                if (leases[grant.id] !== this) return
                revoking.set(true)
                ended.set(true)
                ready = false
                networkState = NetworkState.STOPPED
                val stopIntent = capturedStopIntent
                    ?.takeIf { it != PersistentTerminalSessionPool.StopIntent.NONE }
                    ?: runtimeLookup.currentStopIntent(grant.id)
                val effectiveGuestExited = guestExited || endedByGuestExit
                // A failed recovery may retry only while the original grant remains in place.
                // Never write an old grant back after explicit revocation.
                val shouldPreserveAutoResume = (effectiveGuestExited || recoveryCurrent?.invoke() == true) &&
                    !stopRequested &&
                    !intentional &&
                    stopIntent == PersistentTerminalSessionPool.StopIntent.NONE &&
                    grant.access.autoResumeOnRestart &&
                    resumeProfiles[grant.id] === grant.access
                if (!shouldPreserveAutoResume) {
                    resumeProfiles.remove(grant.id, grant.access)
                }
                relay?.close()
                watchdog?.cancel(false)
                runCatching { monitorRegistration?.close() }
                leaseRegistry.unregisterLanSsh(grant.id)
                if (shouldPreserveAutoResume) {
                    notices[grant.id] = Notice.WAIT_RESTART
                } else if (reason != null) {
                    notices[grant.id] = reason
                } else {
                    notices.remove(grant.id)
                }
                try {
                    guest?.close()
                } catch (_: Exception) {
                    notices[grant.id] = Notice.CLEANUP
                } finally {
                    leases.remove(grant.id, this)
                }
            }
        }

        fun status(id: String): Map<String, Any?> {
            val activeLease = leases[id]
            val activeMap = activeLease?.status()
            val pendingWaitingNet = pendingRecoveries[id]?.waitingForNetwork?.get() == true
            val stateName = when {
                activeLease != null -> activeLease.networkStateName()
                pendingWaitingNet -> NetworkState.WAITING_FOR_NETWORK.name
                else -> NetworkState.STOPPED.name
            }
            return mapOf(
                "active" to activeMap,
                "networkState" to stateName,
                "message" to notices[id]?.text,
                "activeIds" to leases.values.mapNotNull { if (!it.isEnded()) it.grant.id else null },
                "autoResumeArmed" to resumeProfiles.containsKey(id),
            )
        }

        fun listConnections(id: String): Map<String, Any?> {
            val activeLease = leases[id]
            return mapOf(
                "instanceId" to id,
                "networkState" to (activeLease?.networkStateName() ?: NetworkState.STOPPED.name),
                "connections" to (activeLease?.connections() ?: emptyList<Map<String, Any?>>()),
            )
        }

        fun disconnectClient(id: String, connectionId: String, token: String?): Map<String, Any?> {
            if (connectionId.isBlank()) throw IOException("缺少客户端连接标识")
            val activeLease = leases[id] ?: throw IOException("当前没有活跃的局域网 SSH 会话")
            if (!token.isNullOrBlank() && activeLease.grant.token != token) {
                throw IOException("SSH 会话已更换，请刷新后再试")
            }
            if (!activeLease.disconnectClient(connectionId)) {
                throw IOException("目标客户端已断开或不存在")
            }
            return status(id)
        }

        fun prepare(
            id: String,
            account: String?,
            port: Int,
            publicKey: String?,
            allowTcpForwarding: Boolean = false,
            permitOpenTargets: List<String> = emptyList(),
            maxClients: Int = LanSshPolicy.DEFAULT_MAX_CLIENTS,
            idleTimeoutMs: Long = LanSshPolicy.DEFAULT_IDLE_TIMEOUT_MS,
            autoResumeOnRestart: Boolean = false,
            allowedSubnets: List<String> = emptyList(),
            monitor: NetworkMonitor,
        ): Grant {
            if (leases.containsKey(id)) throw IOException("所选实例已有 SSH 会话，请先关闭")
            val access = try {
                LanSshPolicy.Access(
                    account,
                    port,
                    publicKey,
                    allowTcpForwarding,
                    permitOpenTargets,
                    maxClients,
                    idleTimeoutMs,
                    autoResumeOnRestart,
                    allowedSubnets,
                )
            } catch (invalid: IllegalArgumentException) {
                throw invalidAccess(invalid)
            }
            val runtime = runtimeLookup.inspect(id)
            val link = monitor.currentLink()
                ?: throw IOException("请连接可信 Wi-Fi 或有线私网，不支持蜂窝网络或 VPN")
            return Grant(id, access, link, runtime, created = clockMs())
        }

        fun reserve(monitor: NetworkMonitor, grant: Grant): Lease =
            reserveInternal(monitor, grant, recovery = null)

        private fun reserveInternal(
            monitor: NetworkMonitor,
            grant: Grant,
            recovery: PendingRecovery?,
        ): Lease {
            val runtime = runtimeLookup.inspect(grant.id)
            if (runtime.generation != grant.runtime.generation ||
                runtime.epoch != grant.runtime.epoch ||
                !grant.runtime.isStillValid()
            ) {
                throw IOException("实例或转发引擎已更换，请重新确认")
            }
            val lease = Lease(grant, monitor, recovery?.let { it::isCurrent })
            val previous = synchronized(authorizationLock) {
                if (recovery != null && !recovery.isCurrent()) throw IOException("SSH 恢复已取消")
                if (leases.putIfAbsent(grant.id, lease) != null) throw IOException("该实例已有 SSH 会话")
                notices.remove(grant.id)
                if (recovery == null) {
                    resumeProfiles.remove(grant.id)
                    pendingRecoveries.remove(grant.id)
                } else null
            }
            previous?.cancel()
            return lease
        }

        fun start(lease: Lease) {
            try {
                lease.start(scriptSupplier())
            } catch (failure: Exception) {
                lease.stop(intentional = false)
                throw failure
            }
        }

        fun stop(id: String, token: String?): Map<String, Any?> {
            val (lease, pending) = synchronized(authorizationLock) {
                val current = leases[id]
                if (current != null && token != null && current.grant.token != token) {
                    throw IOException("SSH 会话已更换，请刷新后再试")
                }
                current?.markStopRequested()
                resumeProfiles.remove(id)
                if (current == null) notices.remove(id)
                current to pendingRecoveries.remove(id)
            }
            pending?.cancel()
            lease?.requestStop()
            return status(id)
        }

        fun onExplicitStop(id: String) {
            stop(id, null)
        }

        fun onInstanceRestarted(instanceId: String, monitor: NetworkMonitor): Boolean {
            val access = resumeProfiles[instanceId] ?: return false
            val existing = leases[instanceId]
            if (existing != null) {
                if (!existing.isEnded() && existing.grant.runtime.isStillValid()) return false
                existing.stop(reason = null, intentional = false, guestExited = true)
            }
            if (leases.containsKey(instanceId)) return false
            if (runtimeLookup.currentStopIntent(instanceId) != PersistentTerminalSessionPool.StopIntent.NONE) {
                resumeProfiles.remove(instanceId, access)
                pendingRecoveries[instanceId]?.takeIf { it.access === access }?.cancel()
                return false
            }
            val pending = PendingRecovery(instanceId, monitor, access)
            val previous = synchronized(authorizationLock) {
                if (resumeProfiles[instanceId] !== access || leases.containsKey(instanceId)) return false
                pendingRecoveries.put(instanceId, pending)
            }
            previous?.cancel()
            return tryRecoverNow(pending, readinessMaxRetries)
        }

        private fun tryRecoverNow(pending: PendingRecovery, remainingReadinessAttempts: Int): Boolean {
            val instanceId = pending.instanceId
            if (!pending.isCurrent()) return false
            val access = pending.access
            val existing = leases[instanceId]
            if (existing != null) {
                if (!existing.isEnded() && existing.grant.runtime.isStillValid()) {
                    pending.cancel()
                    return false
                }
                existing.stop(reason = null, intentional = false, guestExited = true)
            }
            if (leases.containsKey(instanceId)) {
                pending.cancel()
                return false
            }
            if (runtimeLookup.currentStopIntent(instanceId) != PersistentTerminalSessionPool.StopIntent.NONE) {
                resumeProfiles.remove(instanceId, access)
                pending.cancel()
                return false
            }

            val runtime = try {
                runtimeLookup.inspect(instanceId)
            } catch (notReady: Exception) {
                if (!pending.isCurrent()) return false
                if (runtimeLookup.currentStopIntent(instanceId) != PersistentTerminalSessionPool.StopIntent.NONE) {
                    resumeProfiles.remove(instanceId, access)
                    pending.cancel()
                    return false
                }
                if (remainingReadinessAttempts > 0) {
                    notices[instanceId] = Notice.RUNTIME_WAIT
                    scheduleReadinessRetry(pending, remainingReadinessAttempts - 1)
                    return false
                }
                if (notReady is InterruptedException) Thread.currentThread().interrupt()
                notices[instanceId] = Notice.RUNTIME_FAILED
                pending.cancel()
                return false
            }

            val link = pending.monitor.currentLink()
            if (!pending.isCurrent()) return false
            if (link == null) {
                notices[instanceId] = Notice.NETWORK_WAIT
                armPendingNetworkWatcher(pending, runtime)
                return false
            }

            return try {
                val freshGrant = Grant(instanceId, access, link, runtime, created = clockMs())
                val lease = reserveInternal(pending.monitor, freshGrant, recovery = pending)
                start(lease)
                pending.cancel()
                true
            } catch (failure: Exception) {
                if (!pending.isCurrent()) {
                    pending.cancel()
                    return false
                }
                if (runtimeLookup.currentStopIntent(instanceId) != PersistentTerminalSessionPool.StopIntent.NONE) {
                    resumeProfiles.remove(instanceId, access)
                    pending.cancel()
                    return false
                }
                if (failure !is LanSshGuest.PrerequisiteException &&
                    remainingReadinessAttempts > 0 &&
                    resumeProfiles.containsKey(instanceId)
                ) {
                    notices[instanceId] = Notice.SERVICE_WAIT
                    scheduleReadinessRetry(pending, remainingReadinessAttempts - 1)
                    return false
                }
                if (failure is InterruptedException) Thread.currentThread().interrupt()
                notices[instanceId] = Notice.SERVICE_FAILED
                pending.cancel()
                false
            }
        }

        private fun scheduleReadinessRetry(pending: PendingRecovery, nextRemaining: Int) {
            if (pending.cancelled.get()) return
            val delayMs = readinessRetryDelayMs.coerceAtLeast(10L)
            pending.retryFuture?.cancel(false)
            val retry = runCatching {
                scheduler.schedule({
                    if (pending.cancelled.get()) return@schedule
                    if (!pending.inFlight.compareAndSet(false, true)) return@schedule
                    try {
                        recoveryExecutor.execute {
                            try {
                                if (!pending.cancelled.get()) {
                                    tryRecoverNow(pending, nextRemaining)
                                }
                            } finally {
                                pending.inFlight.set(false)
                            }
                        }
                    } catch (_: RejectedExecutionException) {
                        pending.inFlight.set(false)
                        pending.cancel()
                    }
                }, delayMs, TimeUnit.MILLISECONDS)
            }.getOrNull() ?: return pending.cancel()
            if (!pending.installIfCurrent { pending.retryFuture = retry }) retry.cancel(false)
        }

        private fun armPendingNetworkWatcher(pending: PendingRecovery, observedRuntime: RuntimeSnapshot) {
            if (pending.cancelled.get()) return
            pending.waitingForNetwork.set(true)
            if (pending.networkRegistration == null) {
                val registration = runCatching {
                    pending.monitor.register(object : NetworkMonitor.Listener {
                        override fun onLinkChanged(link: Link?) {
                            if (link == null || pending.cancelled.get() || !pending.waitingForNetwork.get()) return
                            triggerPendingNetworkRetry(pending)
                        }
                    })
                }.getOrNull()
                if (registration != null &&
                    !pending.installIfCurrent { pending.networkRegistration = registration }
                ) {
                    runCatching { registration.close() }
                    return
                }
            }
            if (pending.pollFuture == null && !pending.cancelled.get()) {
                val pollMs = pendingNetworkPollMs.coerceAtLeast(25L)
                val poll = runCatching {
                    scheduler.scheduleWithFixedDelay({
                        if (pending.cancelled.get()) return@scheduleWithFixedDelay
                        if (runtimeLookup.currentStopIntent(pending.instanceId)
                            != PersistentTerminalSessionPool.StopIntent.NONE
                        ) {
                            resumeProfiles.remove(pending.instanceId, pending.access)
                            pending.cancel()
                            return@scheduleWithFixedDelay
                        }
                        if (!pending.isCurrent() || !observedRuntime.isStillValid()) {
                            // Disarm watcher if instance died or auto-resume was cleared so callbacks never leak.
                            pending.cancel()
                            return@scheduleWithFixedDelay
                        }
                        if (pending.waitingForNetwork.get() && pending.monitor.currentLink() != null) {
                            triggerPendingNetworkRetry(pending)
                        }
                    }, pollMs, pollMs, TimeUnit.MILLISECONDS)
                }.getOrNull() ?: return pending.cancel()
                if (!pending.installIfCurrent { pending.pollFuture = poll }) {
                    poll.cancel(false)
                    return
                }
            }
            if (pending.expiryFuture == null && !pending.cancelled.get() && pendingNetworkTimeoutMs > 0L) {
                val expiry = runCatching {
                    scheduler.schedule({
                        if (pending.isCurrent()) {
                            notices[pending.instanceId] = Notice.EXPIRED
                            pending.cancel()
                        }
                    }, pendingNetworkTimeoutMs, TimeUnit.MILLISECONDS)
                }.getOrNull() ?: return pending.cancel()
                if (!pending.installIfCurrent { pending.expiryFuture = expiry }) expiry.cancel(false)
            }
            // Close the TOCTOU window if the network came back between currentLink() and register().
            if (!pending.cancelled.get() && pending.waitingForNetwork.get() && pending.monitor.currentLink() != null) {
                triggerPendingNetworkRetry(pending)
            }
        }

        private fun triggerPendingNetworkRetry(pending: PendingRecovery) {
            if (pending.cancelled.get()) return
            if (!pending.waitingForNetwork.compareAndSet(true, false)) return
            if (!pending.inFlight.compareAndSet(false, true)) {
                pending.waitingForNetwork.set(true)
                return
            }
            try {
                recoveryExecutor.execute {
                    try {
                        if (!pending.cancelled.get()) {
                            tryRecoverNow(pending, readinessMaxRetries)
                        }
                    } finally {
                        pending.inFlight.set(false)
                    }
                }
            } catch (_: RejectedExecutionException) {
                pending.inFlight.set(false)
                if (!pending.cancelled.get()) {
                    pending.waitingForNetwork.set(true)
                }
            }
        }

        fun activeGrantToken(id: String): String? = leases[id]?.grant?.token
        fun isAutoResumeArmed(id: String): Boolean = resumeProfiles.containsKey(id)
        fun hasPendingRecovery(id: String): Boolean = pendingRecoveries.containsKey(id)
    }

    @Volatile
    private var appContextRef: WeakReference<Context>? = null

    private val defaultCoordinator = Coordinator(
        recoveryExecutor = recoveryStarts,
        scriptSupplier = {
            val ctx = appContextRef?.get() ?: throw IOException("应用上下文不可用")
            ctx.assets.open("lan-ssh-session.sh").bufferedReader(Charsets.US_ASCII).use { it.readText() }
        },
    )

    init {
        InstanceCrashWatchdog.getInstance().registerLanSshRecoveryCallback { instanceId ->
            val ctx = appContextRef?.get() ?: return@registerLanSshRecoveryCallback
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return@registerLanSshRecoveryCallback
            runCatching {
                recoveryStarts.execute {
                    defaultCoordinator.onInstanceRestarted(instanceId, AndroidNetworkMonitor(cm))
                }
            }
        }
    }

    /** An Activity may be recreated while the live guest is still handshaking.
     * The lease survives; a reply to a detached messenger must not. */
    internal class Binding(private val channel: MethodChannel) {
        private val main = Handler(Looper.getMainLooper())
        @Volatile private var attached = true

        fun detach() {
            attached = false
            channel.setMethodCallHandler(null)
        }

        fun result(target: MethodChannel.Result): MethodChannel.Result? {
            if (!attached) return null
            return object : MethodChannel.Result {
                override fun success(result: Any?) {
                    main.post { if (attached) target.success(result) }
                }

                override fun error(errorCode: String, errorMessage: String?, errorDetails: Any?) {
                    main.post { if (attached) target.error(errorCode, errorMessage, errorDetails) }
                }

                override fun notImplemented() {
                    main.post { if (attached) target.notImplemented() }
                }
            }
        }
    }

    fun onExplicitStop(id: String) {
        defaultCoordinator.onExplicitStop(id)
    }

    /** One-use confirmation belongs to the exact engine, generation and network shown. */
    fun attach(context: Context, messenger: BinaryMessenger): Binding {
        val app = context.applicationContext
        appContextRef = WeakReference(app)
        val cm = app.getSystemService(ConnectivityManager::class.java)
        var pending: Grant? = null
        val channel = MethodChannel(
            messenger, "orchestella/lan_ssh/v1", StandardMethodCodec.INSTANCE,
            messenger.makeBackgroundTaskQueue(),
        )
        return Binding(channel).also { binding ->
            channel.setMethodCallHandler { call, incoming ->
                val result = binding.result(incoming) ?: return@setMethodCallHandler
                report(result) {
                    val id = call.argument<String>("instanceId")?.takeIf { it.isNotBlank() }
                        ?: throw IOException("请选择实例")
                    when (call.method) {
                        "status" -> result.success(defaultCoordinator.status(id))
                        "listConnections" -> result.success(defaultCoordinator.listConnections(id))
                        "disconnectClient" -> {
                            val connectionId = call.argument<String>("connectionId").orEmpty()
                            val token = call.argument<String>("token")
                            result.success(defaultCoordinator.disconnectClient(id, connectionId, token))
                        }
                        "prepare" -> {
                            pending = null
                            if (cm == null) throw IOException("系统网络管理服务不可用")
                            val grant = prepare(call, id, AndroidNetworkMonitor(cm))
                            pending = grant
                            result.success(grant.summary())
                        }
                        "cancel" -> {
                            if (pending?.token == call.argument<String>("token")) pending = null
                            result.success(null)
                        }
                        "start" -> {
                            val grant = pending
                            pending = null
                            if (cm == null) throw IOException("系统网络管理服务不可用")
                            if (grant == null || grant.id != id ||
                                grant.token != call.argument<String>("token") ||
                                call.argument<Boolean>("confirmed") != true ||
                                SystemClock.elapsedRealtime() - grant.created !in 0L..TTL_MS
                            ) throw IOException("确认已失效，请重新检查接入信息")
                            val monitor = AndroidNetworkMonitor(cm)
                            val lease = defaultCoordinator.reserve(monitor, grant)
                            try {
                                starts.execute {
                                    report(result) {
                                        defaultCoordinator.start(lease)
                                        result.success(defaultCoordinator.status(id))
                                    }
                                }
                            } catch (_: RejectedExecutionException) {
                                lease.stop(intentional = false)
                                throw IOException("其他 SSH 服务正在启动，请稍后再试")
                            }
                        }
                        "stop" -> {
                            val token = call.argument<String>("token")
                            result.success(defaultCoordinator.stop(id, token))
                        }
                        else -> result.notImplemented()
                    }
                }
            }
        }
    }

    private inline fun report(result: MethodChannel.Result, action: () -> Unit) {
        try {
            action()
        } catch (_: BindException) {
            result.error("BUSY", "局域网地址不可用或端口已被占用，请换一个端口", null)
        } catch (_: SecurityException) {
            result.error("PERMISSION", "系统未允许此应用访问局域网，请检查网络权限", null)
        } catch (failure: InvalidAccess) {
            result.error("SSH_INVALID_INPUT", "请检查局域网 SSH 配置", mapOf("field" to failure.field))
        } catch (failure: LanSshGuest.PrerequisiteException) {
            val reason = failure.reason.takeIf { it in setOf("server", "service", "docker", "hostkey") }
            result.error("SSH_UNAVAILABLE", "请检查实例内的 SSH 服务和依赖", mapOf("reason" to reason))
        } catch (_: Exception) {
            result.error("SSH_UNAVAILABLE", "SSH 服务不可用，请检查实例和网络后重试", null)
        }
    }

    private fun prepare(call: MethodCall, id: String, monitor: NetworkMonitor): Grant {
        val permitOpenTargets = (call.argument<List<*>>("permitOpenTargets") ?: emptyList<Any?>())
            .mapNotNull { it?.toString()?.trim() }
            .filter { it.isNotEmpty() }
        val allowedSubnets = (call.argument<List<*>>("allowedSubnets") ?: emptyList<Any?>())
            .mapNotNull { it?.toString()?.trim() }
            .filter { it.isNotEmpty() }
        val maxClients = (call.argument<Number>("maxClients"))?.toInt()
            ?: NetworkLimitPolicy.DEFAULT_LAN_SSH_MAX_CLIENTS
        val idleTimeoutMs = (call.argument<Number>("idleTimeoutMs"))?.toLong()
            ?: NetworkLimitPolicy.DEFAULT_LAN_SSH_IDLE_TIMEOUT_MS.toLong()
        return defaultCoordinator.prepare(
            id = id,
            account = call.argument<String>("account"),
            port = (call.argument<Number>("port"))?.toInt() ?: 0,
            publicKey = call.argument<String>("publicKey"),
            allowTcpForwarding = call.argument<Boolean>("allowTcpForwarding") == true,
            permitOpenTargets = permitOpenTargets,
            maxClients = maxClients,
            idleTimeoutMs = idleTimeoutMs,
            autoResumeOnRestart = call.argument<Boolean>("autoResumeOnRestart") == true,
            allowedSubnets = allowedSubnets,
            monitor = monitor,
        )
    }
}
