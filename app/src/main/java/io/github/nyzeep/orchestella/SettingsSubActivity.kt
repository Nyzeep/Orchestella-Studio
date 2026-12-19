package io.github.nyzeep.orchestella

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.ui.motion.OrchestellaMotion
import java.io.File
import java.time.Clock
import io.github.nyzeep.orchestella.ui.screens.config.ConfigPreferences
import io.github.nyzeep.orchestella.ui.screens.config.ConfigSections
import io.github.nyzeep.orchestella.ui.screens.config.DefaultMirror
import io.github.nyzeep.orchestella.ui.screens.config.SectionMotion
import io.github.nyzeep.orchestella.ui.screens.config.SharedPreferencesConfigStore
import io.github.nyzeep.orchestella.ui.theme.ThemeApplier
import io.github.nyzeep.orchestella.runtime.capability.AvfCapabilityEvaluator

/**
 * Generic Settings sub-page (T3 settings IA redesign, ADR-0006 follow-up).
 *
 * <p>UI-15 deleted the legacy settings home page; the Compose shell is now the
 * only config directory, and each section's content still lives in one instance
 * of this activity. There is no
 * Fragment: the section layout chosen by [EXTRA_SECTION] is inflated into the
 * shared [R.id.settings_sub_container] and wired here, one binder per section.
 *
 * <p>Theme integration follows the [AboutActivity] paradigm
 * ([ThemeApplier.prepare] before super.onCreate, [ThemeApplier.bind] after the
 * section is wired) so the custom wallpaper, corner radius and surface opacity
 * stay alive on sub-pages. Preference keys are untouched — only UI and
 * listeners moved here from the deleted settings home page.
 *
 * <p>Level-1 → level-2 transition: a scale+alpha approximation of a container
 * transform played on the section container (alpha/scale only, no layout
 * height animation), [OrchestellaMotion.DURATION_CONTAINER_TRANSFORM_MS] on
 * standard devices, the medium3 (350 ms) tier on low-RAM devices.
 */
class SettingsSubActivity : AppCompatActivity() {

    companion object {
        /** Intent extra selecting the section layout bound by this activity. */
        const val EXTRA_SECTION = "extra_settings_section"

        /** 「镜像源与加速」：软件源策略 Spinner + 测速优选 + Docker 加速源。 */
        const val SECTION_MIRROR = ConfigSections.MIRROR

        /** 「关于与合规」：版本 + 商标与合规声明（折叠块）。 */
        const val SECTION_ABOUT = ConfigSections.ABOUT

        /** 「高级」：pVM 编译加速（加速与性能）+ 启动阶段诊断（合并节）。 */
        const val SECTION_ADVANCED = ConfigSections.ADVANCED

        /** 「引擎与授权」：AVF 预检、QEMU 回退与 UML 门控摘要。 */
        const val SECTION_SYSTEM = ConfigSections.SYSTEM

        /** Container-transform approximation: entry scale (and alpha 0→1). */
        private const val TRANSFORM_START_SCALE = 0.96f

        /** Low-RAM tier duration (350ms, between short4 and medium1). */
        private const val TRANSFORM_LOW_TIER_MS = 350L

        /** Fade-only tier for the user's 「精简」 choice. */
        private const val TRANSFORM_REDUCED_MS = 120L

        fun intent(context: Context, section: String): Intent =
            Intent(context, SettingsSubActivity::class.java).putExtra(EXTRA_SECTION, section)

        internal fun resolveFallbackEngineNote(isIsolatedQaUmlFullProfile: Boolean): String =
            if (isIsolatedQaUmlFullProfile) {
                "当前默认使用 UML 独立内核（可切换至 QEMU 兼容回退）"
            } else {
                "当前使用 QEMU"
            }

        internal fun resolveLaunchPathLine(isIsolatedQaUmlFullProfile: Boolean): String =
            if (isIsolatedQaUmlFullProfile) {
                "默认运行路径：UML 独立内核（完整档 SMP）；支持切换至 QEMU 兼容回退"
            } else {
                "启动路径：QEMU"
            }
    }

    private lateinit var settingsManager: SettingsManager
    private lateinit var configPreferences: ConfigPreferences

    /** Engine/authorization page views (bound only for [SECTION_SYSTEM]). */
    private lateinit var txtAvfBadge: TextView
    private lateinit var txtAvfDetails: TextView

