package io.github.nyzeep.orchestella

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import androidx.activity.addCallback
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
        const val EXTRA_PROJECT_TOKEN = "projectToken"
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
    private lateinit var startButton: MaterialButton
    private data class StartOffer(val service: LocalEditorService, val revision: String, val directory: String,
                                  val epoch: Long, val expires: Long)
    private var offer: StartOffer? = null
    private var checkWhenVisible = true
    private lateinit var manage: MaterialButton
    private var canManage = false
    private var needsRevocation = false
    @Volatile private var editorGeneration: String? = null
    private val links by lazy { ProjectLinks(applicationContext) }
    @Volatile private var destination: EditorDestination? = null
    private var directoryKey: String? = null
    private var requestedToken: String? = null
    @Volatile private var pauseEpoch = 0L
    @Volatile private var paused = false
    @Volatile private var stopping = false
    @Volatile internal var lastLogout: EditorLogout? = null
        private set
    @Volatile internal var editorAuthenticatedAt = -1L
        private set
    private var receipt: String? = null
    private val backgroundTimeout = Runnable {
        if (!closed && !foreground && paused) disconnectPrivate()
    }
    private lateinit var column: LinearLayout
    private lateinit var header: LinearLayout
    @Volatile private var web: WebView? = null
    private lateinit var lanButton: MaterialButton
    private lateinit var signOut: MaterialButton
    private lateinit var stopService: MaterialButton
    private var id: String? = null
    @Volatile private var forward: ExecutionSession.ServiceForward? = null
    @Volatile private var lan: LocalTcpRelay? = null
    @Volatile private var policy: EndpointPolicy? = null
    @Volatile private var closed = false
    @Volatile private var authenticated = false
    @Volatile private var ownedSession: ExecutionSession? = null
    private val health = object : Runnable {
        override fun run() {
            if (closed || stopping || !foreground || policy == null || !cookiesReady || !healthPending.compareAndSet(false, true)) return
            val epoch = pauseEpoch
            val endpoint = policy
            val resuming = paused
            work.execute {
                try {
                    if (closed || stopping || !foreground || epoch != pauseEpoch || policy !== endpoint) return@execute
                    authenticated = currentAuthentication(resuming)
                    val alive = forward?.isActive == true && healthy() && authenticated
                    if (closed || stopping || !foreground || epoch != pauseEpoch || policy !== endpoint) return@execute
                    if (!alive) {
                        val failure = logoutFailure()
                        val revoked = cleanup()
                        main.post { if (!closed && !stopping) showProblem(failure ?: "项目、服务或本机连接已变化。请重新检查。", revoked) }
                        return@execute
                    }
                    main.post {
                        if (!closed && !stopping && epoch == pauseEpoch && foreground && policy === endpoint) {
                            if (resuming) resumePage()
                            status.text = when {
                                lan?.binding() != null -> "局域网已显式开启：0.0.0.0:${lan?.binding()?.port()}，十分钟内自动关闭。"
                                destination != null -> privateStatus()
                                else -> "仅本机访问 · 使用 code-server 密码登录"
                            }
                            lanButton.text = if (lan?.binding() != null) "关闭局域网协作" else "开启局域网协作"
                            lanButton.isEnabled = ownedSession is QemuInstanceLauncher.Session && alive && authenticated
                        }
                    }
                } finally {
                    healthPending.set(false)
                    main.post {
                        if (!closed && !stopping && foreground && policy != null) {
                            main.removeCallbacks(this)
                            main.postDelayed(this, if (paused) 0 else 2000)
                        }
                    }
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
        requestedToken = projectToken(intent)
        if (id.isNullOrBlank()) { finish(); return }
        onBackPressedDispatcher.addCallback(this) {
            if (web == null || destination == null) finish()
            else OeDialogHost.attach(this@LocalEditorActivity).show(OeDialogSpec(
                title = "关闭编辑器窗口？",
                message = "请先保存更改。关闭窗口会收回手机上的临时入口，实例中的服务仍会运行。",
                positive = OeDialogAction("关闭窗口") { finish() },
                negative = OeDialogAction("取消"),
            ))
        }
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
                    message = "注销此页面的登录，其他会话或已复制的凭据可能仍然有效。要结束当前访问，请停止 code-server。",
                    positive = OeDialogAction("注销") {
                        signOutPage()
                    },
                    negative = OeDialogAction("取消"),
                ))
            }
        }
        stopService = MaterialButton(this).apply {
            text = "停止服务"
            OeLegacyViewStyle.action(this)
            setOnClickListener {
                OeDialogHost.attach(this@LocalEditorActivity).show(OeDialogSpec(
                    title = "停止 code-server？",
                    message = "请先保存文件。所有连接都会中断，临时入口将被收回。Linux 实例继续运行。",
                    positive = OeDialogAction("确认停服", destructive = true) { stopEditor() },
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
            addView(stopService, LinearLayout.LayoutParams(0, -2, 1f))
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
        startButton = button("启动并打开", true) {
            val approval = offer ?: return@button
            offer = null
            connect(approval)
        }.apply { visibility = View.GONE }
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
            addView(startButton)
            addView(manage)
            addView(retry)
            addView(button("返回") { finish() })
        }
        guidance = ScrollView(this).apply { isFillViewport = true; addView(panel) }
        column.addView(guidance, LinearLayout.LayoutParams(-1, 0, 1f))
        column.addView(header)
        setContentView(column)
        ThemeApplier.bind(this)
    }

    private fun showProblem(message: String, revoked: Boolean) {
        main.removeCallbacks(health)
        offer = null
        startButton.visibility = View.GONE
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

    private fun connect(approval: StartOffer? = null) {
        offer = null
        startButton.visibility = View.GONE
        val epoch = pauseEpoch
        receipt = null
        lastLogout = null
        paused = false
        editorAuthenticatedAt = -1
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
                if (requestedToken != null && session !is UmlInstanceLauncher.Session)
                    error("此项目需要受管的 Debian 13 完整档。")
                canManage = true
                ownedSession = session
                val client = session.bridgeClient() ?: error("控制通道不可用")
                val ready = if (session is UmlInstanceLauncher.Session) client.isControlAuthenticated else client.isReady
                if (!ready) error("控制通道尚未认证")
                val project = requestedToken?.let { token ->
                    links.resolve(selectedId, token) ?: throw ProjectProblem("项目已失效，请重新选择。")
                }
                val service = (session as? UmlInstanceLauncher.Session)?.editorService()
                if (service != null) destination = EditorDestination(project)
                fun active() = !closed && !stopping && foreground && !paused && epoch == pauseEpoch &&
                    ExecutionSessionRegistry.get(id) === session && service != null && bindingCurrent(false)
                val state = client.feature(if (project != null) "PROBE" else "STATUS", "code-server")
                var payload = if (state.accepted()) state.payload() else null
                var checked = LocalEditorReadiness.parse(payload)
                if (project != null && service != null) {
                    val revision = LocalEditorService.startRevision(payload, instance.defaultUser())
                    if (revision != null || checked?.state() == "starting" || checked?.ready() == true) {
                        val until = SystemClock.elapsedRealtime() + 45000
                        while (!session.hasAvailableSecondaryTerminal() && active() && SystemClock.elapsedRealtime() < until)
                            Thread.sleep(250)
                        if (!active()) throw ProjectProblem("请在前台重新确认项目。")
                        val stamp = service.directory(project)
                        directoryKey = stamp
                        if (approval != null) {
                            fun approved() = approval.service === service && approval.revision == revision &&
                                approval.directory == stamp && approval.epoch == epoch &&
                                SystemClock.elapsedRealtime() < approval.expires && active()
                            if (!approved()) throw ProjectProblem("本次启动确认已失效，请重新检查。")
                            payload = service.startOnce(approval.revision, ::approved)
                            checked = LocalEditorReadiness.parse(payload)
                        } else if (revision != null) {
                            val choice = StartOffer(service, revision, stamp, epoch, SystemClock.elapsedRealtime() + 60000)
                            main.post {
                                if (!closed && foreground && pauseEpoch == epoch && !paused) {
                                    offer = choice
                                    summary.text = "启动 code-server 并打开「${project.name}」？"
                                    explanation.text = "将以实例普通用户启动本机服务。只打开 Linux 副本，不会写回手机。"
                                    startButton.visibility = View.VISIBLE
                                }
                            }
                            return@execute
                        }
                        if (checked?.state() == "starting") {
                            val generation = checkNotNull(checked).generation()
                            if (generation == "none") throw ProjectProblem("服务正在停止，请稍后检查。")
                            main.post { if (!closed) summary.text = "正在等待 code-server 完成认证…" }
                            val deadline = SystemClock.elapsedRealtime() + 150000
                            while (true) {
                                if (!active() || SystemClock.elapsedRealtime() >= deadline)
                                    throw ProjectProblem("已停止等待。服务可能仍在启动，请重新检查。")
                                Thread.sleep(1500)
                                if (!active()) throw ProjectProblem("会话已变化。")
                                val next = client.feature("STATUS", "code-server")
                                if (!next.accepted()) continue
                                val body = next.payload() ?: continue
                                checked = LocalEditorReadiness.parse(body)
                                if (checked?.generation() != generation)
                                    throw ProjectProblem("服务代次已变化，请重新检查。")
                                if (checked.state() != "starting" && !(checked.ready() && JSONObject(body).opt("job_active") == true)) break
                            }
                        }
                    }
                }
                if (!LocalEditorReadiness.ready(checked)) error(LocalEditorReadiness.guidance(checked, true))
                if (closed || ExecutionSessionRegistry.get(id) !== session) error("实例已更换，请重新检查。")
                editorGeneration = checked!!.generation()
                authenticated = true
                if (session is UmlInstanceLauncher.Session) {
                    if (service == null) error(LocalEditorReadiness.UNSUPPORTED)
                    val relay = session.portForwardingEngine() as? UmlPasstNetwork ?: error("未找到本机中继。")
                    if (!relay.awaitReady(12000) || !active() || !bindingCurrent(true))
                        error("请核对当前项目及终端的网络状态。可在实例中重新检查本机中继。")
                    forward = try {
                        service.openBound(checked.generation())
                    } catch (_: java.io.IOException) {
                        error("请先更新来宾组件并修复 code-server，再核对普通用户、认证和 8080 端口的局域网规则。")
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
                if (closed || !healthy() || !currentAuthentication() || forward?.isActive != true ||
                    session is UmlInstanceLauncher.Session && !active()) {
                    error("编辑器转发或本次认证检查未通过，请重新检查。")
                }
                val selected = policy ?: error("服务访问范围已撤销")
                editorAuthenticatedAt = SystemClock.elapsedRealtimeNanos()
                main.post { openEditor(selected) }
            } catch (failure: Exception) {
                val revoked = cleanup() && pendingRevocation == null
                val message = if (failure is IllegalStateException || failure is ProjectProblem ||
                    failure is WebLabGuest.Problem) failure.message else null
                main.post { if (!closed) showProblem(message ?: "本地服务连接失败，请确认实例和控制通道可用。", revoked) }
            }
        }
    }

    // A missing WebView provider must not prevent an offline user from
    // seeing service diagnostics or opening the terminal.
    private fun openEditor(selected: EndpointPolicy, logout: EditorLogout? = null) {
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
        stopService.visibility = signOut.visibility
        signOut.isEnabled = logout == null
        stopService.isEnabled = true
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
                    web !== page || !allowed(request.url.toString(), !request.isForMainFrame)
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    if (web !== page || !allowed(request.url.toString(), true)) return denied()
                    if (request.isForMainFrame && request.url.path == "/logout")
                        logout?.requested(SystemClock.elapsedRealtimeNanos())
                    return null
                }
                override fun onPageFinished(view: WebView, url: String) {
                    if (!privateOnly || !current() || web !== view) return
                    if (!allowed(url, false)) {
                        disconnectPrivate("页面没有返回指定项目，已关闭本机入口。请重新核对项目。")
                        return
                    }
                    val path = android.net.Uri.parse(url).path?.trimEnd('/')
                    if (path.isNullOrEmpty()) {
                        receipt = null
                        status.text = privateStatus()
                    }
                    if (path != "/login" || logout == null || logout !== lastLogout || logout.confirmedAt >= 0) return
                    logout.loginLoaded(SystemClock.elapsedRealtimeNanos())
                    // Observe one boolean only. No credentials or document contents cross the WebView boundary.
                    view.evaluateJavascript("!!document.querySelector('input[type=password]')?.getClientRects().length") { visible ->
                        if (!current() || web !== view || logout !== lastLogout || view.url != url) return@evaluateJavascript
                        if (logout.confirm(SystemClock.elapsedRealtimeNanos(), forward?.isActive == true, visible == "true")) {
                            receipt = "此窗口已注销 · 服务仍在运行"
                            signOut.isEnabled = true
                            status.text = privateStatus()
                            view.clearHistory()
                            if (!paused && foreground) view.visibility = View.VISIBLE
                        }
                    }
                }
                override fun onReceivedSslError(view: WebView, handler: android.webkit.SslErrorHandler,
                    error: android.net.http.SslError) { handler.cancel() }
            }
            if (android.os.Build.VERSION.SDK_INT >= 24) android.webkit.ServiceWorkerController.getInstance().apply {
                serviceWorkerWebSettings.allowFileAccess = false
                serviceWorkerWebSettings.allowContentAccess = false
                setServiceWorkerClient(EditorWorker(this@LocalEditorActivity))
            }
            fun load() {
                if (!current() || web !== page) return
                if (privateOnly && !foreground) return disconnectPrivate()
                try {
                    if (logout == null) {
                        CookieManager.getInstance().flush()
                        WebStorage.getInstance().deleteAllData()
                        page.clearCache(true)
                    } else page.visibility = View.INVISIBLE
                    cookiesReady = true
                    val url = if (!privateOnly) selected.origin().toString()
                        else checkNotNull(destination).address(selected, if (logout == null) "/" else "/logout")
                    page.loadUrl(url)
                    column.addView(page, LinearLayout.LayoutParams(-1, 0, 1f))
                    guidance.visibility = View.GONE
                    header.visibility = View.VISIBLE
                    if (privateOnly) status.text = privateStatus()
                    main.post(health)
                } catch (_: RuntimeException) { unavailable() }
            }
            if (logout != null) load() else CookieManager.getInstance().removeAllCookies {
                if (!privateOnly) load()
                else work.execute {
                    // The relay or cookie callback can take seconds. Re-open the
                    // exact directory chain before publishing a login surface.
                    val valid = try {
                        current() && foreground && web === page && forward?.isActive == true &&
                            bindingCurrent(true)
                    } catch (_: Exception) { false }
                    main.post {
                        if (current() && web === page) {
                            if (valid) load() else disconnectPrivate("项目目录或权限已变化，已取消打开。")
                        }
                    }
                }
            }
        } catch (_: RuntimeException) { unavailable() }
    }

    private fun privateStatus() = receipt ?: destination?.project?.let { "仅本机 · ${it.name.take(28)}" }
        ?: "仅本机 · 空工作区"

    private fun logoutFailure(): String? {
        val pending = lastLogout?.takeIf { it.confirmedAt < 0 } ?: return null
        return when (pending.failure(forward?.isActive == true)) {
            "port-released" -> "注销期间本机入口已失效，未确认注销。"
            "not-sent" -> "未观察到注销请求，已关闭窗口连接。"
            "response-unconfirmed" -> "未确认注销后的登录页面，请检查服务。"
            else -> "登录页面未显示密码框，未确认注销。"
        }
    }

    private fun signOutPage() {
        val endpoint = policy ?: return
        if (closed || stopping || paused || destination == null || !cookiesReady || !foreground) return
        val attempt = EditorLogout(SystemClock.elapsedRealtimeNanos())
        lastLogout = attempt
        receipt = "正在注销此窗口…"
        cookiesReady = false
        main.removeCallbacks(health)
        // Separate the authenticated HTTP logout from the workbench's unload
        // prompts. The fresh view shares the cookie jar but no editor history.
        disposeWeb()
        openEditor(endpoint, attempt)
        main.postDelayed({
            if (lastLogout === attempt && !closed && !stopping && policy === endpoint)
                logoutFailure()?.let { disconnectPrivate(it) }
        }, 30000)
    }

    private fun stopEditor() {
        val session = ownedSession as? UmlInstanceLauncher.Session ?: return
        val generation = editorGeneration ?: return
        if (closed || stopping || !foreground || paused) return
        stopping = true
        cookiesReady = false
        main.removeCallbacks(health)
        disposeWeb()
        header.visibility = View.GONE
        guidance.visibility = View.VISIBLE
        summary.text = "正在核对本次服务并停止…"
        explanation.text = "等待来宾确认停服和本机端口释放。"
        work.execute {
            val stopped = try {
                session.editorService()?.stop(generation) == true && forward?.isActive != true
            } catch (_: Exception) { false }
            val revoked = cleanup()
            main.post {
                stopping = false
                if (!closed) showProblem(if (stopped && revoked) "code-server 已停止，本机入口已收回。"
                    else "未能确认停服。请在「功能」页核对服务状态。", revoked)
            }
        }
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
            finish = { finish() },
            currentToken = requestedToken,
            selectedToken = projectToken(intent)
        )
        if (!closed && destination != null && web != null) {
            pausePage()
            if (foreground) main.post(health)
        } else if (!closed && web == null && !stopping && retry.visibility == View.VISIBLE) {
            if (foreground) connect() else checkWhenVisible = true
        }
    }

    private fun projectToken(intent: Intent): String? =
        if (intent.hasExtra(EXTRA_PROJECT_TOKEN)) intent.getStringExtra(EXTRA_PROJECT_TOKEN).orEmpty() else null

    private fun allowed(address: String, resource: Boolean): Boolean {
        return try {
            if (closed || owner !== this || !cookiesReady) return false
            if (ownedSession is UmlInstanceLauncher.Session && forward?.isActive != true) return false
            val expected = policy ?: return false
            if (ownedSession is UmlInstanceLauncher.Session) {
                return destination?.allows(expected, address, resource) == true
            }
            if (resource) expected.requireAllowedEditorResource(address) else expected.requireAllowedEditorNavigation(address)
            true
        } catch (_: Exception) { false }
    }

    private fun bindingCurrent(checkDirectory: Boolean): Boolean {
        val session = ownedSession as? UmlInstanceLauncher.Session ?: return false
        val selected = destination ?: return false
        val expected = selected.project ?: return requestedToken == null
        val actual = links.resolve(id ?: return false, expected.token) ?: return false
        if (actual != expected) return false
        return !checkDirectory || (session.editorService()?.directory(actual) == directoryKey &&
            links.resolve(actual.instanceId, actual.token) == actual)
    }

    private fun currentAuthentication(checkDirectory: Boolean = false): Boolean = try {
        val session = ownedSession
        val client = if (session != null && ExecutionSessionRegistry.get(id) === session) session.bridgeClient() else null
        if (session is UmlInstanceLauncher.Session) {
            client != null && editorGeneration != null && bindingCurrent(checkDirectory) &&
                session.editorService()?.authenticated(client, editorGeneration) == true && bindingCurrent(false)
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
        destination = null
        directoryKey = null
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
        main.removeCallbacks(backgroundTimeout)
        if (!closed && checkWhenVisible) {
            checkWhenVisible = false
            connect()
        }
        if (!closed && policy != null && cookiesReady) main.post(health)
    }

    override fun onStop() {
        foreground = false
        main.removeCallbacks(health)
        if (ownedSession is UmlInstanceLauncher.Session && !closed && !stopping) {
            if (isFinishing || isChangingConfigurations) retireEditor()
            else if (web == null || !cookiesReady) disconnectPrivate()
            else {
                pausePage()
                main.postDelayed(backgroundTimeout, 20000)
            }
        }
        try { closeLan() } catch (_: Exception) { work.execute { cleanup() } }
        super.onStop()
    }

    private fun pausePage() {
        pauseEpoch++
        paused = true
        web?.visibility = View.INVISIBLE
        web?.onPause()
        header.visibility = View.GONE
        summary.text = "正在复核项目和服务…"
        explanation.text = "同一实例、目录和服务均有效时继续编辑。"
        guidance.visibility = View.VISIBLE
    }

    private fun resumePage() {
        paused = false
        web?.onResume()
        if (lastLogout?.confirmedAt != -1L) web?.visibility = View.VISIBLE
        guidance.visibility = View.GONE
        header.visibility = View.VISIBLE
    }

    private fun disconnectPrivate(reason: String = "离开页面后已断开本机编辑器连接。请重新检查并登录。") {
        pauseEpoch++
        offer = null
        startButton.visibility = View.GONE
        main.removeCallbacks(backgroundTimeout)
        main.removeCallbacks(health)
        cookiesReady = false
        disposeWeb()
        work.execute {
            val revoked = cleanup()
            main.post { if (!closed) showProblem(reason, revoked) }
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
