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
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.BindException
import java.net.Inet4Address
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-local, per-launch grants. Neither an Activity recreation nor a VM
 * reboot can issue a new grant. Saved loopback rules never appear on LAN.
 */
internal object LanSshServer {
    private const val TTL_MS = 120_000L
    private val leases = ConcurrentHashMap<String, Lease>()
    private val notices = ConcurrentHashMap<String, String>()
    private val cleanup = Executors.newScheduledThreadPool(2) { task ->
        Thread(task, "ssh-lan-lifecycle").apply { isDaemon = true }
    }
    // A guest may take several seconds to initialise. Never hold Flutter's
    // serial channel while another running instance needs an immediate stop.
    private val starts = ThreadPoolExecutor(
        0, 2, 15L, TimeUnit.SECONDS, SynchronousQueue(),
        { task -> Thread(task, "ssh-lan-start").apply { isDaemon = true } },
    )

    private data class Link(
        val network: Network,
        val device: String,
        val address: Inet4Address,
        val prefix: Int,
    ) {
        val subnet = LanSshPolicy.Subnet(address, prefix)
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
            Link(network, device, candidate.address as Inet4Address, candidate.prefixLength)
        }.getOrNull()
    }

    private fun current(cm: ConnectivityManager): Link? {
        val network = cm.activeNetwork ?: return null
        if (!allowed(cm.getNetworkCapabilities(network))) return null
        return link(network, cm.getLinkProperties(network))
    }

    private class Grant(
        val id: String,
        val access: LanSshPolicy.Access,
        val link: Link,
        val generation: String,
        val session: WeakReference<ExecutionSession>,
        val engine: WeakReference<PortForwardingEngine.Live>,
        val epoch: Long,
        val token: String = UUID.randomUUID().toString(),
        val created: Long = SystemClock.elapsedRealtime(),
    ) {
        fun summary() = mapOf(
            "instanceId" to id, "address" to link.address.hostAddress, "port" to access.port,
            "account" to access.account, "clientFingerprint" to access.fingerprint, "token" to token,
        )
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

    private class Lease(
        val grant: Grant,
        private val cm: ConnectivityManager,
        private val session: ExecutionSession,
        private val engine: PortForwardingEngine.Live,
    ) : ConnectivityManager.NetworkCallback() {
        private val ended = AtomicBoolean()
        private var registered = false
        @Volatile private var guest: LanSshGuest? = null
        @Volatile private var relay: LanSshRelay? = null
        @Volatile private var ready = false
        private var watchdog: ScheduledFuture<*>? = null

        fun status(): Map<String, Any?>? {
            if (ended.get()) return null
            if (!ready) return grant.summary() + ("starting" to true)
            return grant.summary() + ("hostFingerprint" to guest?.fingerprint())
        }

        private fun valid(): Boolean = !ended.get() && runCatching {
            live(grant.id) === session &&
                ExecutionSessionRegistry.generation(grant.id, session) == grant.generation &&
                session.portForwardingEngine() === engine && engine.isRunning &&
                epoch(engine) == grant.epoch &&
                guest?.alive() != false && current(cm) == grant.link
        }.getOrDefault(false)

        @Synchronized
        fun start(script: String) {
            if (!valid()) throw IOException("网络或实例已变化，请重新确认")
            cm.registerDefaultNetworkCallback(this)
            registered = true
            guest = LanSshGuest.open(session, engine, grant.access, script) {
                revoke("实例 SSH 已退出，局域网接入已关闭")
            }
            val service = checkNotNull(guest)
            LanSshRelay.probe(service.localPort(), service.marker, ::valid)
            if (!valid()) throw IOException("网络或实例已变化，未开放端口")
            val listener = LanSshRelay(
                grant.link.subnet, grant.access.port, service.localPort(), service.marker, ::valid,
            ) { revoke("监听意外关闭，请重新检查端口") }
            relay = listener
            if (!valid()) throw IOException("网络或实例已变化，未开放端口")
            listener.start()
            // EOF and network callbacks normally close immediately. This also
            // covers orderly stop intent and a replacement of the QEMU gateway.
            watchdog = cleanup.scheduleWithFixedDelay({
                if (!valid()) revoke("实例或网络已变化，局域网接入已关闭")
            }, 2, 2, TimeUnit.SECONDS)
            ready = true
        }

        override fun onLost(network: Network) {
            if (network == grant.link.network) networkChanged()
        }

        override fun onAvailable(network: Network) {
            if (network != grant.link.network) networkChanged()
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (network != grant.link.network || !allowed(caps)) networkChanged()
        }

        override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) {
            if (link(network, props) != grant.link) networkChanged()
        }

        private fun networkChanged() = revoke("网络已切换，局域网 SSH 已关闭，请在可信网络上重新开启")

        fun requestStop() {
            if (ready) stop() else revoke("已取消局域网 SSH 的启动")
        }

        private fun revoke(reason: String) {
            if (!ended.compareAndSet(false, true)) return
            // Close accepted peers synchronously, without blocking a connectivity
            // callback on a guest command or on gateway IPC.
            relay?.close()
            cleanup.execute { stop(reason) }
        }

        @Synchronized
        fun stop(reason: String? = null) {
            if (leases[grant.id] !== this) return
            ended.set(true)
            ready = false
            relay?.close()
            watchdog?.cancel(false)
            if (registered) runCatching { cm.unregisterNetworkCallback(this) }
            if (reason != null) notices[grant.id] = reason
            else notices.remove(grant.id)
            try {
                guest?.close()
            } catch (_: Exception) {
                notices[grant.id] = "局域网已关闭，本机临时转发清理未确认，请正常关闭实例"
            } finally {
                leases.remove(grant.id, this)
            }
        }
    }

    private fun status(id: String) = mapOf(
        "active" to leases[id]?.status(),
        "message" to notices[id],
        "activeIds" to leases.values.mapNotNull { if (it.status() != null) it.grant.id else null },
    )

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

    /** One-use confirmation belongs to the exact engine, generation and network shown. */
    fun attach(context: Context, messenger: BinaryMessenger): Binding {
        val app = context.applicationContext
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
                        "status" -> result.success(status(id))
                        "prepare" -> {
                            pending = null
                            if (cm == null) throw IOException("系统网络管理服务不可用")
                            val grant = prepare(call, id, cm)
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
                            val lease = reserve(cm, grant)
                            try {
                                starts.execute {
                                    report(result) {
                                        start(app, lease)
                                        result.success(status(id))
                                    }
                                }
                            } catch (_: RejectedExecutionException) {
                                lease.stop()
                                throw IOException("其他 SSH 服务正在启动，请稍后再试")
                            }
                        }
                        "stop" -> {
                            val lease = leases[id]
                            if (lease != null && lease.grant.token != call.argument<String>("token")) {
                                throw IOException("SSH 会话已更换，请刷新后再试")
                            }
                            lease?.requestStop()
                            result.success(status(id))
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
        } catch (failure: LanSshGuest.PrerequisiteException) {
            result.error("SSH_UNAVAILABLE", failure.message, mapOf("reason" to failure.reason))
        } catch (failure: IOException) {
            result.error("SSH_UNAVAILABLE", failure.message, null)
        } catch (_: Exception) {
            result.error("SSH_UNAVAILABLE", "SSH 服务不可用，请检查实例和网络后重试", null)
        }
    }

    private fun prepare(call: MethodCall, id: String, cm: ConnectivityManager): Grant {
        if (leases.containsKey(id)) throw IOException("所选实例已有 SSH 会话，请先关闭")
        val access = try {
            LanSshPolicy.Access(
                call.argument<String>("account"), call.argument<Int>("port") ?: 0,
                call.argument<String>("publicKey"),
            )
        } catch (invalid: IllegalArgumentException) {
            throw IOException(invalid.message)
        }
        val session = live(id)
        val engine = session.portForwardingEngine()
        if (engine?.isRunning != true || session.secondaryTerminals()?.available() != true) {
            throw IOException("需要已就绪的转发引擎和独立终端通道，请等待实例启动")
        }
        val route = epoch(engine)
        if (route <= 0L) throw IOException("实例网络仍在连接，请稍后重试")
        val link = current(cm) ?: throw IOException("请连接可信 Wi-Fi 或有线私网，不支持蜂窝网络或 VPN")
        val generation = ExecutionSessionRegistry.generation(id, session) ?: throw IOException("实例已变化")
        return Grant(id, access, link, generation, WeakReference(session), WeakReference(engine), route)
    }

    private fun reserve(cm: ConnectivityManager, grant: Grant): Lease {
        val session = live(grant.id)
        val engine = session.portForwardingEngine() ?: throw IOException("转发引擎未就绪")
        if (grant.session.get() !== session || grant.engine.get() !== engine || grant.epoch != epoch(engine)) {
            throw IOException("实例或转发引擎已更换，请重新确认")
        }
        val lease = Lease(grant, cm, session, engine)
        if (leases.putIfAbsent(grant.id, lease) != null) throw IOException("该实例已有 SSH 会话")
        notices.remove(grant.id)
        return lease
    }

    private fun start(context: Context, lease: Lease) {
        try {
            val script = context.assets.open("lan-ssh-session.sh").bufferedReader(Charsets.US_ASCII).use { it.readText() }
            lease.start(script)
        } catch (failure: Exception) {
            lease.stop()
            throw failure
        }
    }
}