    /** Mirror speed-test probe runs off the main thread; shutdown in onDestroy. */
    private val backgroundExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeApplier.prepare(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings_sub)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        val rootCoordinator = findViewById<View>(R.id.settings_sub_root_coordinator)
        ViewCompat.setOnApplyWindowInsetsListener(rootCoordinator) { v, insets ->
            val statusBarInsets = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            val navBarInsets = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(
                statusBarInsets.left,
                statusBarInsets.top,
                statusBarInsets.right,
                navBarInsets.bottom
            )
            insets
        }

        val toolbar = findViewById<MaterialToolbar>(R.id.settings_sub_toolbar)
        toolbar.setNavigationOnClickListener { finish() }
        toolbar.navigationContentDescription = "返回"

        settingsManager = SettingsManager(this)
        configPreferences = ConfigPreferences(SharedPreferencesConfigStore(this))

        val container = findViewById<LinearLayout>(R.id.settings_sub_container)
        when (intent?.getStringExtra(EXTRA_SECTION)) {
            SECTION_MIRROR -> bindMirror(container)
            SECTION_ABOUT -> bindAbout(container)
            SECTION_ADVANCED -> bindAdvanced(container)
            SECTION_SYSTEM -> bindSystem(container)
            // Sections land here as their migration commits land; anything
            // unknown must not linger as an empty shell.
            else -> {
                finish()
                return
            }
        }

