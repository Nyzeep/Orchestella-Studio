package io.github.nyzeep.orchestella

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3BackButton
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Button
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3ButtonStyle
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Card
import io.github.nyzeep.orchestella.ui.oe3.components.oe3Color
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.oe3.tokens.LocalOe3PageTopPadding
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Shapes
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Spacing
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3TextRole
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Typography
import io.github.nyzeep.orchestella.ui.shell.OeScaffold
import io.github.nyzeep.orchestella.ui.shell.oeScrollOffsetPx
import io.github.nyzeep.orchestella.ui.shell.setOe3HostContent
import io.github.nyzeep.orchestella.ui.theme.ThemeApplier
import org.json.JSONObject
import java.util.concurrent.Executors

class GuestFeaturesActivity : AppCompatActivity() {

    private val worker = Executors.newSingleThreadExecutor()
    private val requestGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private val main = Handler(Looper.getMainLooper())
    private var id: String = ""
    private var token: String? = null
    private var visibleProfiles by mutableStateOf<Map<String, String>>(emptyMap())
    private var toolchainCommand by mutableStateOf(DEVTOOLCHAIN_COMMANDS.getValue("ubuntu"))
    private val statusMap = mutableStateMapOf<String, String>()
    private val recoveryRequiredMap = mutableStateMapOf<String, Boolean>()
    private var busy by mutableStateOf(false)
    private var capabilityVersion by mutableIntStateOf(0)
    private var active = false

    private val refresh = object : Runnable {
        override fun run() {
            if (!active || isFinishing) return
            if (!busy) request("STATUS", null)
            main.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeApplier.prepare(this)
        super.onCreate(savedInstanceState)

        if (!bindInstanceIntent(intent)) {
            finish()
            return
        }

        setOe3HostContent {
            val session = capabilityVersion.let { ExecutionSessionRegistry.get(id) }
            val desktopRunning = session != null
            val matrix = session?.capabilityMatrix()
            val supportsRfb = matrix?.supportsRfbDisplay() == true
            val desktopEnabled = DesktopEntryPolicy.effectiveCanLaunchDesktop(desktopRunning, supportsRfb)
            val isolatedUmlDesktop = isIsolatedUmlDesktop(matrix)
            val canEnableQaDesktop = !desktopEnabled && canOfferQaDesktopOptIn(session)
            val desktopDisabledReason = stringResource(
                if (isolatedUmlDesktop && !canEnableQaDesktop) R.string.guest_features_install_desktop_first
                else DesktopEntryPolicy.disabledReasonRes(desktopRunning),
            )

            GuestFeaturesScreen(
                toolchainCommand = toolchainCommand,
                profiles = visibleProfiles,
                statusMap = statusMap,
                recoveryRequiredMap = recoveryRequiredMap,
                busy = busy,
                desktopEnabled = desktopEnabled || canEnableQaDesktop,
                desktopActionLabel = stringResource(
                    if (canEnableQaDesktop) R.string.guest_features_enable_qa_desktop
                    else R.string.guest_features_open_desktop,
                ),
                desktopDisabledReason = desktopDisabledReason,
                onBack = ::finish,
                onInsertCommand = {
                    startActivity(
                        DualModeNavigation.createTerminalIntent(this, id, token)
                            .putExtra(TerminalActivity.EXTRA_COMMAND_DRAFT, toolchainCommand),
                    )
                    finish()
                },
                onCopyCommand = {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Orchestella 开发工具链", toolchainCommand))
                    Toast.makeText(this, "命令已复制", Toast.LENGTH_SHORT).show()
                },
                onAction = { action, profile -> request(action, profile) },
                onOpenDesktop = ::openDesktop,
                onOpenLocalEditor = {
                    startActivity(
                        Intent(this, LocalEditorActivity::class.java)
                            .putExtra("instanceId", id)
                            .putExtra("bridgeToken", token),
                    )
                },
                onReturnToTerminal = {
                    DualModeNavigation.navigateToTerminal(this, id, token)
                },
            )
        }
    }

    private fun isIsolatedUmlDesktop(matrix: FullLinuxContract.CapabilityMatrix?): Boolean =
        BuildConfig.IS_ISOLATED_QA_BUILD && BuildConfig.UML_BUNDLED_FULL_PROFILE &&
            matrix?.executionStrategy() == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL &&
            "desktop-labwc" in visibleProfiles

    private fun canOfferQaDesktopOptIn(session: ExecutionSession?): Boolean =
        session is UmlInstanceLauncher.Session && isIsolatedUmlDesktop(session.capabilityMatrix()) &&
            session.hasReadyDesktopTransport()

    private fun openDesktop() {
        val activeSession = ExecutionSessionRegistry.get(id)
        val supportsRfb = activeSession?.capabilityMatrix()?.supportsRfbDisplay() == true
        if (!DesktopEntryPolicy.effectiveCanLaunchDesktop(activeSession != null, supportsRfb) &&
            canOfferQaDesktopOptIn(activeSession)
        ) {
            DesktopEntryPolicy.setQaDesktopEntryEnabled(true)
            capabilityVersion++
        }
        if (activeSession != null && ExecutionSessionRegistry.get(id) === activeSession &&
            DesktopEntryPolicy.effectiveCanLaunchDesktop(true, activeSession.capabilityMatrix().supportsRfbDisplay())
        ) {
            startActivity(DesktopLaunchIntent.create(this, id, token, false))
        }
    }

    private fun isHostOffline(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return true
            val caps = cm.getNetworkCapabilities(network) ?: return true
            !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            false
        }
    }

