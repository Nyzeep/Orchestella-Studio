package io.github.nyzeep.orchestella

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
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
import io.github.nyzeep.orchestella.EditorTelemetry.LogoutStage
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
    private val visibility = EditorForeground()
    private val operations = EditorOperations()
    private var offer: EditorStartOffer? = null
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
    private var windowUi = EditorWindowUi.SIGN_IN
    private val backgroundTimeout = Runnable {
        if (!closed && !foreground && paused) disconnectPrivate()
    }
    private lateinit var column: LinearLayout
    private lateinit var header: LinearLayout
    @Volatile private var web: WebView? = null
    private lateinit var lanButton: MaterialButton
    private lateinit var help: MaterialButton
    private lateinit var windowAction: MaterialButton
    private lateinit var stopService: MaterialButton
    private var id: String? = null
    @Volatile private var forward: ExecutionSession.ServiceForward? = null
    @Volatile private var lan: LocalTcpRelay? = null
    @Volatile private var policy: EndpointPolicy? = null
    @Volatile private var closed = false
    @Volatile private var authenticated = false
    @Volatile private var ownedSession: ExecutionSession? = null
    @Volatile private var firstClose = EditorTelemetry.FirstCloseRecorder()
    private val hostRevocation = EditorRevocationTracker()
    private val recheck = EditorRecheck()
    private fun logEditor(line: String) {
        runCatching { Log.i(EditorTelemetry.LOG_TAG, line) }
    }
    private fun samePageMask(endpoint: EndpointPolicy, page: WebView, visible: Any, epoch: Long): Int =
        EditorTelemetry.samePageMask(
            closed = closed,
            stopping = stopping,
            foreground = foreground,
            cookiesReady = cookiesReady,
            ownerMatch = owner === this@LocalEditorActivity,
            epochMatch = epoch == pauseEpoch,
            policyMatch = policy === endpoint,
            webMatch = web === page,
            visibilityMatch = visibility.current === visible,
        )
    private fun recordFirstClose(
        reason: EditorTelemetry.CloseReason,
        failMask: Int = 0,
        check: EditorCheck? = null,
        detail: String = "none",
        recheckPending: Boolean = recheck.pending != null,
    ) {
        firstClose.record(reason, failMask, recheckPending, check, detail)?.let(::logEditor)
    }
    private data class PageCheckOutcome(
        val check: EditorCheck,
        val probeCheck: EditorCheck? = null,
        val probeSummary: EditorTelemetry.ProbeSummary? = null,
        val http: EditorTelemetry.HttpResult? = null,
        val stage: String = "none",
        val errorClass: String = "none",
    )
    private val health = object : Runnable {
        override fun run() {
            val endpoint = policy ?: return
            val page = web ?: return
            val session = ownedSession ?: return
            val lease = forward ?: return
            val visible = visibility.current ?: return
            val epoch = pauseEpoch
            val attempt = recheck.pending
            val resuming = paused
            fun samePage() = samePageMask(endpoint, page, visible, epoch) == 0
            if (!samePage() || !healthPending.compareAndSet(false, true)) return
            val checkStartMs = SystemClock.elapsedRealtime()
            work.execute {
                val outcome = if (samePage()) checkPageDetailed(session, lease, resuming, ::samePage)
                    else PageCheckOutcome(EditorCheck.OWNER_LOST, stage = "pre_worker")
                val elapsedMs = SystemClock.elapsedRealtime() - checkStartMs
                main.post {
                    healthPending.set(false)
                    val failMask = samePageMask(endpoint, page, visible, epoch)
                    val curForward = forward
                    val hasForward = curForward != null
                    val sameForward = curForward === lease
                    val leaseActive = lease.isActive
                    val hadPending = attempt != null
                    fun logHealth(check: EditorCheck) {
                        logEditor(EditorTelemetry.formatCheck(
                            result = check, probe = outcome.probeCheck, http = outcome.http,
                            elapsedMs = elapsedMs, hasForward = hasForward, sameForward = sameForward,
                            leaseActive = leaseActive, resuming = resuming, recheckPending = hadPending,
                            samePageFailMask = failMask, stage = outcome.stage, errorClass = outcome.errorClass,
                        ))
                    }
                    if (failMask != 0) {
                        logHealth(outcome.check)
                        // A resume or a fresh page may have posted a check while this one was in flight.
                        if (!closed && !stopping && foreground && cookiesReady && policy != null && web != null) {
                            main.removeCallbacks(this)
                            main.post(this)
                        }
                        return@post
                    }
                    val result = when {
                        ownedSession !== session || ExecutionSessionRegistry.get(id) !== session -> EditorCheck.OWNER_LOST
                        curForward !== lease || !leaseActive -> EditorCheck.FORWARD_LOST
                        else -> outcome.check
                    }
                    if (result != EditorCheck.VERIFIED || resuming || hadPending ||
                        outcome.http?.stage == EditorTelemetry.HttpStage.HEARTBEAT_REFRESH) {
                        outcome.probeSummary?.let { logEditor(EditorTelemetry.formatProbe(it)) }
                        logHealth(result)
                    }
                    val eligible = session is UmlInstanceLauncher.Session && destination?.project != null &&
                        lastLogout?.confirmedAt != -1L
                    val now = SystemClock.elapsedRealtime()
                    val closeOutcome = recheck.classifyClose(attempt, result, eligible, now)
                    val action = recheck.complete(attempt, result, failMask == 0, eligible, now) {
                        // The single editor worker may still be waiting for a PTY. Revoke the
                        // captured listener independently. Its close checks the exact lease.
                        if (forward === lease && ownedSession === session && policy === endpoint) {
                            Thread({ runCatching { lease.close() } }, "editor-lease-revoke").start()
                        }
                    }
                    if (action == EditorRecheck.Action.IGNORE) return@post
                    authenticated = action == EditorRecheck.Action.DISPLAY
                    main.removeCallbacks(this)
                    when (action) {
                        EditorRecheck.Action.COVER -> {
                            pausePage()
                            page.clearFocus()
                            page.isEnabled = false
                            val ticket = checkNotNull(recheck.pending)
                            main.postDelayed({
                                if (!closed && web === page && recheck.expire(ticket)) {
                                    disconnectPrivate(
                                        reason = "服务复核已超时。请重新检查连接。",
                                        closeReason = EditorTelemetry.CloseReason.RECHECK_EXPIRED,
                                        failMask = samePageMask(endpoint, page, visible, pauseEpoch),
                                        check = result,
                                        detail = "timeout",
                                        recheckPending = true,
                                    )
                                }
                            }, EditorRecheck.LIMIT_MS)
                            main.postDelayed(this, EditorRecheck.DELAY_MS)
                        }
                        EditorRecheck.Action.DISPLAY -> {
                            if (resuming) resumePage()
                            if (session is QemuInstanceLauncher.Session) {
                                val binding = lan?.binding()
                                status.text = if (binding != null)
                                    "局域网已显式开启：0.0.0.0:${binding.port()}，十分钟内自动关闭。"
                                else "仅本机访问 · 使用 code-server 密码登录"
                                lanButton.text = if (binding != null) "关闭局域网协作" else "开启局域网协作"
                                lanButton.isEnabled = true
                            }
                            main.postDelayed(this, 2000)
                        }
                        EditorRecheck.Action.CLOSE -> {
                            val closeReason = when {
                                !hadPending -> EditorTelemetry.CloseReason.HEALTH_CHECK
                                closeOutcome == EditorRecheck.CloseOutcome.EXPIRED -> EditorTelemetry.CloseReason.RECHECK_EXPIRED
                                closeOutcome == EditorRecheck.CloseOutcome.INELIGIBLE -> EditorTelemetry.CloseReason.RECHECK_INELIGIBLE
                                else -> EditorTelemetry.CloseReason.RECHECK_FAILED
                            }
                            val closeDetail = when {
                                hadPending && closeOutcome == EditorRecheck.CloseOutcome.EXPIRED -> "timeout"
                                hadPending && closeOutcome == EditorRecheck.CloseOutcome.INELIGIBLE -> "ineligible"
                                hadPending && closeOutcome == EditorRecheck.CloseOutcome.FAILED -> "repeat_fail"
                                else -> outcome.http?.failure?.name ?: outcome.stage
                            }
                            disconnectPrivate(
                                reason = logoutFailure() ?: result.message(),
                                closeReason = closeReason,
                                failMask = failMask,
                                check = result,
                                detail = closeDetail,
                                recheckPending = hadPending,
                            )
                        }
                        EditorRecheck.Action.IGNORE -> Unit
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
        onBackPressedDispatcher.addCallback(this) { closeWindow() }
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
        help = MaterialButton(this).apply {
            text = "帮助"
            OeLegacyViewStyle.action(this)
            ThemeApplier.setRole(this, ThemeApplier.Role.SECONDARY_ACTION)
            setOnClickListener { showEditorHelp() }
        }
        windowAction = MaterialButton(this).apply {
            OeLegacyViewStyle.action(this)
            setOnClickListener {
                if (!windowUi.canSignOut) {
                    closeWindow()
                    return@setOnClickListener
                }
                OeDialogHost.attach(this@LocalEditorActivity).show(OeDialogSpec(
                    title = "注销此窗口？",
                    message = "请先保存文件。此窗口会返回密码页，服务继续运行。其他会话和已复制的凭据可能仍有效。",
                    positive = OeDialogAction("注销本窗") { signOutPage() },
                    negative = OeDialogAction("取消"),
                    modal = true,
                ))
            }
        }
        stopService = MaterialButton(this).apply {
            text = "停止服务"
            OeLegacyViewStyle.action(this)
            setOnClickListener {
                OeDialogHost.attach(this@LocalEditorActivity).show(OeDialogSpec(
                    title = "停止 code-server？",
                    message = "请先保存文件。连接到此服务的所有窗口都会断开。Linux 实例继续运行，密码不变。",
                    positive = OeDialogAction("停止服务", destructive = true) { stopEditor() },
                    negative = OeDialogAction("取消"),
                    modal = true,
                ))
            }
        }
        val gap = resources.getDimensionPixelSize(R.dimen.oe_space_sm)
        header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(inset, 0, inset, 0)
            addView(status, LinearLayout.LayoutParams(0, -2, 1f))
            addView(lanButton, LinearLayout.LayoutParams(0, -2, 1f))
            addView(help, LinearLayout.LayoutParams(-2, -2))
            addView(windowAction, LinearLayout.LayoutParams(0, -2, 1f))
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

    private fun closeWindow() {
        if (web == null || destination == null) finish()
        else OeDialogHost.attach(this).show(OeDialogSpec(
            title = "关闭编辑器窗口？",
            message = windowUi.closeMessage,
            positive = OeDialogAction("关闭窗口") { finish() },
            negative = OeDialogAction("取消"),
            modal = true,
        ))
    }

    private fun showEditorHelp() {
        val login = if (windowUi.canSignOut) "" else
            "登录密码见实例普通用户的 ~/.config/code-server/config.yaml。\n\n"
        OeDialogHost.attach(this).show(OeDialogSpec(
            title = "编辑器帮助",
            message = login + "在编辑器菜单选择 View → Appearance → Secondary Side Bar，可收起或展开 Chat。\n\n" +
                "要让新项目默认收起副侧栏，在用户设置中搜索下方设置名，选择 hidden。重置此项即可恢复。",
            longText = "workbench.secondarySideBar.defaultVisibility",
            positive = OeDialogAction("关闭帮助"),
            modal = true,
        ))
    }

    private fun renderPrivateHeader() {
        status.text = windowUi.status(destination?.project?.name)
        windowAction.text = if (windowUi.canSignOut) "注销本窗" else "关闭窗口"
    }

    private fun postResult(operation: Long, update: () -> Unit) {
        main.post {
            if (!closed && owner === this) operations.applyIfCurrent(operation, update)
        }
    }

    private fun showResult(
        message: String,
        revoked: Boolean,
        detail: String = "未开放本机入口。无需开启局域网协作。",
        connectionFailed: Boolean = false,
    ) {
        windowUi = if (connectionFailed && revoked) EditorWindowUi.CHECK_FAILED else EditorWindowUi.RESULT
        main.removeCallbacks(health)
        offer = null
        startButton.visibility = View.GONE
        disposeWeb()
        header.visibility = View.GONE
        lanButton.isEnabled = false
        guidance.visibility = View.VISIBLE
        summary.text = message
        explanation.text = if (revoked) detail else "未能确认本机入口已收回，请先停止对应实例。"
        manage.text = if (canManage) "管理 code-server" else "打开实例终端"
        manage.visibility = if (revoked && ExecutionSessionRegistry.get(id) != null) View.VISIBLE else View.GONE
        retry.isEnabled = revoked
        retry.visibility = if (revoked) View.VISIBLE else View.GONE
    }

    private fun connect(approval: EditorStartOffer? = null) {
        val visible = visibility.current ?: return
        val operation = operations.begin()
        firstClose = EditorTelemetry.FirstCloseRecorder()
        offer = null
        startButton.visibility = View.GONE
        val epoch = pauseEpoch
        windowUi = EditorWindowUi.SIGN_IN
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
                fun active() = operation == operations.current && !closed && !stopping && foreground && !paused && epoch == pauseEpoch &&
                    (project == null || visibility.current === visible) &&
                    ExecutionSessionRegistry.get(id) === session && service != null && bindingCurrent(false)
                val state = client.feature(if (project != null) "PROBE" else "STATUS", "code-server")
                var payload = if (state.accepted()) state.payload() else null
                var checked = LocalEditorReadiness.parse(payload)
                if (project != null && service != null) {
                    fun awaitTerminal() {
                        val until = SystemClock.elapsedRealtime() + 45000
                        while (!session.hasAvailableSecondaryTerminal() && active() && SystemClock.elapsedRealtime() < until)
                            Thread.sleep(250)
                        if (!active() || !session.hasAvailableSecondaryTerminal()) throw ProjectProblem("请在前台重新确认项目。")
                    }
                    var proven: WebLabGuest.RestartEvidence? = null
                    val revision = LocalEditorService.startRevision(payload, instance.defaultUser()) {
                        awaitTerminal()
                        service.restartEvidence(project).also { proven = it }.bootId()
                    }
                    if (revision != null || checked?.state() == "starting" || checked?.ready() == true) {
                        val stamp = proven?.directory() ?: run {
                            awaitTerminal()
                            service.directory(project)
                        }
                        if (!active()) throw ProjectProblem("请在前台重新确认项目。")
                        directoryKey = stamp
                        if (approval != null) {
                            fun approved() = active() && approval.matches(service, revision, stamp, pauseEpoch,
                                SystemClock.elapsedRealtime(), visibility.current)
                            payload = approval.once(service, revision, stamp, pauseEpoch, SystemClock.elapsedRealtime(),
                                visibility.current) {
                                service.startOnce(approval.revision, project, stamp, ::approved)
                            } ?: throw ProjectProblem("本次启动确认已失效，请重新检查。")
                            checked = LocalEditorReadiness.parse(payload)
                            if (approval.revision.currentBoot != null && checked?.generation() == approval.revision.job)
                                throw ProjectProblem("服务未返回新的启动标识，请检查服务状态。")
                        } else if (revision != null) {
                            val choice = EditorStartOffer(service, revision, stamp, epoch,
                                SystemClock.elapsedRealtime() + 60000, visible)
                            postResult(operation) {
                                if (!closed && foreground && pauseEpoch == epoch && !paused && visibility.current === visible) {
                                    offer = choice
                                    summary.text = "启动 code-server 并打开「${project.name}」？"
                                    explanation.text = if (revision.currentBoot != null)
                                        "实例已重启，已核实旧服务未运行且端口空闲。确认后将以普通用户启动新服务，只打开 Linux 副本。"
                                    else "将以实例普通用户启动本机服务。只打开 Linux 副本，不会写回手机。"
                                    startButton.visibility = View.VISIBLE
                                }
                            }
                            return@execute
                        }
                        if (checked?.state() == "starting") {
                            val generation = checkNotNull(checked).generation()
                            if (generation == "none") throw ProjectProblem("服务正在停止，请稍后检查。")
                            postResult(operation) { summary.text = "正在等待 code-server 完成认证…" }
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
                val lease = checkNotNull(forward)
                val expected = editorGeneration
                policy = EndpointPolicy.loopback("http", lease.hostPort())
                fun connected() = session is UmlInstanceLauncher.Session && active() && ownedSession === session &&
                    session.bridgeClient() === client && client.isControlAuthenticated &&
                    session.editorService() === service && expected != null && editorGeneration == expected &&
                    forward === lease && lease.isActive
                val valid = !closed && if (session is UmlInstanceLauncher.Session) healthy(::connected) else healthy()
                if (closed || !valid || !currentAuthentication() || forward?.isActive != true ||
                    session is UmlInstanceLauncher.Session && !active()) {
                    error("编辑器转发或本次认证检查未通过，请重新检查。")
                }
                val selected = policy ?: error("服务访问范围已撤销")
                editorAuthenticatedAt = SystemClock.elapsedRealtimeNanos()
                postResult(operation) {
                    if (project == null || visibility.current === visible && epoch == pauseEpoch) openEditor(selected)
                    else if (!closed && policy === selected) disconnectPrivate(closeReason = EditorTelemetry.CloseReason.VISIBILITY_CHANGED)
                }
            } catch (failure: Exception) {
                logEditor(EditorTelemetry.formatConnectError(failure, forward != null, forward?.isActive == true))
                val hostUnconfirmed = EditorRevocationTracker.containsUnconfirmedForwardRevocation(failure)
                if (hostUnconfirmed) hostRevocation.markUnconfirmed(ownedSession)
                val revoked = cleanup() && pendingRevocation == null
                val message = when {
                    hostUnconfirmed -> EditorRevocationTracker.UNCONFIRMED_MESSAGE
                    failure is IllegalStateException || failure is ProjectProblem ||
                        failure is WebLabGuest.Problem -> failure.message
                    else -> null
                }
                recordFirstClose(EditorTelemetry.CloseReason.CONNECT_FAIL, detail = EditorTelemetry.safeClassName(failure))
                postResult(operation) {
                    showResult(message ?: "本地服务连接失败，请确认实例和控制通道可用。", revoked, connectionFailed = true)
                }
            }
        }
    }

    // A missing WebView provider must not prevent an offline user from
    // seeing service diagnostics or opening the terminal.
    private fun openEditor(selected: EndpointPolicy, logout: EditorLogout? = null) {
        fun current() = !closed && owner === this && policy === selected
        fun unavailable() {
            if (!current()) return
            disconnectPrivate("无法打开系统 WebView。请确认它已启用，再重新检查。",
                closeReason = EditorTelemetry.CloseReason.WEBVIEW_UNAVAILABLE)
        }
        if (!current()) return
        val privateOnly = ownedSession is UmlInstanceLauncher.Session
        lanButton.visibility = if (privateOnly) View.GONE else View.VISIBLE
        windowAction.visibility = if (privateOnly) View.VISIBLE else View.GONE
        help.visibility = windowAction.visibility
        stopService.visibility = windowAction.visibility
        stopService.isEnabled = true
        if (privateOnly) {
            val padding = resources.getDimensionPixelSize(R.dimen.oe_space_sm)
            header.setPadding(padding, 0, padding, 0)
            status.maxLines = 2
            status.ellipsize = android.text.TextUtils.TruncateAt.END
            status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        if (privateOnly && !foreground) {
            disconnectPrivate(closeReason = EditorTelemetry.CloseReason.VISIBILITY_CHANGED)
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
                private val observed = java.util.concurrent.ConcurrentHashMap.newKeySet<LogoutStage>()
                private fun observe(stage: LogoutStage) {
                    if (logout == null || web !== page || !observed.add(stage)) return
                    logEditor(EditorTelemetry.formatLogout(stage,
                        (SystemClock.elapsedRealtimeNanos() - logout.startedAt) / 1_000_000L))
                }
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val reject = web !== page || !allowed(request.url.toString(), !request.isForMainFrame)
                    if (reject && request.isForMainFrame) observe(LogoutStage.NAV_DENIED)
                    return reject
                }
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    if (web !== page || !allowed(request.url.toString(), true)) {
                        if (request.isForMainFrame) observe(LogoutStage.RESOURCE_DENIED)
                        return denied()
                    }
                    if (request.isForMainFrame && request.url.path == "/logout") {
                        logout?.requested(SystemClock.elapsedRealtimeNanos())
                        observe(LogoutStage.REQUEST)
                    }
                    return null
                }
                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) =
                    observe(LogoutStage.MAIN_STARTED)
                override fun onPageCommitVisible(view: WebView, url: String) = observe(LogoutStage.COMMITTED)
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                    if (request.isForMainFrame) observe(LogoutStage.MAIN_NETWORK_ERROR)
                    super.onReceivedError(view, request, error)
                }
                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                    if (request.isForMainFrame) observe(LogoutStage.MAIN_HTTP_ERROR)
                }
                override fun onPageFinished(view: WebView, url: String) {
                    if (!privateOnly || !current() || web !== view) return
                    observe(LogoutStage.FINISHED)
                    if (!allowed(url, false)) {
                        disconnectPrivate(
                            "页面没有返回指定项目。请重新核对项目。",
                            closeReason = EditorTelemetry.CloseReason.PAGE_FINISHED_DENIED,
                        )
                        return
                    }
                    if (view.url != url) return
                    val path = android.net.Uri.parse(url).path
                    val next = windowUi.pageFinished(path)
                    if (next != windowUi) {
                        windowUi = next
                        renderPrivateHeader()
                    }
                    if (path?.trimEnd('/') != "/login" || logout == null || logout !== lastLogout || logout.confirmedAt >= 0) return
                    logout.loginLoaded(SystemClock.elapsedRealtimeNanos())
                    observe(LogoutStage.LOGIN_LOADED)
                    // Observe one boolean only. No credentials or document contents cross the WebView boundary.
                    view.evaluateJavascript("!!document.querySelector('input[type=password]')?.getClientRects().length") { visible ->
                        if (!current() || web !== view || logout !== lastLogout || view.url != url) return@evaluateJavascript
                        if (visible != "true") observe(LogoutStage.FORM_ABSENT)
                        if (logout.confirm(SystemClock.elapsedRealtimeNanos(), forward?.isActive == true, visible == "true")) {
                            observe(LogoutStage.CONFIRMED)
                            windowUi = EditorWindowUi.SIGNED_OUT
                            renderPrivateHeader()
                            view.clearHistory()
                            if (!paused && foreground) view.visibility = View.VISIBLE
                        }
                    }
                }
                override fun onReceivedSslError(view: WebView, handler: android.webkit.SslErrorHandler,
                    error: android.net.http.SslError) { handler.cancel() }
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean =
                    EditorTelemetry.handleRenderProcessGone(
                        didCrash = detail.didCrash(),
                        priorityAtExit = detail.rendererPriorityAtExit(),
                        log = ::logEditor,
                    ) { message ->
                        if (web === view && !closed) {
                            disconnectPrivate(
                                reason = message,
                                closeReason = EditorTelemetry.CloseReason.WEBVIEW_RENDER_GONE,
                                detail = if (detail.didCrash()) "crash" else "killed",
                            )
                        }
                    }
            }
            if (android.os.Build.VERSION.SDK_INT >= 24) android.webkit.ServiceWorkerController.getInstance().apply {
                serviceWorkerWebSettings.allowFileAccess = false
                serviceWorkerWebSettings.allowContentAccess = false
                setServiceWorkerClient(EditorWorker(this@LocalEditorActivity))
            }
            fun load() {
                if (!current() || web !== page) return
                if (privateOnly && !foreground) return disconnectPrivate(closeReason = EditorTelemetry.CloseReason.VISIBILITY_CHANGED)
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
                    if (privateOnly) renderPrivateHeader()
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
                            if (valid) load() else disconnectPrivate(
                                "项目目录或权限已变化，已取消打开。",
                                closeReason = EditorTelemetry.CloseReason.LOGIN_CHECK_FAILED,
                            )
                        }
                    }
                }
            }
        } catch (_: RuntimeException) { unavailable() }
    }

    private fun logoutFailure(): String? {
        val pending = lastLogout?.takeIf { it.confirmedAt < 0 } ?: return null
        return when (pending.failure(forward?.isActive == true)) {
            "port-released" -> "本机入口已失效。"
            "not-sent" -> "未检测到注销请求。"
            "response-unconfirmed" -> "未返回登录页。"
            else -> "登录页未显示密码框。"
        }
    }

    private fun signOutPage() {
        val endpoint = policy ?: return
        if (closed || stopping || paused || destination == null || !cookiesReady || !foreground || !windowUi.canSignOut) return
        operations.begin()
        val attempt = EditorLogout(SystemClock.elapsedRealtimeNanos())
        lastLogout = attempt
        windowUi = EditorWindowUi.SIGNING_OUT
        cookiesReady = false
        main.removeCallbacks(health)
        // Separate the authenticated HTTP logout from the workbench's unload
        // prompts. The fresh view shares the cookie jar but no editor history.
        disposeWeb()
        openEditor(endpoint, attempt)
        main.postDelayed({
            if (lastLogout === attempt && !closed && !stopping && policy === endpoint)
                logoutFailure()?.let {
                    disconnectPrivate(it, closeReason = EditorTelemetry.CloseReason.SIGN_OUT_TIMEOUT)
                }
        }, 30000)
    }

    private fun stopEditor() {
        val session = ownedSession as? UmlInstanceLauncher.Session ?: return
        val generation = editorGeneration ?: return
        if (closed || stopping || !foreground || paused || !cookiesReady || web == null) return
        val operation = operations.begin()
        recordFirstClose(EditorTelemetry.CloseReason.USER_STOP)
        windowUi = EditorWindowUi.RELEASING
        stopping = true
        cookiesReady = false
        main.removeCallbacks(health)
        disposeWeb()
        header.visibility = View.GONE
        guidance.visibility = View.VISIBLE
        summary.text = "正在停止 code-server…"
        explanation.text = "正在确认服务已停止、本机入口已收回。"
        work.execute {
            val stopped = try {
                session.editorService()?.stop(generation) == true && forward?.isActive != true
            } catch (_: Exception) { false }
            val revoked = cleanup() && pendingRevocation == null
            postResult(operation) {
                stopping = false
                when {
                    !revoked -> showResult("未能确认服务已完全停止。", false)
                    stopped -> showResult("code-server 已停止，本机入口已收回。", true, "Linux 实例继续运行。")
                    else -> showResult("本机入口已收回，服务是否停止尚未确认。", true, "请在「功能」页核对服务状态。")
                }
            }
        }
    }

    private fun disposeWeb() {
        recheck.cancel()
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
            if (recheck.pending != null) {
                disconnectPrivate(
                    "原窗口仍在复核。请重新确认项目。",
                    closeReason = EditorTelemetry.CloseReason.ON_NEW_INTENT,
                )
                return
            }
            pausePage()
            if (foreground) main.post(health)
        } else if (!closed && web == null && !stopping && retry.visibility == View.VISIBLE) {
            if (visibility.current != null) connect() else checkWhenVisible = true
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

    private fun checkPageDetailed(
        session: ExecutionSession, lease: ExecutionSession.ServiceForward, resuming: Boolean,
        samePage: () -> Boolean,
    ): PageCheckOutcome {
        var stage = "owner_entry"
        return try {
            if (session !== ownedSession || ExecutionSessionRegistry.get(id) !== session)
                return PageCheckOutcome(EditorCheck.OWNER_LOST, stage = stage)
            stage = "lease_entry"
            if (lease !== forward || !lease.isActive)
                return PageCheckOutcome(EditorCheck.FORWARD_LOST, stage = stage)
            if (session !is UmlInstanceLauncher.Session) {
                stage = "legacy_auth"
                if (!currentAuthentication()) return PageCheckOutcome(EditorCheck.REJECTED, stage = stage)
                stage = "http"
                val http = checkHttpDetailed()
                return PageCheckOutcome(http.check, http = http, stage = stage, errorClass = http.errorClass)
            }
            stage = "bridge_client"
            val client = session.bridgeClient() ?: return PageCheckOutcome(EditorCheck.OWNER_LOST, stage = stage)
            stage = "generation"
            val expected = editorGeneration ?: return PageCheckOutcome(EditorCheck.OWNER_LOST, stage = stage)
            stage = "editor_service"
            val service = session.editorService() ?: return PageCheckOutcome(EditorCheck.OWNER_LOST, stage = stage)
            stage = "binding_pre"
            if (!bindingCurrent(false)) return PageCheckOutcome(EditorCheck.OWNER_LOST, stage = stage)
            stage = "probe"
            var probeSummary: EditorTelemetry.ProbeSummary? = null
            val probe = service.check(client, expected) { probeSummary = it }
            val http = if (probe == EditorCheck.VERIFIED) {
                stage = "http"
                checkHttpDetailed {
                    samePage() && ownedSession === session && ExecutionSessionRegistry.get(id) === session &&
                        client.isControlAuthenticated && session.bridgeClient() === client &&
                        session.editorService() === service && editorGeneration == expected &&
                        forward === lease && lease.isActive && bindingCurrent(false)
                }
            } else null
            val result = http?.check ?: probe
            stage = "post_identity"
            val outcome = when {
                !client.isControlAuthenticated || session.bridgeClient() !== client ||
                    session.editorService() !== service || editorGeneration != expected ->
                    PageCheckOutcome(EditorCheck.OWNER_LOST, probe, probeSummary, http, stage)
                lease !== forward || !lease.isActive ->
                    PageCheckOutcome(EditorCheck.FORWARD_LOST, probe, probeSummary, http, "post_forward")
                else -> {
                    stage = "binding_post"
                    if (!bindingCurrent(resuming && result == EditorCheck.VERIFIED))
                        PageCheckOutcome(EditorCheck.OWNER_LOST, probe, probeSummary, http, stage)
                    else PageCheckOutcome(result, probe, probeSummary, http, "done", http?.errorClass ?: "none")
                }
            }
            outcome
        } catch (failure: Exception) {
            logEditor(EditorTelemetry.formatBindingError(stage, failure))
            PageCheckOutcome(EditorCheck.OWNER_LOST, stage = stage, errorClass = EditorTelemetry.safeClassName(failure))
        }
    }

    private fun healthy(current: (() -> Boolean)? = null) =
        checkHttpDetailed(current).check == EditorCheck.VERIFIED

    private fun checkHttpDetailed(current: (() -> Boolean)? = null): EditorTelemetry.HttpResult {
        val startMs = SystemClock.elapsedRealtime()
        var stage = EditorTelemetry.HttpStage.NONE
        var connected = false
        var lastStatus = -1
        return try {
            val endpoint = policy ?: return EditorTelemetry.HttpResult(
                EditorCheck.OWNER_LOST, stage, EditorTelemetry.HttpFailure.OWNER_LOST,
                lastStatus, SystemClock.elapsedRealtime() - startMs,
            )
            val origin = endpoint.origin().toString()
            fun elapsed() = SystemClock.elapsedRealtime() - startMs
            fun timeout(): Int {
                if (current == null) return 2000
                val remaining = EditorHeartbeat.BUDGET_MS - elapsed()
                if (remaining <= 0) throw java.net.SocketTimeoutException()
                return minOf(2000L, remaining).toInt()
            }
            fun <T> request(
                currentStage: EditorTelemetry.HttpStage,
                path: String,
                check: (HttpURLConnection) -> T,
            ): T {
                stage = currentStage
                connected = false
                lastStatus = -1
                val connection = URL(origin + path).openConnection(Proxy.NO_PROXY) as HttpURLConnection
                try {
                    connection.connectTimeout = timeout()
                    connection.readTimeout = timeout()
                    connection.instanceFollowRedirects = false
                    connection.useCaches = false
                    connection.setRequestProperty("Connection", "close")
                    if (path.isEmpty()) connection.setRequestProperty("Accept", "text/html")
                    connection.connect()
                    connected = true
                    lastStatus = connection.responseCode
                    return check(connection)
                } finally { connection.disconnect() }
            }
            val finalFailure = if (current == null) {
                if (ownedSession !is QemuInstanceLauncher.Session) EditorTelemetry.HttpFailure.OWNER_LOST
                else request(EditorTelemetry.HttpStage.HEALTHZ, "healthz") {
                    if (lastStatus == 200) EditorTelemetry.HttpFailure.OK else EditorTelemetry.HttpFailure.HTTP_STATUS
                }
            } else EditorHeartbeat.verify(
                current = { policy === endpoint && current() }, elapsed = ::elapsed,
                health = { refresh ->
                    val step = if (refresh) EditorTelemetry.HttpStage.HEARTBEAT_REFRESH else EditorTelemetry.HttpStage.HEALTHZ
                    request(step, "healthz") { connection ->
                        val body = if (lastStatus != 200) "" else connection.inputStream.bufferedReader().use { reader ->
                            val buffer = CharArray(EditorHeartbeat.LIMIT + 1)
                            var count = 0
                            while (count < buffer.size) {
                                timeout()
                                val n = reader.read(buffer, count, buffer.size - count)
                                if (n < 0) break
                                count += n
                            }
                            String(buffer, 0, count)
                        }
                        EditorHeartbeat.Response(lastStatus, body)
                    }
                },
                anonymousRoot = { request(EditorTelemetry.HttpStage.ROOT, "") { lastStatus } },
            )
            val check = if (finalFailure == EditorTelemetry.HttpFailure.OK) EditorCheck.VERIFIED else EditorCheck.HTTP_DENIED
            EditorTelemetry.HttpResult(check, stage, finalFailure, lastStatus, SystemClock.elapsedRealtime() - startMs)
        } catch (error: Exception) {
            val failure = if (current != null && SystemClock.elapsedRealtime() - startMs >= EditorHeartbeat.BUDGET_MS)
                EditorTelemetry.HttpFailure.BUDGET_EXHAUSTED else EditorTelemetry.classifyHttpException(error, connected)
            val check = if (failure == EditorTelemetry.HttpFailure.READ_TIMEOUT) EditorCheck.HTTP_TIMEOUT
                else EditorCheck.HTTP_DENIED
            EditorTelemetry.HttpResult(
                check, stage, failure, lastStatus,
                SystemClock.elapsedRealtime() - startMs, EditorTelemetry.safeClassName(error),
            )
        }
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
        var closeOk = true
        try { closeLan() } catch (_: Exception) { closeOk = false }
        try { forward?.close(); forward = null } catch (_: Exception) { closeOk = false }
        var guestRevoked = true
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
                if (!terminal) guestRevoked = false
            }
        } catch (_: Exception) { guestRevoked = false }
        policy = null
        if (guestRevoked) needsRevocation = false
        val hostStillUnconfirmed = hostRevocation.isStillUnconfirmed(ExecutionSessionRegistry.get(id))
        val revoked = closeOk && guestRevoked && !hostStillUnconfirmed
        if (revoked) {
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
    }

    override fun onResume() {
        super.onResume()
        visibility.resume()
        if (!closed && checkWhenVisible) {
            checkWhenVisible = false
            connect()
        }
        if (!closed && policy != null && cookiesReady) main.post(health)
    }

    override fun onPause() {
        visibility.pause()
        main.removeCallbacks(health)
        if (!closed && !stopping && requestedToken != null) {
            val recheckHint = "窗口已离开前台。请重新检查项目和服务。"
            when {
                // A fast connection failure may already have released the listener before onPause.
                // Keep its diagnostic, but require the same foreground recheck as an in-flight check.
                windowUi == EditorWindowUi.CHECK_FAILED -> explanation.text = recheckHint
                recheck.pending != null || offer != null || !cookiesReady ->
                    disconnectPrivate(
                        recheckHint,
                        closeReason = EditorTelemetry.CloseReason.ON_PAUSE,
                    )
                web != null && !paused -> pausePage()
            }
        }
        super.onPause()
    }

    override fun onStop() {
        foreground = false
        main.removeCallbacks(health)
        if (ownedSession is UmlInstanceLauncher.Session && !closed && !stopping) {
            if (isFinishing || isChangingConfigurations) retireEditor()
            else if (web == null || !cookiesReady || recheck.pending != null)
                disconnectPrivate(closeReason = EditorTelemetry.CloseReason.ON_STOP)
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
        web?.isEnabled = true
        web?.onResume()
        if (lastLogout?.confirmedAt != -1L) {
            web?.visibility = View.VISIBLE
            web?.requestFocus()
        }
        guidance.visibility = View.GONE
        header.visibility = View.VISIBLE
    }

    private fun disconnectPrivate(
        reason: String = "离开页面后已断开本机编辑器连接。请重新检查并登录。",
        closeReason: EditorTelemetry.CloseReason = EditorTelemetry.CloseReason.ON_STOP,
        failMask: Int = 0,
        check: EditorCheck? = null,
        detail: String = "none",
        recheckPending: Boolean = recheck.pending != null,
    ) {
        // A subsequent onPause/onStop must not overwrite the original failure or stop receipt.
        if (closed || stopping || !windowUi.canDisconnect) return
        val signingOut = windowUi == EditorWindowUi.SIGNING_OUT
        windowUi = EditorWindowUi.RELEASING
        recordFirstClose(closeReason, failMask, check, detail, recheckPending)
        val operation = operations.begin()
        pauseEpoch++
        offer = null
        startButton.visibility = View.GONE
        main.removeCallbacks(backgroundTimeout)
        main.removeCallbacks(health)
        cookiesReady = false
        disposeWeb()
        OeDialogHost.attach(this).dismiss()
        header.visibility = View.GONE
        guidance.visibility = View.VISIBLE
        summary.text = "正在断开编辑器连接…"
        explanation.text = "正在收回本机入口。"
        work.execute {
            val revoked = cleanup() && pendingRevocation == null
            postResult(operation) {
                if (signingOut) {
                    showResult("本窗注销未确认。$reason", revoked, "如需断开所有连接，请在「功能」页停止 code-server。")
                } else showResult(reason, revoked, "本机入口已关闭。")
            }
        }
    }

    private fun retireEditor() {
        if (!retired.compareAndSet(false, true)) return
        recordFirstClose(EditorTelemetry.CloseReason.RETIRE)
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