        ThemeApplier.bind(this)
        playContainerTransformEntrance()
    }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        // 视图状态恢复后再绑定终端与响铃开关，以当前偏好为准。
        if (currentSection == SECTION_ADVANCED) {
            setupTerminalSection()
            setupTerminalBellSection()
            setupDesktopClipboardSection()
        }
    }

    override fun onResume() {
        super.onResume()
        when (currentSection) {
            // Status mirrors the launch-time decision; re-probe on return so the
            // verdict never goes stale while the page is backgrounded.
            SECTION_ADVANCED -> setupAcceleratorSection()
            SECTION_SYSTEM -> {
                setupSystemSection()
                refreshServerBaseSection()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        backgroundExecutor.shutdown()
    }

    /** Section currently bound (null before onCreate dispatch completes). */
    private var currentSection: String? = null

    private fun toolbarTitle(resId: Int) {
        findViewById<MaterialToolbar>(R.id.settings_sub_toolbar).setTitle(resId)
    }

    /**
     * Level-1 → level-2 transition: scale+alpha container-transform
     * approximation on the section container, pivoting at the top edge so the
     * page reads as growing out of the tapped directory row. Alpha/scale only
     * (no layout-height animation); ViewPropertyAnimator durations honour the
     * system animator scale, so reduced-motion setups collapse to instant.
     */
    private fun playContainerTransformEntrance() {
        val container = findViewById<View>(R.id.settings_sub_container) ?: return
        val lowRamDevice = (getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
            ?.isLowRamDevice == true

        // The user's motion choice is a second signal on top of the system
        // animator scale: standard keeps the container transform, reduced keeps
        // only the fade, off snaps. ValueAnimator still collapses every tier to
        // 0 ms when the system "remove animations" setting is active.
        when (configPreferences.sectionMotion()) {
            SectionMotion.Standard -> {
                container.pivotY = 0f
                container.scaleX = TRANSFORM_START_SCALE
                container.scaleY = TRANSFORM_START_SCALE
                container.alpha = 0f
                container.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(
                        if (lowRamDevice) TRANSFORM_LOW_TIER_MS
                        else OrchestellaMotion.DURATION_CONTAINER_TRANSFORM_MS.toLong()
                    )
                    .setInterpolator(PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f))
                    .setListener(null)
                    .start()
            }

            SectionMotion.Reduced -> {
                container.pivotY = 0f
                container.scaleX = 1f
                container.scaleY = 1f
                container.alpha = 0f
                container.animate()
                    .alpha(1f)
                    .setDuration(TRANSFORM_REDUCED_MS)
                    .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
                    .setListener(null)
                    .start()
            }

            SectionMotion.Off -> {
                container.scaleX = 1f
                container.scaleY = 1f
                container.alpha = 1f
            }
        }
    }
    // =====================================================================
    // 镜像源与加速（旧一级页「镜像源与容器加速管理」卡迁入；偏好与探测
    // 行为不变，测速完成后的分节 stagger 重放落在子页容器上）
    // =====================================================================

    private fun bindMirror(container: LinearLayout) {
        currentSection = SECTION_MIRROR
        toolbarTitle(R.string.settings_section_mirror_title)
        layoutInflater.inflate(R.layout.layout_settings_section_mirror, container, true)
        setupMirrorSection()
    }

    private fun setupMirrorSection() {
        val spinnerMirrorSource = findViewById<android.widget.Spinner>(R.id.spinner_settings_mirror_source)
        val btnSpeedTest = findViewById<MaterialButton>(R.id.btn_settings_speed_test)
        val btnResetMirror = findViewById<MaterialButton>(R.id.btn_settings_reset_mirror)
        val txtSpeedTestResults = findViewById<TextView>(R.id.txt_settings_speed_test_results)

        ThemeApplier.setRole(btnSpeedTest, ThemeApplier.Role.PRIMARY_ACTION)
        ThemeApplier.setRole(btnResetMirror, ThemeApplier.Role.SECONDARY_ACTION)

        val sources = DistroMirrorProvisioner.MirrorSource.values()
        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            sources.map { it.displayName() }
        )
        spinnerMirrorSource.adapter = adapter
        // Persisted default (UI3-04): the selected policy survives reopening the
        // page instead of resetting to MULTI_TIER every time. Unknown values fall
        // back to MULTI_TIER through ConfigPreferences.
        val savedMirror = configPreferences.defaultMirror()
        spinnerMirrorSource.setSelection(
            sources.indexOfFirst { it.name == savedMirror.key }.coerceAtLeast(0)
        )
        spinnerMirrorSource.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long,
            ) {
                val picked = DefaultMirror.fromKey(sources[position].name)
                configPreferences.setDefaultMirror(picked)
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }

        btnSpeedTest.setOnClickListener {
            runMirrorSpeedTest(btnSpeedTest, spinnerMirrorSource, txtSpeedTestResults)
        }

        btnResetMirror.setOnClickListener {
            configPreferences.setDefaultMirror(DefaultMirror.MultiTier)
            spinnerMirrorSource.setSelection(0)
            txtSpeedTestResults.text = "已恢复为默认多层级回退配置 (国内云源 -> 教育网 -> 官方源)"
            Toast.makeText(this, "已恢复默认镜像源策略", Toast.LENGTH_SHORT).show()
        }
    }

    private fun runMirrorSpeedTest(
        btnSpeedTest: MaterialButton,
        spinnerMirrorSource: android.widget.Spinner,
        txtSpeedTestResults: TextView,
    ) {
        btnSpeedTest.isEnabled = false
        txtSpeedTestResults.text = "正在并发测速探测各镜像节点 (阿里云 / 清华 / USTC / 华为 / 腾讯 / 官方)..."

        backgroundExecutor.execute {
            val candidates = MirrorSpeedTester.defaultSystemCandidates()
            val results = MirrorSpeedTester.probeAll(candidates, 3000)

            runOnUiThread {
                btnSpeedTest.isEnabled = true
                val sb = StringBuilder()
                sb.append("实时测速结果 (响应时间从快到慢)：\n")
                for (r in results) {
                    val statusText = if (r.isSuccess) "${r.latencyMs()} ms ✓" else "连接超时 ✕"
                    sb.append("• ").append(r.candidate().name()).append("：").append(statusText).append("\n")
                }

                val fastest = MirrorSpeedTester.selectFastest(results, candidates.first())
                sb.append("\n建议优选：").append(fastest.name())
                txtSpeedTestResults.text = sb.toString().trim()

                // If fastest matches Aliyun or TUNA, update spinner accordingly
                val sources = DistroMirrorProvisioner.MirrorSource.values()
                if (fastest.name().contains("阿里")) {
                    val idx = sources.indexOf(DistroMirrorProvisioner.MirrorSource.ALIYUN)
                    if (idx >= 0) spinnerMirrorSource.setSelection(idx)
                } else if (fastest.name().contains("清华")) {
                    val idx = sources.indexOf(DistroMirrorProvisioner.MirrorSource.TUNA)
                    if (idx >= 0) spinnerMirrorSource.setSelection(idx)
                } else if (fastest.name().contains("中科大")) {
                    val idx = sources.indexOf(DistroMirrorProvisioner.MirrorSource.USTC)
                    if (idx >= 0) spinnerMirrorSource.setSelection(idx)
                }

                Toast.makeText(this@SettingsSubActivity, "测速完成，推荐节点：${fastest.name()}", Toast.LENGTH_SHORT).show()

                // T2 (2026-11-08) Lane motion consumption: a finished speed test is
                // the page's explicit data-refresh moment, so replay the section
                // stagger on the sub-page container. First-open motion is owned by
                // the container-transform entrance, so the two never double up.
                findViewById<ViewGroup?>(R.id.settings_sub_container)?.let {
                    OrchestellaMotion.playSectionStagger(it)
                }
            }
        }
    }

    // =====================================================================
    // 关于与合规（旧一级页「关于与官方商标声明」卡迁入；商标长文折叠为
    // 「商标与合规声明」expandSection 折叠块，默认收起）
    // =====================================================================

    private fun bindAbout(container: LinearLayout) {
        currentSection = SECTION_ABOUT
        toolbarTitle(R.string.settings_section_about_title)
        layoutInflater.inflate(R.layout.layout_settings_section_about, container, true)
        findViewById<TextView>(R.id.txt_settings_version)?.text = "版本：v${BuildConfig.VERSION_NAME}"
        setupTrademarkDisclosureSection()
    }

    /**
     * The trademark wall becomes a toggleable section via
     * [OrchestellaMotion.expandSection]/[collapseSection] — the same
     * vocabulary as the launch-fallback block on the settings home page.
     * Default state is collapsed (reference material, not a decision);
     * a generation counter stops a stale collapse-end action from GONE-ing
     * a section that was re-expanded meanwhile.
     */
    private fun setupTrademarkDisclosureSection() {
        val header = findViewById<View?>(R.id.layout_settings_trademark_header) ?: return
        val content = findViewById<View?>(R.id.layout_settings_trademark_content) ?: return
        val indicator = findViewById<TextView?>(R.id.txt_settings_trademark_indicator)
        var expanded = false
        var toggleGeneration = 0
        fun repaintIndicator() {
            indicator?.text = if (expanded) "▾" else "▸"
            ViewCompat.setStateDescription(
                header,
                getString(if (expanded) R.string.a11y_state_expanded else R.string.a11y_state_collapsed),
            )
        }
        repaintIndicator()
        header.setOnClickListener {
            toggleGeneration++
            val generation = toggleGeneration
            expanded = !expanded
            if (expanded) {
                OrchestellaMotion.expandSection(content)
            } else {
                OrchestellaMotion.collapseSection(content) {
                    if (generation == toggleGeneration) content.visibility = View.GONE
                }
            }
            repaintIndicator()
        }
    }

    // =====================================================================
    // 引擎与授权（UI3-04）：原 SettingsActivity 一级页的 AVF 摘要卡与
    // 「启动验证与回退」折叠块整体迁入；探测逻辑与阈值不变，徽章与详情
    // id 保持，旧入口删除后配置页仍能两级内到达。
    // =====================================================================

    private var serverBaseBatteryStatus: TextView? = null
    private var serverBaseLeaseStatus: TextView? = null
    private var serverBaseBootSwitch: MaterialSwitch? = null
    private var serverBaseInstancesHost: LinearLayout? = null

    private fun bindSystem(container: LinearLayout) {
        currentSection = SECTION_SYSTEM
        toolbarTitle(R.string.config_system_section_title)
        layoutInflater.inflate(R.layout.layout_settings_section_system, container, true)
        txtAvfBadge = findViewById(R.id.txt_settings_avf_badge)
        txtAvfDetails = findViewById(R.id.txt_settings_avf_details)
        findViewById<MaterialButton>(R.id.btn_settings_shizuku).setOnClickListener {
            ShizukuClientDialog().show(supportFragmentManager, "shizuku-client")
        }
        setupSystemSection()
        setupFallbackExplanationSection()
        setupServerBaseSection(container)
        refreshServerBaseSection()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun setupServerBaseSection(container: LinearLayout) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_oe_card_surface)
            val pad = dp(16)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(12)
            }
        }
        val primaryColor = MaterialColors.getColor(
            this, com.google.android.material.R.attr.colorOnSurface, Color.WHITE,
        )
        val secondaryColor = MaterialColors.getColor(
            this, com.google.android.material.R.attr.colorOnSurfaceVariant, Color.LTGRAY,
        )
        val header = TextView(this).apply {
            text = "服务器底座与后台保活"
            textSize = 16f
            setTextColor(primaryColor)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val batteryStatus = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(8), 0, dp(8))
        }
        val batteryBtn = MaterialButton(this).apply {
            text = "打开系统电池优化设置"
            setOnClickListener {
                try {
                    startActivity(BatteryOptimizationHelper.buildExemptionSettingsIntent(this@SettingsSubActivity))
                } catch (_: RuntimeException) {
                    Toast.makeText(this@SettingsSubActivity, "无法打开系统电池优化设置", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val leaseStatus = TextView(this).apply {
            textSize = 13f
            setTextColor(secondaryColor)
            setPadding(0, dp(10), 0, dp(8))
        }
        val bootSwitch = MaterialSwitch(this).apply {
            text = "允许开机自启服务器实例"
            setTextColor(primaryColor)
        }
        val instancesHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        card.addView(header)
        card.addView(batteryStatus)
        card.addView(batteryBtn)
        card.addView(leaseStatus)
        card.addView(bootSwitch)
        card.addView(instancesHost)
        container.addView(card)

        serverBaseBatteryStatus = batteryStatus
        serverBaseLeaseStatus = leaseStatus
        serverBaseBootSwitch = bootSwitch
        serverBaseInstancesHost = instancesHost
    }

    private fun refreshServerBaseSection() {
        val batteryStatus = serverBaseBatteryStatus ?: return
        val leaseStatus = serverBaseLeaseStatus ?: return
        val bootSwitch = serverBaseBootSwitch ?: return
        val instancesHost = serverBaseInstancesHost ?: return

        val exempt = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(this)
        batteryStatus.text = if (exempt) {
            "电池优化豁免：已豁免（后台服务不易被系统休眠）"
        } else {
            "电池优化豁免：未豁免（长期运行 SSH / 转发建议豁免电池优化）"
        }
        batteryStatus.setTextColor(getColor(if (exempt) R.color.zone_green else R.color.zone_yellow))

        val snapshot = OrchestellaForegroundService.leaseSnapshot()
        val leaseSummary = snapshot.activeLeaseSummary().ifBlank { "当前无活跃服务租约" }
        val bootMsg = BootAutoStartCoordinator.lastStatusMessage()
        val bootLine = if (bootMsg.isNotBlank()) "\n• 开机自启状态：$bootMsg" else ""
        leaseStatus.text = buildString {
            append("• WakeLock：").append(if (snapshot.wakeLockHeld()) "已持有" else "未持有")
            append(" · WifiLock：").append(if (snapshot.wifiLockHeld()) "已持有" else "未持有")
            append("\n• 活跃租约数：").append(snapshot.activeCount())
            append("\n• 租约摘要：").append(leaseSummary)
            append(bootLine)
        }

        bootSwitch.setOnCheckedChangeListener(null)
        bootSwitch.isChecked = settingsManager.isBootAutoStartEnabled
        bootSwitch.setOnCheckedChangeListener { _, checked ->
            settingsManager.isBootAutoStartEnabled = checked
        }

        backgroundExecutor.execute {
            val primaryColor = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOnSurface, Color.WHITE,
            )
            val secondaryColor = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOnSurfaceVariant, Color.LTGRAY,
            )
            val store = InstanceLifecycle.FileStore(File(filesDir, "instances").toPath())
            val controller = InstanceLifecycle.Controller(store, Clock.systemUTC())
            val instances = runCatching { store.list() }.getOrDefault(emptyList())
            val watchdog = InstanceCrashWatchdog.getInstance()
            runOnUiThread {
                if (isDestroyed || currentSection != SECTION_SYSTEM) return@runOnUiThread
                instancesHost.removeAllViews()
                if (instances.isEmpty()) {
                    instancesHost.addView(TextView(this).apply {
                        text = "暂无已创建实例（创建实例后可分别配置开机自启与崩溃看门狗）"
                        textSize = 12f
                        setTextColor(secondaryColor)
                    })
                    return@runOnUiThread
                }
                for (inst in instances) {
                    val wdStatus = watchdog.status(inst.id(), inst.crashWatchdogEnabled())
                    val label = TextView(this).apply {
                        text = "${inst.id()} · 看门狗 ${wdStatus.state()} (${wdStatus.attemptCount()}/${wdStatus.maxAttempts()})"
                        textSize = 13f
                        setTextColor(primaryColor)
                        setPadding(0, dp(6), 0, dp(2))
                    }
                    val bootInstSwitch = MaterialSwitch(this).apply {
                        text = "实例开机自启"
                        isChecked = inst.bootAutoStart()
                        setTextColor(secondaryColor)
                        setOnCheckedChangeListener { _, checked ->
                            backgroundExecutor.execute {
                                runCatching { controller.setBootAutoStart(inst.id(), checked) }
                            }
                        }
                    }
                    val wdInstSwitch = MaterialSwitch(this).apply {
                        text = "崩溃自动拉起看门狗"
                        isChecked = inst.crashWatchdogEnabled()
                        setTextColor(secondaryColor)
                        setOnCheckedChangeListener { _, checked ->
                            backgroundExecutor.execute {
                                runCatching {
                                    controller.setCrashWatchdogEnabled(inst.id(), checked)
                                    watchdog.setEnabled(inst.id(), checked)
                                }
                            }
                        }
                    }
                    instancesHost.addView(label)
                    instancesHost.addView(bootInstSwitch)
                    instancesHost.addView(wdInstSwitch)
                }
            }
        }
    }

    private fun setupSystemSection() {
        val facts = AvfHostFactsProbe.probe(this)
        val readiness = AvfCapabilityEvaluator.evaluate(facts)
        findViewById<MaterialButton>(R.id.btn_settings_shizuku).visibility =
            if (readiness.wizardEligible()) View.VISIBLE else View.GONE
        val factsSummary = """
            • 硬件平台：${facts.socModel() ?: facts.deviceModel() ?: "ARM64 设备"}
            • Android 版本：API ${facts.sdkInt()}
            • AVF feature：${if (facts.virtualizationFrameworkFeature()) "已声明" else "未声明"}
            • 虚拟化属性：${facts.virtualizationProperty()?.takeIf { it.isNotBlank() } ?: "无法读取或未提供"}
            • VM 模式：${AvfHostFactsProbe.modeSummary(facts.modeFacts())}
            • 平台访问：${AvfHostFactsProbe.platformSummary(facts.platformFacts())}
            • MANAGE_VIRTUAL_MACHINE：${AvfHostFactsProbe.permissionLabel(facts.manageVirtualMachinePermissionState())}
            • USE_CUSTOM_VIRTUAL_MACHINE：${AvfHostFactsProbe.permissionLabel(facts.useCustomVirtualMachinePermissionState())}
        """.trimIndent()
        val launchNotice = getString(R.string.avf_preflight_boundary)
        val isolatedQaUml = isIsolatedQaUmlFullProfile()
        findViewById<TextView?>(R.id.txt_settings_system_hint)?.setText(
            if (isolatedQaUml) R.string.config_system_hint_isolated_qa_uml else R.string.config_system_hint,
        )
        val fallbackEngineNote = resolveFallbackEngineNote(isolatedQaUml)
        val launchPathLine = resolveLaunchPathLine(isolatedQaUml)

        when (readiness.status()) {
            AvfCapabilityEvaluator.AvfStatus.READY -> {
                txtAvfBadge.text = "硬件虚拟化权限预检满足"
                txtAvfBadge.setTextColor(getColor(R.color.zone_green))
                txtAvfDetails.text = "$factsSummary\n• 预检：声明与权限条件满足\n$launchNotice"
            }
            AvfCapabilityEvaluator.AvfStatus.NEEDS_AUTHORIZATION -> {
                txtAvfBadge.text = "AVF 尚未授权"
                txtAvfBadge.setTextColor(getColor(R.color.zone_yellow))
                txtAvfDetails.text = "$factsSummary\n• 预检：${readiness.reasons().joinToString("；")}\n$launchNotice"
            }
            AvfCapabilityEvaluator.AvfStatus.MODE_UNSUPPORTED -> {
                // Session-18 W-B: the unsupported verdict is a capability
                // statement, not a device defect — the badge becomes a neutral
                // entry point to the compatibility explanation page instead of
                // a red dead end.
                txtAvfBadge.text = BadgeCopy.avfUnsupportedEntryLabel()
                txtAvfBadge.setTextColor(getColor(R.color.zone_neutral))
                txtAvfBadge.setOnClickListener {
                    startActivity(Intent(this, CompatExplanationActivity::class.java))
                }
                txtAvfDetails.text = "$factsSummary\n• 此功能依赖设备的硬件虚拟化能力，你的设备上不可用（不影响其他功能）\n• 点击上方徽章查看兼容性说明\n$launchNotice"
            }
            AvfCapabilityEvaluator.AvfStatus.MODE_UNKNOWN -> {
                txtAvfBadge.text = "AVF 模式未验证"
                txtAvfBadge.setTextColor(getColor(R.color.zone_yellow))
                txtAvfDetails.text = "$factsSummary\n• 预检原因：${readiness.reasons().joinToString("；")}\n• 授权不会改变 VM 模式；$fallbackEngineNote\n$launchNotice"
            }
            AvfCapabilityEvaluator.AvfStatus.HIDDEN_API_BLOCKED -> {
                txtAvfBadge.text = "AVF 平台接口受限"
                txtAvfBadge.setTextColor(getColor(R.color.zone_red))
                txtAvfDetails.text = "$factsSummary\n• 预检原因：${readiness.reasons().joinToString("；")}\n• 这是系统隐藏 API 限制，不是权限问题；$fallbackEngineNote\n$launchNotice"
            }
            AvfCapabilityEvaluator.AvfStatus.REFLECTION_UNAVAILABLE -> {
                txtAvfBadge.text = "AVF 平台接口缺失"
                txtAvfBadge.setTextColor(getColor(R.color.zone_red))
                txtAvfDetails.text = "$factsSummary\n• 预检原因：${readiness.reasons().joinToString("；")}\n• 当前系统未提供该平台接口；$fallbackEngineNote\n$launchNotice"
            }
            AvfCapabilityEvaluator.AvfStatus.UNSUPPORTED -> {
                txtAvfBadge.text = "AVF 预检未满足"
                txtAvfBadge.setTextColor(getColor(R.color.zone_red))
                val reasons = readiness.reasons().joinToString("；")
                txtAvfDetails.text = "$factsSummary\n• 预检原因：$reasons\n• $launchPathLine\n$launchNotice"
            }
        }
    }

    private fun isIsolatedQaUmlFullProfile(): Boolean =
        BuildConfig.IS_ISOLATED_QA_BUILD && BuildConfig.UML_BUNDLED_FULL_PROFILE

    /**
     * Lane B motion consumption: the "启动验证与回退" explanation card becomes a
     * toggleable section via [OrchestellaMotion.expandSection]/[collapseSection].
     * Default state stays expanded so first-open behavior is unchanged; a
     * generation counter stops a stale collapse-end action from GONE-ing a
     * section that was re-expanded meanwhile.
     */
    private fun setupFallbackExplanationSection() {
        val header = findViewById<View?>(R.id.layout_settings_fallback_header) ?: return
        val content = findViewById<View?>(R.id.layout_settings_fallback_content) ?: return
        val indicator = findViewById<TextView?>(R.id.txt_settings_fallback_expand_indicator)
        var expanded = true
        var toggleGeneration = 0
        fun repaintIndicator() {
            indicator?.text = if (expanded) "▾" else "▸"
            ViewCompat.setStateDescription(
                header,
                getString(if (expanded) R.string.a11y_state_expanded else R.string.a11y_state_collapsed),
            )
        }
        repaintIndicator()
        header.setOnClickListener {
            toggleGeneration++
            val generation = toggleGeneration
            expanded = !expanded
            if (expanded) {
                OrchestellaMotion.expandSection(content)
            } else {
                OrchestellaMotion.collapseSection(content) {
                    if (generation == toggleGeneration) content.visibility = View.GONE
                }
            }
            repaintIndicator()
        }
    }

    // =====================================================================
    // 高级（旧一级页「加速与性能」卡 + 「诊断与开发者选项」卡合并迁入；
    // pVM 开关与 stage trace 开关读写同一 SettingsManager key，探测逻辑
    // 原样迁移，onResume 重新探测）
    // =====================================================================

    private fun bindAdvanced(container: LinearLayout) {
        currentSection = SECTION_ADVANCED
        toolbarTitle(R.string.settings_section_advanced_title)
        layoutInflater.inflate(R.layout.layout_settings_section_advanced, container, true)
        setupAcceleratorSection()
        setupDiagnosticsSection()
    }

    private var acceleratorProbe = 0

    private fun setupAcceleratorSection() {
        val switch = findViewById<MaterialSwitch>(R.id.switch_settings_accel_lane) ?: return
        val status = findViewById<TextView>(R.id.txt_settings_accel_status) ?: return
        fun render(requested: Boolean) {
            val generation = ++acceleratorProbe
            status.setOnClickListener(null)
            status.isClickable = false
            status.setTextColor(getColor(R.color.zone_neutral))
            if (!requested || !PvmCompileGate.included) {
                status.text = "pVM 编译加速：" + PvmCompileGate.display(this, false).label
                return
            }
            status.text = "pVM 编译加速：正在检查条件"
            backgroundExecutor.execute {
                val result = PvmCompileGate.display(applicationContext, true)
                runOnUiThread {
                    if (isDestroyed || generation != acceleratorProbe || !switch.isChecked) return@runOnUiThread
                    status.text = "pVM 编译加速：${result.label}\n${result.detail()}"
                    if (result == PvmCompileGate.Status.NO_PAYLOAD) {
                        status.append(" 点此查看扩展安装引导。")
                        status.setOnClickListener { openAcceleratorExtensionGuide() }
                    }
                }
            }
        }
        switch.setOnCheckedChangeListener(null)
        switch.isEnabled = PvmCompileGate.included
        switch.isChecked = switch.isEnabled && settingsManager.isAcceleratorLaneEnabled
        render(switch.isChecked)
        switch.setOnCheckedChangeListener { _, checked ->
            settingsManager.isAcceleratorLaneEnabled = checked
            render(checked)
        }
    }

    /**
     * D2: the extension guide points at the repository Releases page (the
     * distribution channel for the standalone extension APK). Replaced by a
     * stable in-app URL when the release round lands.
     */
    private fun openAcceleratorExtensionGuide() {
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(ReleaseSelector.RELEASES_PAGE))
            )
        } catch (_: RuntimeException) {
            Toast.makeText(this, "未找到可用的浏览器，请手动访问仓库 Releases 页", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Ticket 27: launch stage diagnostics opt-in. The UI only reads/writes the
     * same SettingsManager key the launch pipeline consults; enabling here never
     * collects anything by itself — capture starts on the next launch attempt.
     */
    private fun setupDiagnosticsSection() {
        val switch = findViewById<com.google.android.material.materialswitch.MaterialSwitch>(
            R.id.switch_settings_stage_trace
        ) ?: return
        switch.isChecked = settingsManager.isStageTraceDiagnosticsEnabled
        switch.setOnCheckedChangeListener { _, isChecked ->
            settingsManager.isStageTraceDiagnosticsEnabled = isChecked
        }
    }

    /**
     * 终端显示开关共享 SettingsManager，TerminalActivity 在偏好变化时应用设置。
     */
    private fun setupTerminalSection() {
        val keepScreenOn = findViewById<MaterialSwitch>(
            R.id.switch_settings_terminal_keep_screen_on
        ) ?: return
        val canvasRenderer = findViewById<MaterialSwitch>(
            R.id.switch_settings_terminal_canvas_renderer
        ) ?: return
        // Assign state before the listener so a re-run never re-persists.
        keepScreenOn.isChecked = settingsManager.isTerminalKeepScreenOn
        keepScreenOn.setOnCheckedChangeListener { _, isChecked ->
            settingsManager.isTerminalKeepScreenOn = isChecked
        }
        canvasRenderer.isChecked = settingsManager.isTerminalCanvasRendererEnabled
        canvasRenderer.setOnCheckedChangeListener { _, isChecked ->
            settingsManager.isTerminalCanvasRendererEnabled = isChecked
        }
    }

    private fun setupTerminalBellSection() {
        findViewById<MaterialSwitch>(R.id.switch_settings_terminal_bell_haptic)?.apply {
            isChecked = settingsManager.isTerminalBellHapticEnabled
            setOnCheckedChangeListener { _, checked ->
                settingsManager.isTerminalBellHapticEnabled = checked
            }
        }
        findViewById<MaterialSwitch>(R.id.switch_settings_terminal_bell_flash)?.apply {
            isChecked = settingsManager.isTerminalBellFlashEnabled
            setOnCheckedChangeListener { _, checked ->
                settingsManager.isTerminalBellFlashEnabled = checked
            }
        }
    }

    private fun setupDesktopClipboardSection() {
        findViewById<MaterialSwitch>(R.id.switch_settings_desktop_clipboard_sync)?.apply {
            setOnCheckedChangeListener(null)
            isChecked = settingsManager.isDesktopClipboardSyncEnabled
            setOnCheckedChangeListener { _, checked ->
                settingsManager.isDesktopClipboardSyncEnabled = checked
            }
        }
        findViewById<MaterialSwitch>(R.id.switch_settings_uml_display_shm)?.apply {
            setOnCheckedChangeListener(null)
            isChecked = settingsManager.isUmlDisplayShmEnabled
            setOnCheckedChangeListener { _, checked ->
                settingsManager.isUmlDisplayShmEnabled = checked
            }
        }
    }
}