    private fun request(action: String, selected: String?) {
        if (busy || worker.isShutdown) return
        val generation = requestGeneration.get()
        val requestedId = id
        val requestedSession = ExecutionSessionRegistry.get(requestedId)
        val allowedProfiles = statusMap.keys.toSet()
        if (selected != null && selected !in allowedProfiles) return
        val targets = if (selected == null) allowedProfiles.toList() else listOf(selected)
        busy = true
        worker.execute {
            val result = mutableMapOf<String, String>()
            val recoveryUpdates = mutableMapOf<String, Boolean>()
            var desktopReadyUpdate: Boolean? = null
            val offline = isHostOffline()
            try {
                val client = requestedSession?.bridgeClient()
                    ?: throw IllegalStateException("实例未运行，请先返回终端启动实例")
                if (!client.isReady) throw IllegalStateException("控制连接尚未认证，请在终端等待启动完成")
                targets.forEach { profile ->
                    if (isDestroyed ||
                        requestGeneration.get() != generation ||
                        ExecutionSessionRegistry.get(requestedId) !== requestedSession ||
                        !client.isReady
                    ) {
                        throw IllegalStateException("会话已变更，请返回终端重新连接")
                    }
                    val response = client.feature(action, profile)
                    if (!response.accepted()) {
                        result[profile] = GuestFeatureSessionPolicy.formatBridgeRejection(
                            response.responseKind(),
                            offline,
                        )
                        recoveryUpdates[profile] = false
                        if (profile == "desktop-labwc") {
                            desktopReadyUpdate = false
                        }
                    } else {
                        val state = JSONObject(response.payload() ?: "{}")
                        val (formatted, needsRecovery) = GuestFeaturesRecoveryPolicy.formatStatus(state)
                        result[profile] = formatted
                        recoveryUpdates[profile] = needsRecovery
                        if (profile == "desktop-labwc") {
                            desktopReadyUpdate = GuestFeatureSessionPolicy.isDesktopFeatureReadyState(
                                state.optString("state"),
                            )
                        }
                    }
                }
            } catch (failure: Exception) {
                val offlineHint = if (offline && action == "INSTALL") "（宿主网络离线）" else ""
                targets.forEach {
                    result[it] = (failure.message ?: "连接失败") + offlineHint
                    recoveryUpdates[it] = false
                }
                if ("desktop-labwc" in targets) {
                    desktopReadyUpdate = false
                }
            }
            main.post {
                if (!isDestroyed && requestGeneration.get() == generation) {
                    if (ExecutionSessionRegistry.get(requestedId) === requestedSession) {
                        result.forEach { (profile, text) -> statusMap[profile] = text }
                        recoveryUpdates.forEach { (profile, needsRecovery) ->
                            recoveryRequiredMap[profile] = needsRecovery
                        }
                        desktopReadyUpdate?.let { ready ->
                            requestedSession?.markDesktopFeatureReady(ready)
                            capabilityVersion++
                        }
                    }
                    busy = false
                }
            }
        }
    }

