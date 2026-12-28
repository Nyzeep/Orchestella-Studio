package io.github.nyzeep.orchestella

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import io.github.nyzeep.orchestella.flutterbridge.WorkstationRoute
import io.github.nyzeep.orchestella.runtime.contract.services.EndpointPolicy
import io.github.nyzeep.orchestella.runtime.contract.services.LocalTcpRelay
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.ui.design.components.OeDialogAction
import io.github.nyzeep.orchestella.ui.design.components.OeDialogHost
import io.github.nyzeep.orchestella.ui.design.components.OeDialogSpec
import io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle
import io.github.nyzeep.orchestella.ui.design.tokens.OeTypeRole
import io.github.nyzeep.orchestella.ui.theme.ThemeApplier
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.time.Instant
import java.util.concurrent.Executors

/** A single selected editor origin with temporary, explicit service forwarding. */
class LocalEditorActivity : AppCompatActivity() {
    companion object {
        private val editorWork = Executors.newSingleThreadExecutor()
        @Volatile private var owner: LocalEditorActivity? = null
        @Volatile private var pendingRevocation: LocalEditorActivity? = null
        private fun denied() = WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(),
            ByteArrayInputStream("访问范围未授权".toByteArray()))
    }

    @androidx.annotation.RequiresApi(24)
    private class EditorWorker(activity: LocalEditorActivity) : android.webkit.ServiceWorkerClient() {
        // The process-wide WebView controller outlives a closed activity.
        private val page = java.lang.ref.WeakReference(activity)
        override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
            if (page.get()?.allowed(request.url.toString(), true) == true) null else denied()
    }
    private val work = editorWork
    private val retired = java.util.concurrent.atomic.AtomicBoolean(false)
    private val healthPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val lanLock = Any()
    @Volatile private var foreground = false
    @Volatile private var cookiesReady = false
    private val main = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var guidance: ScrollView
    private lateinit var summary: TextView
    private lateinit var explanation: TextView
    private lateinit var retry: MaterialButton
    private lateinit var manage: MaterialButton
    private var canManage = false
    private var needsRevocation = false
    private var editorGeneration: String? = null
    private lateinit var column: LinearLayout
    private lateinit var header: LinearLayout
    private var web: WebView? = null
    private lateinit var lanButton: MaterialButton
    private lateinit var signOut: MaterialButton
    private var id: String? = null
    @Volatile private var forward: ExecutionSession.ServiceForward? = null
    @Volatile private var lan: LocalTcpRelay? = null
    @Volatile private var policy: EndpointPolicy? = null
    @Volatile private var closed = false
    @Volatile private var authenticated = false
    @Volatile private var ownedSession: ExecutionSession? = null
    private val health = object : Runnable {
        override fun run() {
            if (closed || !foreground || policy == null || !cookiesReady || !healthPending.compareAndSet(false, true)) return
            work.execute {
                try {
                    if (closed || !foreground) return@execute
                    authenticated = currentAuthentication()
                    val alive = forward?.isActive == true && healthy() && authenticated
                    if (!alive) {
                        val revoked = cleanup()
                        main.post { if (!closed) showProblem("连接已中断，请检查服务和认证状态后重试。", revoked) }
                        return@execute
                    }
                    main.post {
                        if (!closed) {
                            status.text = when {
                                lan?.binding() != null -> "局域网已显式开启：0.0.0.0:${lan?.binding()?.port()}，十分钟内自动关闭。"
                                else -> "仅本机访问 · 使用 code-server 密码登录"
                            }
                            lanButton.text = if (lan?.binding() != null) "关闭局域网协作" else "开启局域网协作"
                            lanButton.isEnabled = ownedSession is QemuInstanceLauncher.Session && alive && authenticated
                        }
                    }
                } finally {
                    healthPending.set(false)
                    main.post { if (!closed && foreground && policy != null) main.postDelayed(this, 2000) }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeApplier.prepare(this)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        owner?.takeIf { it !== this }?.retireEditor()
        owner = this
        id = intent.getStringExtra("instanceId")
        if (id.isNullOrBlank()) { finish(); return }
        status = TextView(this).apply {
            OeLegacyViewStyle.text(this, OeTypeRole.Caption)
        }
        lanButton = MaterialButton(this).apply {
            text = "开启局域网协作"
            isEnabled = false
            OeLegacyViewStyle.action(this)
            setOnClickListener {
                if (lan?.binding() != null) {
                    work.execute { closeLan() }
                } else OeDialogHost.attach(this@LocalEditorActivity).show(
                    OeDialogSpec(
                        title = "开启十分钟局域网协作",
                        message = "将临时监听 0.0.0.0:18081。局域网设备可访问开发服务，" +
                            "仍需 code-server 密码登录。离开页面、服务失败或到期会撤销监听。" +
                            "当前传输未启用 TLS，使用可信网络。",
                        positive = OeDialogAction("明确开启") { enableLan() },
                        negative = OeDialogAction("取消"),
                    ),
                )
            }
        }
        val inset = resources.getDimensionPixelSize(R.dimen.oe_space_xl)
        signOut = MaterialButton(this).apply {
            text = "注销此登录"
            OeLegacyViewStyle.action(this)
            setOnClickListener {
                OeDialogHost.attach(this@LocalEditorActivity).show(OeDialogSpec(
                    title = "已保存文件？",
                    message = "注销此页面的登录。其他客户端仍可使用原密码。要停止服务，请返回「功能」页停止 code-server。",
                    positive = OeDialogAction("注销") {
                        val endpoint = policy ?: return@OeDialogAction
                        val url = endpoint.origin().resolve("/logout").toString()
                        if (allowed(url, false)) web?.loadUrl(url)
                    },
                    negative = OeDialogAction("取消"),
                ))
            }
        }
        val gap = resources.getDimensionPixelSize(R.dimen.oe_space_sm)
        header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(inset, 0, inset, 0)
            addView(status, LinearLayout.LayoutParams(0, -2, 1f))
            addView(lanButton, LinearLayout.LayoutParams(0, -2, 1f))
            addView(signOut, LinearLayout.LayoutParams(0, -2, 1f))
            visibility = View.GONE
        }
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ThemeStore(context).resolve().background)
        }
        ViewCompat.setOnApplyWindowInsetsListener(column) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        fun label(role: OeTypeRole) = TextView(this).apply {
            OeLegacyViewStyle.text(this, role)
            setPadding(0, 0, 0, gap)
        }
        fun button(title: String, primary: Boolean = false, click: () -> Unit) = MaterialButton(this).apply {
            text = title
            OeLegacyViewStyle.action(this)
            ThemeApplier.setRole(this, if (primary) ThemeApplier.Role.PRIMARY_ACTION else ThemeApplier.Role.SECONDARY_ACTION)
            setOnClickListener { click() }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = gap }
        }
        summary = label(OeTypeRole.Body).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        explanation = label(OeTypeRole.Caption)
        retry = button("重新检查", true) { connect() }
        manage = button("管理 code-server") {
            val selected = id ?: return@button
            startActivity(if (canManage) WorkstationRoute.guestFeatures(this, selected)
                else Intent(this, TerminalActivity::class.java).putExtra("instanceId", selected))
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(inset, inset, inset, inset)
            gravity = Gravity.CENTER_VERTICAL
            addView(label(OeTypeRole.PageTitle).apply { text = "本地编辑器" })
            addView(summary)
            addView(explanation)
            addView(manage)
            addView(retry)
            addView(button("返回") { finish() })
        }
        guidance = ScrollView(this).apply { isFillViewport = true; addView(panel) }
        column.addView(guidance, LinearLayout.LayoutParams(-1, 0, 1f))
        column.addView(header)
        setContentView(column)
        ThemeApplier.bind(this)
        connect()
    }

    private fun showProblem(message: String, revoked: Boolean) {
        main.removeCallbacks(health)
        disposeWeb()
        header.visibility = View.GONE
        lanButton.isEnabled = false
        guidance.visibility = View.VISIBLE
        summary.text = message
        explanation.text = if (revoked) "未开放编辑器访问端口。无需开启局域网协作。"
            else "未能确认端口已撤销，请先停止对应实例。"
        manage.text = if (canManage) "管理 code-server" else "打开实例终端"
        manage.visibility = if (revoked && ExecutionSessionRegistry.get(id) != null) View.VISIBLE else View.GONE
        retry.visibility = View.VISIBLE
    }

    private fun connect() {
        summary.text = "正在检查实例、code-server 认证和本机连接…"
        explanation.text = "此检查不会安装软件或开启局域网。"
        retry.visibility = View.GONE
        manage.visibility = View.GONE
        canManage = false
        work.execute {
            try {
                if (closed) error("页面已关闭")
                val previous = pendingRevocation
                if (previous != null && !previous.cleanup()) error("上一次服务端口撤销未确认，请先停止对应实例")
                val selectedId = checkNotNull(id)
                val session = ExecutionSessionRegistry.get(selectedId)
                    ?: error("实例未运行。请返回实例列表启动实例，再重新检查。")
                val instance = InstanceLifecycle.FileStore(filesDir.toPath().resolve("instances")).load(selectedId)
                if (instance.id() != selectedId || !LocalEditorReadiness.supported(instance, session)) {
                    error(LocalEditorReadiness.UNSUPPORTED)
                }
                if (session !is QemuInstanceLauncher.Session && session !is UmlInstanceLauncher.Session) {
                    error(LocalEditorReadiness.UNSUPPORTED)
                }
                canManage = true
                ownedSession = session
                val client = session.bridgeClient() ?: error("控制通道不可用")
                val ready = if (session is UmlInstanceLauncher.Session) client.isControlAuthenticated else client.isReady
                if (!ready) error("控制通道尚未认证")
                val state = client.feature("STATUS", "code-server")
                val checked = if (state.accepted()) LocalEditorReadiness.parse(state.payload()) else null
                if (!LocalEditorReadiness.ready(checked)) error(LocalEditorReadiness.guidance(checked, true))
                if (closed || ExecutionSessionRegistry.get(id) !== session) error("实例已更换，请重新检查。")
                editorGeneration = checked!!.generation()
                authenticated = true
                if (session is UmlInstanceLauncher.Session) {
                    forward = try {
                        session.openServiceForward(LocalEditorService.PORT)
                    } catch (_: java.io.IOException) {
                        error("请检查 code-server 4.141.0 的普通用户、认证和本机连接，并核对是否有指向 8080 的局域网规则。")
                    }
                } else {
                    needsRevocation = true
                    if (!client.feature("EXPOSE", "code-server").accepted()) error("未能建立实例内的编辑器转发，请检查服务。")
                    var exposed = false
                    for (attempt in 0 until 30) {
                        if (closed) error("页面已关闭")
                        val next = client.feature("STATUS", "code-server")
                        if (next.accepted() && LocalEditorReadiness.ready(LocalEditorReadiness.parse(next.payload()), editorGeneration)) {
                            exposed = true
                            break
                        }
                        Thread.sleep(200)
                    }
                    if (!exposed || closed || ExecutionSessionRegistry.get(id) !== session) error("未能核验本次编辑器转发，请重新检查。")
                    forward = session.openServiceForward(18080)
                }
                policy = EndpointPolicy.loopback("http", forward!!.hostPort())
                if (closed || !healthy() || !currentAuthentication() || forward?.isActive != true) {
                    error("编辑器转发或本次认证检查未通过，请重新检查。")
                }
                val selected = policy ?: error("服务访问范围已撤销")
                main.post { openEditor(selected) }
            } catch (failure: Exception) {
                val revoked = cleanup() && pendingRevocation == null
                val message = if (failure is IllegalStateException) failure.message else null
                main.post { if (!closed) showProblem(message ?: "本地服务连接失败，请确认实例和控制通道可用。", revoked) }
            }
        }
    }

    // A missing WebView provider must not prevent an offline user from
    // seeing service diagnostics or opening the terminal.
    private fun openEditor(selected: EndpointPolicy) {
        fun current() = !closed && owner === this && policy === selected
        fun unavailable() {
            cookiesReady = false
            disposeWeb()
            work.execute {
                val revoked = cleanup()
                main.post {
                    if (!closed) showProblem("无法打开系统 WebView。请检查它是否已启用，再重新检查。", revoked)
                }
            }
        }
        if (!current()) return
        val privateOnly = ownedSession is UmlInstanceLauncher.Session
        lanButton.visibility = if (privateOnly) View.GONE else View.VISIBLE
        signOut.visibility = if (privateOnly) View.VISIBLE else View.GONE
        if (privateOnly && !foreground) {
            disconnectPrivate()
            return
        }
        try {
            val page = WebView(this)
            web = page
            page.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
            }
            CookieManager.getInstance().setAcceptThirdPartyCookies(page, false)
            page.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    !allowed(request.url.toString(), false)
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    if (allowed(request.url.toString(), true)) null else denied()
                override fun onReceivedSslError(view: WebView, handler: android.webkit.SslErrorHandler,
                    error: android.net.http.SslError) { handler.cancel() }
            }
            if (android.os.Build.VERSION.SDK_INT >= 24) android.webkit.ServiceWorkerController.getInstance().apply {
                serviceWorkerWebSettings.allowFileAccess = false
                serviceWorkerWebSettings.allowContentAccess = false
                setServiceWorkerClient(EditorWorker(this@LocalEditorActivity))
            }
            CookieManager.getInstance().removeAllCookies {
                if (!current() || web !== page) return@removeAllCookies
                try {
                    CookieManager.getInstance().flush()
                    WebStorage.getInstance().deleteAllData()
                    page.clearCache(true)
                    cookiesReady = true
                    page.loadUrl(selected.origin().toString())
                    column.addView(page, LinearLayout.LayoutParams(-1, 0, 1f))
                    guidance.visibility = View.GONE
                    header.visibility = View.VISIBLE
                    main.post(health)
                } catch (_: RuntimeException) { unavailable() }
            }
        } catch (_: RuntimeException) { unavailable() }
    }

    private fun disposeWeb() {
        val page = web ?: return
        web = null
        column.removeView(page)
        try { page.stopLoading() } catch (_: RuntimeException) { /* provider unavailable */ }
        try { page.destroy() } catch (_: RuntimeException) { /* still revoke the forwarding lease */ }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        LocalEditorReentry.select(
            currentId = id,
            selectedId = intent.getStringExtra("instanceId"),
            closed = closed,
            retire = ::retireEditor,
            recreate = { recreate() },
            finish = { finish() }
        )
    }

    private fun allowed(address: String, resource: Boolean): Boolean {
        return try {
            if (closed || owner !== this || !cookiesReady) return false
            if (ownedSession is UmlInstanceLauncher.Session && forward?.isActive != true) return false
            val expected = policy ?: return false
            if (resource) expected.requireAllowedEditorResource(address) else expected.requireAllowedEditorNavigation(address)
            true
        } catch (_: Exception) { false }
    }

    private fun currentAuthentication(): Boolean = try {
        val session = ownedSession
        val client = if (session != null && ExecutionSessionRegistry.get(id) === session) session.bridgeClient() else null
        if (session is UmlInstanceLauncher.Session) {
            client != null && editorGeneration != null &&
                session.editorService()?.authenticated(client, editorGeneration) == true
        } else {
            val result = client?.feature("STATUS", "code-server")
            result != null && result.accepted() && editorGeneration != null &&
                LocalEditorReadiness.ready(LocalEditorReadiness.parse(result.payload()), editorGeneration)
        }
    } catch (_: Exception) { false }

    private fun healthy(): Boolean {
        return try {
            val endpoint = policy ?: return false
            val origin = endpoint.origin().toString()
            fun request(path: String, check: (HttpURLConnection) -> Boolean): Boolean {
                val connection = URL(origin + path).openConnection(Proxy.NO_PROXY) as HttpURLConnection
                try {
                    connection.connectTimeout = 2000
                    connection.readTimeout = 2000
                    connection.instanceFollowRedirects = false
                    connection.useCaches = false
                    connection.setRequestProperty("Connection", "close")
                    return check(connection)
                } finally { connection.disconnect() }
            }
            val uml = ownedSession is UmlInstanceLauncher.Session
            request("healthz") {
                it.responseCode == 200 && (!uml || it.inputStream.bufferedReader().use { reader ->
                    val body = CharArray(1025)
                    var count = 0
                    while (count < body.size) {
                        val n = reader.read(body, count, body.size - count)
                        if (n < 0) break
                        count += n
                    }
                    count < body.size && JSONObject(String(body, 0, count)).opt("status") == "alive"
                })
            } && (!uml || request("") {
                it.setRequestProperty("Accept", "text/html")
                it.responseCode in setOf(302, 303, 401, 403)
            })
        } catch (_: Exception) { false }
    }

    private fun enableLan() {
        work.execute {
            try {
                if (ownedSession !is QemuInstanceLauncher.Session) return@execute
                authenticated = currentAuthentication()
                if (!authenticated || !healthy() || closed || !foreground) error("认证或服务健康状态未通过")
                val target = forward ?: error("本地转发不存在")
                synchronized(lanLock) {
                    if (closed || !foreground) error("页面已离开前台")
                    closeLan()
                    val next = LocalTcpRelay(target.hostPort())
                    try {
                        next.startLan(18081, LocalTcpRelay.LanLease(true, true, Instant.now().plusSeconds(600)))
                        lan = next
                    } catch (failure: Exception) { next.close(); throw failure }
                }
            } catch (failure: Exception) { main.post { if (!closed) status.text = failure.message ?: "局域网端口未开启" } }
        }
    }

    private fun closeLan() = synchronized(lanLock) {
        lan?.close()
        lan = null
    }

    private fun cleanup(): Boolean {
        cookiesReady = false
        authenticated = false
        editorGeneration = null
        policy = null
        var revoked = true
        try { closeLan() } catch (_: Exception) { revoked = false }
        try { forward?.close(); forward = null } catch (_: Exception) { revoked = false }
        try {
            val session = ownedSession
            if (needsRevocation && session != null && ExecutionSessionRegistry.get(id) === session) {
                val client = session.bridgeClient() ?: error("控制连接不可用")
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30)
                var accepted = false
                var terminal = false
                while (System.nanoTime() < deadline) {
                    if (!accepted) accepted = client.feature("UNEXPOSE", "code-server").accepted()
                    val result = client.feature("STATUS", "code-server")
                    if (result.accepted()) {
                        val state = JSONObject(result.payload() ?: "{}")
                        if (!state.optBoolean("exposed", false) && !state.optBoolean("job_active", false)) {
                            terminal = true
                            break
                        }
                    }
                    Thread.sleep(200)
                }
                if (!terminal) revoked = false
            }
        } catch (_: Exception) { revoked = false }
        policy = null
        if (revoked) {
            needsRevocation = false
            ownedSession = null
            if (pendingRevocation === this) pendingRevocation = null
        } else {
            pendingRevocation = this
            main.post {
                val message = "服务监听撤销未确认，请停止该实例后再打开编辑器"
                if (!closed) status.text = message
                android.widget.Toast.makeText(applicationContext, message, android.widget.Toast.LENGTH_LONG).show()
            }
        }
        return revoked
    }

    override fun onStart() {
        super.onStart()
        foreground = true
        if (!closed && policy != null && cookiesReady) main.post(health)
    }

    override fun onStop() {
        foreground = false
        main.removeCallbacks(health)
        if (ownedSession is UmlInstanceLauncher.Session) disconnectPrivate()
        try { closeLan() } catch (_: Exception) { work.execute { cleanup() } }
        super.onStop()
    }

    private fun disconnectPrivate() {
        cookiesReady = false
        disposeWeb()
        work.execute {
            val revoked = cleanup()
            main.post { if (!closed) showProblem("离开页面后已断开本机编辑器连接。请重新检查并登录。", revoked) }
        }
    }

    private fun retireEditor() {
        if (!retired.compareAndSet(false, true)) return
        closed = true
        foreground = false
        cookiesReady = false
        try { closeLan() } catch (_: Exception) { /* The queued cleanup retains this owner for retry. */ }
        main.removeCallbacksAndMessages(null)
        disposeWeb()
        work.execute { cleanup() }
        if (owner === this) owner = null
    }

    override fun onDestroy() {
        retireEditor()
        super.onDestroy()
    }
}