    private fun bindInstanceIntent(targetIntent: Intent): Boolean {
        val nextId = targetIntent.getStringExtra("instanceId") ?: return false
        id = nextId
        token = targetIntent.getStringExtra("bridgeToken")
        requestGeneration.incrementAndGet()
        busy = false

        val loadedInstance = try {
            io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle.FileStore(
                filesDir.toPath().resolve("instances"),
            ).load(nextId)
        } catch (_: Exception) {
            null
        }
        val distro = loadedInstance?.distro()?.id() ?: "unknown"
        val strategy = loadedInstance?.executionIdentity()?.strategy()?.strategy()
        val allowedProfileIds = GuestFeatureSessionPolicy.supportedProfilesFor(
            strategy = strategy,
            distroId = distro,
            kernelProfile = loadedInstance?.kernelProfile(),
            isolatedQaFullProfileEnabled = BuildConfig.IS_ISOLATED_QA_BUILD && BuildConfig.UML_BUNDLED_FULL_PROFILE,
            publicFullProfileEnabled = BuildConfig.UML_BUNDLED_FULL_PROFILE,
        ).toSet()

        val filtered = ALL_PROFILES.filterKeys { profile -> profile in allowedProfileIds }
        visibleProfiles = filtered
        toolchainCommand = DEVTOOLCHAIN_COMMANDS[distro] ?: DEVTOOLCHAIN_COMMANDS.getValue("ubuntu")
        statusMap.clear()
        recoveryRequiredMap.clear()
        filtered.keys.forEach { profile ->
            statusMap[profile] = "尚未查询 guest 状态"
            recoveryRequiredMap[profile] = false
        }
        return true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!bindInstanceIntent(intent)) {
            finish()
            return
        }
        if (active) {
            main.removeCallbacks(refresh)
            main.post(refresh)
        }
    }

    override fun onResume() {
        super.onResume()
        active = true
        main.post(refresh)
    }

    override fun onPause() {
        requestGeneration.incrementAndGet()
        active = false
        busy = false
        main.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onDestroy() {
        requestGeneration.incrementAndGet()
        active = false
        busy = false
        main.removeCallbacksAndMessages(null)
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val POLL_INTERVAL_MS = 2500L
        private val ALL_PROFILES = linkedMapOf(
            "desktop-labwc" to "labwc 轻量 Wayland 桌面 · Debian 13 / Ubuntu 24.04",
            "podman" to "Rootless Podman · 普通用户容器",
            "code-server" to "code-server · 本机开发服务",
            "docker-cli" to "Docker CLI · 仅客户端（未验证 daemon）",
            "docker-engine" to "Docker Engine · systemd 守护进程与容器闭环",
        )
        private val DEVTOOLCHAIN_COMMANDS = mapOf(
            "ubuntu" to "apt-get update && apt-get install -y --no-install-recommends build-essential python3 python3-venv vim",
            "debian" to "apt-get update && apt-get install -y --no-install-recommends build-essential python3 python3-venv vim",
            "alpine" to "apk add --no-cache build-base python3 py3-pip vim",
            "fedora" to "dnf install -y gcc gcc-c++ make python3 python3-pip vim-enhanced",
            "almalinux" to "dnf install -y gcc gcc-c++ make python3 python3-pip vim-enhanced",
            "rocky" to "dnf install -y gcc gcc-c++ make python3 python3-pip vim-enhanced",
            "arch" to "pacman -Sy --needed --noconfirm base-devel python python-pip vim",
            "opensuse" to "zypper --non-interactive install -y gcc gcc-c++ make python3 python3-pip vim",
        )
    }
}

internal object GuestFeaturesRecoveryPolicy {
    private val IDENTITY_REASONS = setOf(
        "ordinary-user-action-required",
        "ordinary-user-missing",
        "unsafe-instance-identity",
        "unsafe-ordinary-user",
        "profile-identity-action-required",
    )
    private val RECOVERY_REASONS = setOf("interrupted", "busy")

    fun needsRecovery(state: String, phase: String, reason: String): Boolean =
        state == "failed" || phase == "recovery-required" || reason in RECOVERY_REASONS

    fun installButtonLabel(needsRecovery: Boolean): String =
        if (needsRecovery) "清理并重试安装" else "安装/重试"

    fun formatStatus(
        state: String,
        phase: String,
        reason: String,
        versionsLine: String? = null,
        desktopProfile: Boolean = false,
    ): Pair<String, Boolean> {
        val identityHint = if (reason in IDENTITY_REASONS) {
            "\n需要操作：请使用创建时配置的普通 Linux 用户。旧 root 实例可返回终端配置普通用户并显式设置身份；不会使用 root 替代或重置密码。"
        } else {
            ""
        }
        val recovery = needsRecovery(state, phase, reason)
        val recoveryHint = if (recovery) {
            "\n提示：检测到未完成或陈旧安装锁，点击「清理并重试安装」将自动清理并恢复。"
        } else {
            ""
        }
        // W02·04: the card renders the exact guest package versions reported by the
        // feature session (persisted by profilectl on install/start verification).
        val versionSuffix = if (versionsLine.isNullOrBlank()) "" else "\n版本：$versionsLine"
        val stateLabel = if (desktopProfile) {
            when (state) {
                "planned" -> "等待安装"
                "installing" -> "正在安装桌面组件"
                "installed" -> if (phase == "stopped") "桌面已停止，可重新启动" else "桌面已安装，请先启动"
                "starting" -> if (phase == "stop") "正在停止桌面" else "正在启动桌面"
                "awaiting-frame" -> "等待手机显示首帧"
                "ready" -> "首帧已确认"
                "failed" -> "桌面任务失败"
                "cancelled" -> if (phase == "cancelling") "正在取消任务" else "任务已取消"
                else -> state
            }
        } else state
        val phaseLabel = if (desktopProfile) {
            when (phase) {
                "waiting-for-base" -> "等待基础 Linux 环境就绪"
                "package-index" -> "正在同步签名软件源"
                "packages" -> "下载并安装软件包"
                "guest-capture" -> "检查桌面捕获"
                "stop" -> "停止桌面服务"
                "stopped" -> "桌面服务已停止"
                "host-frame-confirmation" -> "等待主机确认首帧"
                "recovery-required" -> "需要重试安装"
                else -> phase
            }
        } else phase
        val text = "状态：$stateLabel\n阶段：$phaseLabel\n原因：$reason" + versionSuffix + identityHint + recoveryHint
        return text to recovery
    }

    fun formatStatus(stateJson: JSONObject): Pair<String, Boolean> {
        val state = stateJson.optString("state", "unknown")
        val phase = stateJson.optString("phase", stateJson.optString("stage", "未提供"))
        val reason = stateJson.optString("reason", "未提供")
        return formatStatus(state, phase, reason, versionsLine(stateJson), stateJson.optString("profile") == "desktop-labwc")
    }

    /** Deterministic "pkg version" list from the feature status payload; absent on old disks. */
    private fun versionsLine(stateJson: JSONObject): String? {
        val versions = stateJson.optJSONObject("versions") ?: return null
        val rendered = versions.keys().asSequence()
            .filter { versions.optString(it).isNotEmpty() }
            .sorted()
            .joinToString(" · ") { key -> "$key ${versions.optString(key)}" }
        return rendered.ifEmpty { null }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GuestFeaturesScreen(
    toolchainCommand: String,
    profiles: Map<String, String>,
    statusMap: Map<String, String>,
    recoveryRequiredMap: Map<String, Boolean> = emptyMap(),
    busy: Boolean,
    desktopEnabled: Boolean,
    desktopActionLabel: String,
    desktopDisabledReason: String,
    onBack: () -> Unit,
    onInsertCommand: () -> Unit,
    onCopyCommand: () -> Unit,
    onAction: (String, String) -> Unit,
    onOpenDesktop: () -> Unit,
    onOpenLocalEditor: () -> Unit,
    onReturnToTerminal: () -> Unit,
) {
    val colors = Oe3ThemeValues.colors
    val scrollState = rememberScrollState()
    val backDescription = stringResource(R.string.wizard_back_desc)
    OeScaffold(
        title = "桌面与开发工具",
        leading = {
            Oe3BackButton(
                onBack = onBack,
                contentDescription = backDescription,
            )
        },
        scrollOffsetPx = { scrollState.oeScrollOffsetPx() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(
                    start = Oe3Spacing.pageInset,
                    end = Oe3Spacing.pageInset,
                    top = LocalOe3PageTopPadding.current + Oe3Spacing.sm,
                    bottom = Oe3Spacing.xxl,
                ),
            verticalArrangement = Arrangement.spacedBy(Oe3Spacing.md),
        ) {
            Text(
                text = stringResource(
                    if ("desktop-labwc" in profiles) R.string.guest_features_desktop_intro
                    else R.string.guest_features_intro,
                ),
                style = Oe3Typography.style(Oe3TextRole.Body),
                color = colors.onSurfaceVariant.oe3Color(),
            )

            Oe3Card {
                Text(
                    text = "开发者工具链（基础镜像未预装）",
                    style = Oe3Typography.style(Oe3TextRole.Section),
                    color = colors.onSurface.oe3Color(),
                )
                Text(
                    text = "基础环境只装终端、网络与 SSH 工具，gcc / make / python3 / vim 需要一次性安装。按当前镜像速度大约 10-20 分钟，装完即可在实例内直接编译。",
                    style = Oe3Typography.style(Oe3TextRole.Body),
                    color = colors.onSurfaceVariant.oe3Color(),
                    modifier = Modifier.padding(top = Oe3Spacing.xs),
                )
                Text(
                    text = toolchainCommand,
                    style = Oe3Typography.style(Oe3TextRole.Mono),
                    color = colors.onSurface.oe3Color(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = Oe3Spacing.sm)
                        .clip(RoundedCornerShape(Oe3Shapes.md))
                        .background(colors.surfaceHigh.oe3Color())
                        .padding(Oe3Spacing.sm),
                )
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = Oe3Spacing.sm),
                    horizontalArrangement = Arrangement.spacedBy(Oe3Spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(Oe3Spacing.xs),
                ) {
                    Oe3Button(
                        text = "在终端填入命令",
                        onClick = onInsertCommand,
                        style = Oe3ButtonStyle.Tonal,
                    )
                    Oe3Button(
                        text = "复制命令",
                        onClick = onCopyCommand,
                        style = Oe3ButtonStyle.Tonal,
                    )
                }
            }

            profiles.forEach { (profile, title) ->
                Oe3Card {
                    Text(
                        text = title,
                        style = Oe3Typography.style(Oe3TextRole.Section),
                        color = colors.onSurface.oe3Color(),
                    )
                    Text(
                        text = statusMap[profile] ?: "尚未查询 guest 状态",
                        style = Oe3Typography.style(Oe3TextRole.Meta),
                        color = colors.onSurfaceVariant.oe3Color(),
                        modifier = Modifier.padding(top = Oe3Spacing.xs),
                    )
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = Oe3Spacing.sm),
                        horizontalArrangement = Arrangement.spacedBy(Oe3Spacing.xs),
                        verticalArrangement = Arrangement.spacedBy(Oe3Spacing.xs),
                    ) {
                        listOf(
                            "INSTALL" to GuestFeaturesRecoveryPolicy.installButtonLabel(
                                recoveryRequiredMap[profile] == true,
                            ),
                            "START" to "启动",
                            "STOP" to "停止",
                            "CANCEL" to "取消任务",
                        ).forEach { (action, label) ->
                            Oe3Button(
                                text = label,
                                onClick = { onAction(action, profile) },
                                enabled = !busy,
                                style = Oe3ButtonStyle.Tonal,
                            )
                        }
                    }
                    if (profile == "desktop-labwc") {
                        Column(
                            modifier = Modifier.padding(top = Oe3Spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(Oe3Spacing.xs),
                        ) {
                            Oe3Button(
                                text = desktopActionLabel,
                                onClick = onOpenDesktop,
                                enabled = desktopEnabled,
                                style = Oe3ButtonStyle.Pill,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            if (!desktopEnabled) {
                                Text(
                                    text = desktopDisabledReason,
                                    style = Oe3Typography.style(Oe3TextRole.Caption),
                                    color = colors.onSurfaceVariant.oe3Color(),
                                )
                            }
                        }
                    }
                    if (profile == "code-server") {
                        Column(
                            modifier = Modifier.padding(top = Oe3Spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(Oe3Spacing.xs),
                        ) {
                            Text(
                                text = "认证密码在 guest 普通用户的私有配置中。请在终端查看后输入登录页；密码不进入访问地址或状态记录。",
                                style = Oe3Typography.style(Oe3TextRole.Caption),
                                color = colors.onSurfaceVariant.oe3Color(),
                            )
                            Oe3Button(
                                text = "在手机打开本地编辑器",
                                onClick = onOpenLocalEditor,
                                style = Oe3ButtonStyle.Tonal,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            Oe3Button(
                text = "返回终端",
                onClick = onReturnToTerminal,
                style = Oe3ButtonStyle.Tonal,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
