package io.github.nyzeep.orchestella.flutterbridge

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import io.flutter.embedding.android.FlutterFragment
import io.flutter.embedding.android.FlutterFragmentActivity
import io.flutter.embedding.android.FlutterView
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.FlutterEngineGroup
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMethodCodec
import org.json.JSONArray
import io.github.nyzeep.orchestella.AndroidSafExportAdapter
import io.github.nyzeep.orchestella.ColdBackupGuard
import io.github.nyzeep.orchestella.ArchPowerGuard
import io.github.nyzeep.orchestella.ArchRecoveryChannel
import io.github.nyzeep.orchestella.DockerServiceChannel
import io.github.nyzeep.orchestella.ExecutionSession
import io.github.nyzeep.orchestella.ExecutionSessionRegistry
import io.github.nyzeep.orchestella.HeadlessGuestControl
import io.github.nyzeep.orchestella.InstanceCrashWatchdog
import io.github.nyzeep.orchestella.InstanceLaunchGuard
import io.github.nyzeep.orchestella.OfflineInstanceStopReset
import io.github.nyzeep.orchestella.LanSshServer
import io.github.nyzeep.orchestella.AndroidLaunchBindings
import io.github.nyzeep.orchestella.AvfHostFactsProbe
import io.github.nyzeep.orchestella.ErrorCopy
import io.github.nyzeep.orchestella.InstanceLaunchCoordinator
import io.github.nyzeep.orchestella.TerminalActivity
import io.github.nyzeep.orchestella.EditorChecks
import io.github.nyzeep.orchestella.ProjectLinks
import io.github.nyzeep.orchestella.ProjectOpenRequest
import io.github.nyzeep.orchestella.WorkstationTasksChannel
import io.github.nyzeep.orchestella.runtime.capability.AvfCapabilityEvaluator
import io.github.nyzeep.orchestella.OrchestellaApplication
import io.github.nyzeep.orchestella.PersistentTerminalSessionPool
import io.github.nyzeep.orchestella.SettingsManager
import io.github.nyzeep.orchestella.StandaloneUmlPreflightProbe
import io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import java.io.IOException
import java.lang.ref.WeakReference
import java.time.Clock
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred

// ViewRootImpl can spend the first navigation key leaving touch mode when
// it has to restore the window's default focus. Give Flutter a native input
// target up front; Dart still owns traversal and receives unmodified keys.
internal fun ensureFlutterHostFocus(windowFocused: Boolean, host: View?) {
    if (!windowFocused || host == null || !host.isAttachedToWindow || !host.isShown) return
    if (host.isInTouchMode && host.isFocusableInTouchMode && !host.rootView.hasFocus()) {
        host.requestFocus()
    }
}

/**
 * Flutter Add-to-App host Activity for Orchestella's migrated Workstation UI.
 *
 * - Runs on [FlutterEngineGroup] hosted by [OrchestellaApplication].
 * - Keeps all heavy instance/telemetry polling on a background executor so
 *   Flutter 3.50's merged UI/platform thread stays jank-free.
 * - Opens native [io.github.nyzeep.orchestella.TerminalActivity] and
 *   [io.github.nyzeep.orchestella.DesktopActivity] directly via Android Intents
 *   (never PlatformView). The persistent selection is shared across tasks.
 */
class OrchestellaFlutterActivity : FlutterFragmentActivity() {

    private val backgroundExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "orchestella-flutter-host-io").apply { isDaemon = true }
    }
    // Guest startup may block on the kernel. Keep telemetry and stop requests live.
    private val launchExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "orchestella-guest-launch").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var settingsManager: SettingsManager
    private lateinit var themeStore: ThemeStore
    private lateinit var instanceStore: InstanceLifecycle.FileStore
    @Volatile
    private var bridgeController: FlutterWorkspaceController? = null
    private var flutterApi: OrchestellaFlutterApi? = null
    private var entryChannel: MethodChannel? = null
    private var recentChannel: MethodChannel? = null
    private var compatChannel: MethodChannel? = null
    private var lanSshChannel: LanSshServer.Binding? = null
    private var dockerServices: DockerServiceChannel? = null
    private var archRecoveryChannel: ArchRecoveryChannel? = null
    private var aboutChannel: AboutChannel? = null
    private var guestDesktopChannel: GuestDesktopChannel? = null
    private var taskChannel: WorkstationTasksChannel? = null
    // Accessed on the main thread. Keep the receipt with its original
    // target even if the workspace selection changes during the picker.
    private data class ArchivePicker(val requestId: String, val exportId: String?)
    private var picker: ArchivePicker? = null
    private var activeArchiveId: String? = null

    private val themeChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        mainHandler.post {
            if (!isFinishing && !isDestroyed) {
                applySystemBarAppearance()
            }
        }
        scheduleBackgroundRefresh()
    }

    private val safExportBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        val request = picker ?: return@registerForActivityResult
        val instanceId = request.exportId ?: return@registerForActivityResult
        picker = null
        if (isFinishing || isDestroyed) return@registerForActivityResult
        if (uri == null) {
            pickerResult(request.requestId, "EXPORT_CANCELLED", "已取消导出实例备份")
            return@registerForActivityResult
        }
        archiveProgress(request.requestId, "EXPORT_PREFLIGHT")
        backgroundExecutor.execute {
            val outcome = try {
                val instance = ColdBackupGuard.requireExportable(
                    instanceId,
                    instanceStore,
                    "请先完全关机后再导出完整冷备份",
                )
                val adapter = AndroidSafExportAdapter(
                    AndroidSafExportAdapter.DocumentStreamOpener { docUri ->
                        ColdBackupGuard.requireExportable(
                            instanceId,
                            instanceStore,
                            "请先完全关机后再导出完整冷备份",
                        )
                        contentResolver.openOutputStream(docUri)
                            ?: throw IOException("无法打开目标备份文件")
                    },
                    Clock.systemUTC(),
                )
                archiveProgress(request.requestId, "EXPORT_WRITING")
                adapter.exportToDocumentUri(instance, uri)
                CommandResult(
                    requestId = request.requestId,
                    status = CommandStatus.COMPLETED,
                    resultingVersion = archiveVersion(),
                    errorCode = null,
                    message = "实例冷备份导出成功",
                    retryable = false,
                )
            } catch (ex: Exception) {
                runCatching { android.provider.DocumentsContract.deleteDocument(contentResolver, uri) }
                val mapped = FlutterHostErrorCopy.map(FlutterHostErrorCopy.Operation.EXPORT, ex)
                android.util.Log.w(TAG, mapped.logLine())
                CommandResult(
                    requestId = request.requestId,
                    status = if (mapped.isCancelled) CommandStatus.REJECTED else CommandStatus.FAILED,
                    resultingVersion = archiveVersion(),
                    errorCode = mapped.code,
                    message = mapped.userMessage,
                    retryable = mapped.retryable,
                )
            }
            dispatchArchiveOutcome(outcome)
        }
    }

    private val pickWallpaperLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null || isFinishing || isDestroyed) return@registerForActivityResult
        ensureHostStoresInitialized()
        if (themeStore.persistBackgroundPermission(this, uri)) {
            themeStore.setBackgroundUri(uri.toString())
            scheduleBackgroundRefresh()
        }
    }

    private var installHandoff = InstallHandoff()
    private var selectionAtInstall: String? = null
    private val installerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { returned ->
        val id = installHandoff.pending ?: return@registerForActivityResult
        val outcome = installResult(id, returned.resultCode, returned.data)
        // A matching ID came only from WizardController after durable completion. A
        // missing/deleted record must not become the persisted selection on recovery.
        val created = outcome.createdInstanceId
        val verified = if (created != null && !runCatching { instanceStore.load(created)?.id() == created }.getOrDefault(false)) {
            CreateInstanceResultData(id, CommandStatus.FAILED, null, "INSTALL_RESULT_UNKNOWN", "无法核对新实例，请查看实例列表。", false)
        } else outcome
        installHandoff.finish(verified) {
            settingsManager.replaceLastActiveInstanceIfUnchanged(selectionAtInstall, it)
        }
        scheduleBackgroundRefresh()
    }

    private val importArchiveLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (isFinishing || isDestroyed || picker?.exportId != null) return@registerForActivityResult
        // A restored picker has no matching Flutter receipt. Never attach
        // its outcome to the next import.
        val requestId = picker?.requestId ?: "distro:import_archive"
        picker = null
        if (uri == null) {
            pickerResult(requestId, "IMPORT_CANCELLED", "已取消导入实例备份")
            return@registerForActivityResult
        }
        archiveProgress(requestId, "IMPORT_INSPECT")
        checkArchiveForImport(requestId) {
            val adapter = io.github.nyzeep.orchestella.AndroidSafImportAdapter(this, Clock.systemUTC())
            val inspected = adapter.inspectMetadata(uri)
            val duplicate = runCatching {
                io.github.nyzeep.orchestella.runtime.instance.InstanceStorageManager
                    .findDuplicateImportCandidate(instanceStore, inspected)
            }.getOrNull()
            val blocker = if (io.github.nyzeep.orchestella.runtime.instance.InstanceStorageManager
                    .isUmlFullProfileArchive(inspected)
            ) {
                AndroidWorkspaceHostPort.umlProfileBlocker(
                    inspected.kernelProfile(), inspected.distroId(),
                    StandaloneUmlPreflightProbe.installedProfiles(this),
                    StandaloneUmlPreflightProbe.detectHostPageSizeBytes().toLong(),
                    inspected.distroVersion(),
                )
            } else null
            val canMigrateToQemu = blocker != null &&
                DistroCatalogRegistry.getInstance().supportsQemuMigration(inspected.distroId(), inspected.distroVersion()) &&
                CatalogPayloadFacts.installed(this) == CatalogPayloadStatus.VERIFIED
            if (blocker != null || duplicate != null) {
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    try {
                        archiveProgress(requestId, "IMPORT_CONFIRM")
                        promptSafImportConfirmation(uri, inspected, duplicate, blocker, canMigrateToQemu, requestId)
                    } catch (_: RuntimeException) {
                        pickerResult(requestId, "IMPORT_PROMPT_FAILED", "无法显示归档导入确认")
                    }
                }
            } else {
                executeSafImport(uri, requestId, migrateUmlFullToQemu = false)
            }
        }
    }

    private fun checkArchiveForImport(requestId: String, check: () -> Unit) {
        backgroundExecutor.execute {
            try {
                check()
            } catch (ex: Exception) {
                val mapped = FlutterHostErrorCopy.map(FlutterHostErrorCopy.Operation.IMPORT_INSPECT, ex)
                android.util.Log.w(TAG, mapped.logLine())
                dispatchArchiveOutcome(
                    CommandResult(
                        requestId = requestId,
                        status = if (mapped.isCancelled) CommandStatus.REJECTED else CommandStatus.FAILED,
                        resultingVersion = archiveVersion(),
                        errorCode = mapped.code,
                        message = mapped.userMessage,
                        retryable = mapped.retryable,
                    ),
                )
            }
        }
    }

    private fun promptSafImportConfirmation(
        uri: android.net.Uri,
        metadata: io.github.nyzeep.orchestella.runtime.contract.StorageContract.InstanceExportMetadata,
        duplicate: io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle.Instance?,
        umlBlocker: String?,
        canMigrateToQemu: Boolean,
        requestId: String,
    ) {
        val theme = io.github.nyzeep.orchestella.ui.theme.ThemeStore(this).resolve()
        val tonalFill = io.github.nyzeep.orchestella.ui.theme.ThemeColors.surfaceHigh(theme)
        val tonalInk = io.github.nyzeep.orchestella.ui.theme.ThemeColors.readable(theme.primary, tonalFill)
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        var decided = false
        val dialog = android.app.Dialog(this)

        fun dispatchCancelled(message: String) {
            if (decided) return
            decided = true
            pickerResult(requestId, "IMPORT_CANCELLED", message)
        }

        val content = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(16))
            background = com.google.android.material.shape.MaterialShapeDrawable().apply {
                shapeAppearanceModel = com.google.android.material.shape.ShapeAppearanceModel.builder()
                    .setAllCorners(
                        com.google.android.material.shape.CornerFamily.ROUNDED,
                        io.github.nyzeep.orchestella.ui.design.tokens.OeShape.alert.value * density,
                    )
                    .build()
                fillColor = android.content.res.ColorStateList.valueOf(theme.surface)
            }
        }

        val titleText = if (umlBlocker != null) {
            "检测到 UML 完整档实例（full-smp-arm64）"
        } else {
            "检测到重复备份归档"
        }
        val bodyText = if (umlBlocker != null) {
            val dupNote = if (duplicate != null) {
                "\n\n注意：当前列表已存在来自同一备份的实例（${duplicate.hostname()}），本次导入将分配独立新 ID，不覆盖既有实例。"
            } else {
                ""
            }
            "目标发行版：${metadata.distroId()} ${metadata.distroVersion()}（${metadata.hostname()}）。\n\n" +
                "$umlBlocker。按原策略导入会保留 UML 实例和数据，但暂时不能在本机启动。源备份不会更改。" +
                (if (canMigrateToQemu) "\n也可以选择迁移，仅将导入的新副本改用 QEMU。首次启动时会检查根盘兼容性。" else "") +
                dupNote
        } else {
            "当前工作区已存在来自同一源实例的副本（${duplicate?.hostname() ?: metadata.hostname()}）。是否仍以新的独立实例 ID 导入？"
        }

        content.addView(
            android.widget.TextView(this).apply {
                text = titleText
                textSize = 17f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(theme.text)
            },
        )
        content.addView(
            android.widget.TextView(this).apply {
                text = bodyText
                textSize = 14f
                setTextColor(io.github.nyzeep.orchestella.ui.theme.ThemeColors.readable(theme.textDim, theme.surface))
                setPadding(0, dp(12), 0, dp(16))
            },
        )

        fun addActionButton(label: String, fillColor: Int, inkColor: Int, onClick: () -> Unit) {
            val button = com.google.android.material.button.MaterialButton(this).apply {
                io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle.action(
                    this,
                    io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle.ButtonSize.STANDARD,
                )
                text = label
                textSize = 14f
                minHeight = dp(48)
                backgroundTintList = android.content.res.ColorStateList.valueOf(fillColor)
                setTextColor(inkColor)
                setOnClickListener {
                    onClick()
                    dialog.dismiss()
                }
            }
            content.addView(
                button,
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(8) },
            )
        }

        if (umlBlocker != null) {
            addActionButton(
                label = "按原 UML 策略导入",
                fillColor = theme.primary,
                inkColor = io.github.nyzeep.orchestella.ui.theme.ThemeColors.onColor(theme.primary),
            ) {
                decided = true
                backgroundExecutor.execute { executeSafImport(uri, requestId, migrateUmlFullToQemu = false) }
            }
            if (canMigrateToQemu) {
                addActionButton(
                    label = "将导入副本迁移至 QEMU",
                    fillColor = tonalFill,
                    inkColor = tonalInk,
                ) {
                    decided = true
                    backgroundExecutor.execute { executeSafImport(uri, requestId, migrateUmlFullToQemu = true) }
                }
            }
            addActionButton(
                label = "取消",
                fillColor = android.graphics.Color.TRANSPARENT,
                inkColor = io.github.nyzeep.orchestella.ui.theme.ThemeColors.readable(theme.textDim, theme.surface),
            ) {
                dispatchCancelled("已取消导入实例备份")
            }
        } else {
            addActionButton(
                label = "作为新副本导入",
                fillColor = theme.primary,
                inkColor = io.github.nyzeep.orchestella.ui.theme.ThemeColors.onColor(theme.primary),
            ) {
                decided = true
                backgroundExecutor.execute { executeSafImport(uri, requestId, migrateUmlFullToQemu = false) }
            }
            addActionButton(
                label = "取消",
                fillColor = android.graphics.Color.TRANSPARENT,
                inkColor = io.github.nyzeep.orchestella.ui.theme.ThemeColors.readable(theme.textDim, theme.surface),
            ) {
                dispatchCancelled("已取消重复导入")
            }
        }

        dialog.setContentView(android.widget.ScrollView(this).apply { addView(content) })
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        dialog.setOnCancelListener { dispatchCancelled("已取消导入实例备份") }
        dialog.show()
        val width = (resources.displayMetrics.widthPixels * 0.92f).toInt()
        dialog.window?.setLayout(width, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun executeSafImport(uri: android.net.Uri, requestId: String, migrateUmlFullToQemu: Boolean) {
        archiveProgress(requestId, "IMPORT_WRITING")
        val outcome = try {
            val previousSelection = settingsManager.lastActiveInstanceId
            val adapter = io.github.nyzeep.orchestella.AndroidSafImportAdapter(this, Clock.systemUTC())
            val controller = InstanceLifecycle.Controller(instanceStore, Clock.systemUTC())
            val rootVolumesDir = filesDir.toPath().resolve("root-volumes")
            val options = io.github.nyzeep.orchestella.runtime.instance.InstanceStorageManager.ImportOptions.of(
                null,
                migrateUmlFullToQemu,
                null,
                io.github.nyzeep.orchestella.runtime.instance.InstanceStorageManager.DEFAULT_IMPORT_FREE_MARGIN_BYTES,
            )
            val imported = adapter.importArchiveToStorage(uri, rootVolumesDir, options, controller)
            // The adapter already committed the copy. A failed UI refresh
            // must not tell the user to repeat that import.
            val refreshed = try {
                settingsManager.replaceLastActiveInstanceIfUnchanged(previousSelection, imported.id())
                bridgeController?.buildAndPublishSnapshot() != null
            } catch (ex: Exception) {
                android.util.Log.w(TAG, WorkspaceFailure.ARCHIVE_REFRESH_FAILED.logLine(ex))
                false
            }
            val detail = if (migrateUmlFullToQemu) {
                "已按 QEMU 策略导入副本：${imported.hostname()}。首次启动时会检查根盘兼容性。"
            } else {
                "已成功导入实例：${imported.hostname()}"
            }
            CommandResult(
                requestId = requestId,
                status = CommandStatus.COMPLETED,
                resultingVersion = archiveVersion(),
                errorCode = null,
                message = if (refreshed) detail else "${detail.trimEnd('。')}。列表未能刷新，请核对实例，勿重复导入。",
                retryable = false,
            )
        } catch (ex: Exception) {
            val mapped = FlutterHostErrorCopy.map(FlutterHostErrorCopy.Operation.IMPORT, ex)
            android.util.Log.w(TAG, mapped.logLine())
            CommandResult(
                requestId = requestId,
                status = if (mapped.isCancelled) CommandStatus.REJECTED else CommandStatus.FAILED,
                resultingVersion = archiveVersion(),
                errorCode = mapped.code,
                message = mapped.userMessage,
                retryable = mapped.retryable,
            )
        }
        dispatchArchiveOutcome(outcome)
    }

    private fun archiveVersion(): Long = try {
        bridgeController?.getWorkspaceSnapshot()?.version ?: 0L
    } catch (_: Exception) {
        0L
    }

    private fun pickerResult(requestId: String, code: String, message: String) {
        dispatchArchiveOutcome(
            CommandResult(requestId, CommandStatus.REJECTED, 0L, code, message, false),
        )
    }

    // Progress is deliberately not a terminal receipt. The picker exclusion
    // and request ID stay live through any number of phase changes.
    private fun archiveProgress(requestId: String, phase: String) {
        mainHandler.post {
            if (isFinishing || isDestroyed || activeArchiveId != requestId) return@post
            flutterApi?.onCommandEvent(CommandResult(requestId, CommandStatus.ACCEPTED, 0L, null, phase, false)) { }
        }
    }

    private fun dispatchArchiveOutcome(outcome: CommandResult) {
        mainHandler.post {
            if (activeArchiveId == outcome.requestId) activeArchiveId = null
            if (!isFinishing && !isDestroyed) {
                flutterApi?.onCommandEvent(outcome) { }
            }
        }
    }

    private val periodicRefreshRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            scheduleBackgroundRefresh()
            mainHandler.postDelayed(this, REFRESH_INTERVAL_MS)
        }
    }

    internal fun restoreHostState(savedInstanceState: Bundle?) {
        // A task Bundle can outlive both a deletion and another task's selection.
        // Never replay the legacy flutter_active_instance_id into preferences.
        ensureHostStoresInitialized()
        installHandoff = InstallHandoff(savedInstanceState?.getString(NativeInstallActivity.REQUEST))
        selectionAtInstall = savedInstanceState?.getString(STATE_INSTALL_ORIGIN)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // super can synchronously call configureFlutterEngine.
        restoreHostState(savedInstanceState)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }
        @Suppress("DEPRECATION")
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        applySystemBarAppearance()
    }

    private fun applySystemBarAppearance() {
        val resolved = themeStore.resolve()
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = !resolved.isDark
        insetsController.isAppearanceLightNavigationBars = !resolved.isDark
    }

    private fun ensureHostStoresInitialized() {
        if (!::settingsManager.isInitialized) {
            settingsManager = SettingsManager(this)
        }
        if (!::themeStore.isInitialized) {
            themeStore = ThemeStore(this)
        }
        if (!::instanceStore.isInitialized) {
            instanceStore = InstanceLifecycle.FileStore(filesDir.toPath().resolve("instances"))
        }
    }

    override fun provideFlutterEngine(context: Context): FlutterEngine {
        val group: FlutterEngineGroup =
            (application as OrchestellaApplication).getFlutterEngineGroup()
        val options = FlutterEngineGroup.Options(context)
            .setDartEntrypoint(DartExecutor.DartEntrypoint.createDefault())
        return group.createAndRunEngine(options)
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        ensureHostStoresInitialized()
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger
        entryChannel = WorkstationRoute.attach(messenger, this)
        aboutChannel = AboutChannel(this, messenger)
        if (CompatLaunchPolicy.availableIn(this)) {
            val context = applicationContext
            compatChannel = MethodChannel(
                messenger, "orchestella/compat/v1", StandardMethodCodec.INSTANCE,
                messenger.makeBackgroundTaskQueue(),
            ).also { channel ->
                channel.setMethodCallHandler { call, reply ->
                    // Only an explicit local launch. The channel accepts no path, URL or command.
                    if (call.arguments != null || (call.method != "available" && call.method != "open")) {
                        reply.notImplemented()
                        return@setMethodCallHandler
                    }
                    val console = Intent().setClassName(context, "io.github.nyzeep.orchestella.compat.CompatConsoleActivity")
                    val ready = try {
                        val info = console.resolveActivityInfo(context.packageManager, 0)
                        info != null && info.enabled && !info.exported && info.packageName == context.packageName &&
                            CompatLaunchPolicy.shell(context) != null
                    } catch (_: SecurityException) {
                        false
                    }
                    mainHandler.post {
                        if (compatChannel !== channel || isFinishing || isDestroyed) return@post
                        when {
                            call.method == "available" -> reply.success(ready)
                            !ready -> reply.error("UNAVAILABLE", "轻量引擎未安装或不可用", null)
                            !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) ->
                                reply.error("INACTIVE", "请返回工作站后再打开", null)
                            else -> try {
                                startActivity(console)
                                reply.success(null)
                            } catch (_: android.content.ActivityNotFoundException) {
                                reply.error("UNAVAILABLE", "轻量引擎未安装", null)
                            } catch (_: SecurityException) {
                                reply.error("UNAVAILABLE", "系统未允许打开轻量引擎", null)
                            }
                        }
                    }
                }
            }
        }
        lanSshChannel = LanSshServer.attach(applicationContext, messenger)
        dockerServices = DockerServiceChannel.attach(messenger, instanceStore)
        archRecoveryChannel = ArchRecoveryChannel.attach(messenger, instanceStore)
        InstanceCrashWatchdog.getInstance().configureAndroid(applicationContext)
        // Separate private storage, separate serial IO queue. There is no
        // instance controller or filesystem mutation on this channel.
        val app = applicationContext
        recentChannel = MethodChannel(
            messenger, "orchestella/recent_instances/v1", StandardMethodCodec.INSTANCE,
            messenger.makeBackgroundTaskQueue(),
        ).also { channel ->
            channel.setMethodCallHandler { call, result ->
                try {
                    val preferences = app.getSharedPreferences("recent_instances_v1", Context.MODE_PRIVATE)
                    when (call.method) {
                        "read" -> {
                            val ids = preferences.getString("ordered_ids", null)?.let { json ->
                                val list = JSONArray(json)
                                List(list.length().coerceAtMost(32)) { list.getString(it) }
                            }
                            // null = not yet migrated; [] = deliberately cleared.
                            result.success(ids)
                        }
                        "write" -> {
                            val ids = call.arguments as? List<*>
                            if (ids == null || ids.size > 32 || ids.any { it !is String || it.isBlank() }) {
                                result.error(
                                    "BAD_RECENTS",
                                    FlutterHostErrorCopy.recentsErrorMessage("BAD_RECENTS"),
                                    null,
                                )
                            } else {
                                // Acknowledge clear only after a durable write, never a global clear().
                                val saved = preferences.edit().putString("ordered_ids", JSONArray(ids).toString()).commit()
                                if (saved) result.success(null)
                                else result.error(
                                    "RECENTS_WRITE",
                                    FlutterHostErrorCopy.recentsErrorMessage("RECENTS_WRITE"),
                                    null,
                                )
                            }
                        }
                        else -> result.notImplemented()
                    }
                } catch (ex: Exception) {
                    android.util.Log.w(TAG, FlutterHostErrorCopy.recentsLogLine(ex))
                    result.error(
                        "RECENTS_IO",
                        FlutterHostErrorCopy.recentsErrorMessage("RECENTS_IO"),
                        null,
                    )
                }
            }
        }
        val callbackApi = OrchestellaFlutterApi(messenger)
        flutterApi = callbackApi

        val port = AndroidWorkspaceHostPort(
            activity = this,
            instanceStore = instanceStore,
            onStartRequested = ::delegateInstanceStart,
            onStopRequested = ::delegateInstanceStop,
            onPickWallpaperRequested = ::launchWallpaperPicker,
            onExportBackupRequested = ::launchBackupExporter,
            onRestartRequested = ::delegateInstanceRestart,
            onImportArchiveRequested = ::launchArchiveImporter,
        )
        val editorChecks = EditorChecks()
        guestDesktopChannel = GuestDesktopChannel(this, messenger, instanceStore, editorChecks) { id ->
            port.readGuestFeatures(id).takeIf { page ->
                page.instanceId == id && page.features.any { it.profileId == "dev-toolchain" && it.available }
            }?.toolchainCommand
        }
        val controller = FlutterWorkspaceController(
            hostPort = port,
            nativeInstaller = ::openInstaller,
            onDiagnostic = { android.util.Log.w(TAG, it) },
            settingsManager = settingsManager,
            themeStore = themeStore,
            onSnapshotUpdated = { snapshot ->
                mainHandler.post {
                    if (!isFinishing && !isDestroyed) {
                        callbackApi.onWorkspaceSnapshot(snapshot) { }
                    }
                }
            },
        )
        bridgeController = controller
        taskChannel = WorkstationTasksChannel(
            this, messenger, instanceStore, editorChecks,
            pendingInstall = { installHandoff.pending }, selection = { settingsManager.lastActiveInstanceId },
            selectIfUnchanged = { previous, target ->
                settingsManager.replaceLastActiveInstanceIfUnchanged(previous, target)
            },
        ) { request ->
            val project = ProjectBoot(request)
            val admission = controller.startForProject(request.id) { enqueueLaunch(request.id, null, project) }
            if (admission.status == CommandStatus.ACCEPTED) project.ready.await() else null
        }
        OrchestellaHostApi.setUp(messenger, controller)
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        // Results can still restore active identity after an engine recreation, but must never answer a detached channel.
        entryChannel?.setMethodCallHandler(null)
        entryChannel = null
        recentChannel?.setMethodCallHandler(null)
        recentChannel = null
        compatChannel?.setMethodCallHandler(null)
        compatChannel = null
        lanSshChannel?.detach()
        lanSshChannel = null
        dockerServices?.detach()
        dockerServices = null
        archRecoveryChannel?.detach()
        archRecoveryChannel = null
        aboutChannel?.detach()
        aboutChannel = null
        guestDesktopChannel?.detach()
        guestDesktopChannel = null
        taskChannel?.detach()
        taskChannel = null
        installHandoff.detachChannel()
        OrchestellaHostApi.setUp(flutterEngine.dartExecutor.binaryMessenger, null)
        bridgeController = null
        flutterApi = null
        super.cleanUpFlutterEngine(flutterEngine)
    }

    override fun onStart() {
        super.onStart()
        themeStore.addOnThemeChangeListener(themeChangeListener)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!isFinishing && !isDestroyed) {
            val host = findViewById<View>(FlutterFragment.FLUTTER_VIEW_ID) as? FlutterView
            ensureFlutterHostFocus(hasFocus, host)
        }
    }

    override fun onResume() {
        super.onResume()
        applySystemBarAppearance()
        // Returning to the shell is independent of an in-progress guest launch.
        bridgeController?.reconcilePendingOnHostResume()
        scheduleBackgroundRefresh()
        mainHandler.removeCallbacks(periodicRefreshRunnable)
        mainHandler.postDelayed(periodicRefreshRunnable, REFRESH_INTERVAL_MS)
    }

    override fun onPause() {
        taskChannel?.leave()
        mainHandler.removeCallbacks(periodicRefreshRunnable)
        super.onPause()
    }

    override fun onStop() {
        themeStore.removeOnThemeChangeListener(themeChangeListener)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        installHandoff.pending?.let {
            outState.putString(NativeInstallActivity.REQUEST, it)
            // Comparison only, never a selection to restore.
            outState.putString(STATE_INSTALL_ORIGIN, selectionAtInstall)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        launchExecutor.shutdown()
        backgroundExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun scheduleBackgroundRefresh() {
        val controller = bridgeController ?: return
        if (backgroundExecutor.isShutdown) return
        try {
            backgroundExecutor.execute {
                try {
                    controller.buildAndPublishSnapshot()
                } catch (_: Exception) {
                    // Preserve last good snapshot on transient I/O errors.
                }
            }
        } catch (_: Exception) {
            // Executor shutting down during Activity destroy.
        }
    }

    private fun launchWallpaperPicker(): HostActionOutcome {
        return try {
            mainHandler.post {
                if (!isFinishing && !isDestroyed) {
                    pickWallpaperLauncher.launch(arrayOf("image/*"))
                }
            }
            HostActionOutcome(accepted = true, completed = false, message = "已打开系统图片选择器")
        } catch (ex: Exception) {
            val mapped = FlutterHostErrorCopy.map(FlutterHostErrorCopy.Operation.WALLPAPER_PICKER, ex)
            android.util.Log.w(TAG, mapped.logLine())
            HostActionOutcome(
                accepted = false,
                errorCode = mapped.code,
                message = mapped.userMessage,
                retryable = mapped.retryable,
            )
        }
    }

    private fun launchBackupExporter(instanceId: String, requestId: String): HostActionOutcome {
        return try {
            ColdBackupGuard.requireExportable(
                instanceId,
                instanceStore,
                "请先完全关机后再导出完整冷备份",
            )
            launchArchivePicker(ArchivePicker(requestId, instanceId))
        } catch (ex: Exception) {
            val mapped = FlutterHostErrorCopy.map(FlutterHostErrorCopy.Operation.EXPORT_PRECHECK, ex)
            android.util.Log.w(TAG, mapped.logLine())
            HostActionOutcome(
                accepted = false,
                errorCode = mapped.code,
                message = mapped.userMessage,
                retryable = mapped.retryable,
            )
        }
    }

    private fun openInstaller(id: String, distro: String, callback: (Result<CreateInstanceResultData>) -> Unit) {
        fun reject(code: String, detail: String, retry: Boolean) =
            callback(Result.success(CreateInstanceResultData(id, CommandStatus.REJECTED, null, code, detail, retry)))
        if (!io.github.nyzeep.orchestella.ui.screens.wizard.WizardController.isKnownWizardDistro(distro))
            return reject("INSTALL_DISTRO_UNKNOWN", "发行版目录已变化，请重新选择。", true)
        if (!installHandoff.begin(id, callback)) return reject("INSTALL_IN_PROGRESS", "已有安装请求，请先核对其结果。", false)
        selectionAtInstall = settingsManager.lastActiveInstanceId
        try {
            installerLauncher.launch(NativeInstallActivity.intent(this, id, distro))
        } catch (failure: RuntimeException) {
            installHandoff.finish(CreateInstanceResultData(id, CommandStatus.REJECTED, null,
                "INSTALL_UNAVAILABLE", "暂时无法打开原生安装向导。", true)) {}
        }
    }

    private fun launchArchiveImporter(requestId: String): HostActionOutcome =
        launchArchivePicker(ArchivePicker(requestId, null))

    private fun launchArchivePicker(request: ArchivePicker): HostActionOutcome {
        mainHandler.post {
            if (isFinishing || isDestroyed) return@post
            // A lost bridge reply must not allow another picker while the
            // first archive is still being written or awaiting confirmation.
            if (activeArchiveId != null) {
                pickerResult(request.requestId, "ARCHIVE_BUSY", "已有备份任务，请等待结果。")
                return@post
            }
            activeArchiveId = request.requestId
            picker = request
            try {
                if (request.exportId != null) {
                    safExportBackupLauncher.launch("${request.exportId}-backup.zip")
                } else {
                    importArchiveLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                }
            } catch (ex: RuntimeException) {
                picker = null
                val issue = WorkspaceFailure.ARCHIVE_LAUNCH_FAILED
                android.util.Log.w(TAG, issue.logLine(ex))
                pickerResult(request.requestId, issue.name, issue.copy)
            }
        }
        return HostActionOutcome(accepted = true)
    }

    private fun delegateInstanceRestart(instanceId: String): HostActionOutcome {
        val source = ExecutionSessionRegistry.getLiveSession(instanceId)
        archPowerRefusal(source?.rawSession())?.let { return it }
        if (source != null) return enqueueLaunch(instanceId, source)
        return FlutterLifecycleDelegation.restartOffline(
            stopAction = { reconcileOfflineStop(instanceId) },
            startAction = { delegateInstanceStart(instanceId) },
        )
    }

    private fun delegateInstanceStart(instanceId: String): HostActionOutcome = enqueueLaunch(instanceId, null)

    private class ProjectBoot(val request: ProjectOpenRequest) {
        val ready = CompletableDeferred<String?>()
    }

    private fun enqueueLaunch(
        instanceId: String,
        restartFrom: ExecutionSessionRegistry.LiveSession?,
        project: ProjectBoot? = null,
    ): HostActionOutcome {
        val controller = bridgeController
            ?: return HostActionOutcome(false, errorCode = "HOST_DETACHED", message = "请返回工作站后重试")
        val request = controller.startRequestId(instanceId)
            ?: return HostActionOutcome(false, errorCode = "LAUNCH_CANCELLED", message = "启动请求已取消")
        val app = applicationContext
        val store = instanceStore
        val settings = settingsManager
        val feedback = TerminalLaunchUi(this, openTerminal = restartFrom == null && project == null)
        launchExecutor.execute {
            var boot: String? = null
            fun launch(instance: InstanceLifecycle.Instance): String? {
                val bindings = AndroidLaunchBindings(app, store, settings) {
                    AvfCapabilityEvaluator.evaluate(AvfHostFactsProbe.probe(app))
                }
                return when (val outcome = bindings.coordinator(feedback, rememberSelection = false).launch(instance)) {
                    InstanceLaunchCoordinator.LaunchOutcome.Attached ->
                        if (restartFrom == null && project == null) null else "运行会话已变化，请重新核对实例。"
                    is InstanceLaunchCoordinator.LaunchOutcome.Launched -> {
                        boot = outcome.sessionGeneration
                        if (restartFrom == null && project == null ||
                            HeadlessGuestControl.start(outcome)?.awaitReady() == true) null
                        else "实例已引导，尚未确认控制通道就绪。请续接终端检查状态。"
                    }
                    InstanceLaunchCoordinator.LaunchOutcome.Busy -> "实例正在启动，请稍后再试"
                    is InstanceLaunchCoordinator.LaunchOutcome.Failed -> ErrorCopy.detailMessage(app, outcome.failure)
                }
            }
            val failure = try {
                if (project != null && (controller.startRequestId(instanceId) != request ||
                        !project.request.verified(ProjectLinks(app)))) {
                    // A different launch may have occupied the serial worker
                    // since the tap. Never boot a replacement volume for it.
                    "项目或实例卷已变化，请先核对原项目。"
                } else if (restartFrom == null) {
                    launch(store.load(instanceId) ?: throw IOException("实例已不存在"))
                } else {
                    FlutterRestartHandoff.run(
                        instanceId, restartFrom, store,
                        requested = { controller.startRequestId(instanceId) == request },
                        elapsedMillis = SystemClock::elapsedRealtime,
                        start = ::launch,
                    )
                }
            } catch (failure: Exception) {
                ErrorCopy.detailMessage(app, failure)
            }
            mainHandler.post {
                if (isFinishing || isDestroyed || bridgeController !== controller) return@post
                val completion = controller.finishStart(instanceId, request, failure)
                project?.ready?.complete(boot.takeIf { completion?.status == CommandStatus.COMPLETED })
                completion?.let { result ->
                    flutterApi?.onCommandEvent(result) { }
                }
                scheduleBackgroundRefresh()
            }
        }
        return HostActionOutcome(
            accepted = true,
            message = if (restartFrom == null) "正在启动实例…" else "正在正常关机，确认退出后将重新启动…",
        )
    }

    // The exit watcher may outlive this Activity. Never keep a Flutter engine
    // alive through a session callback or open the terminal over another app.
    private class TerminalLaunchUi(
        activity: OrchestellaFlutterActivity,
        private val openTerminal: Boolean,
    ) : InstanceLaunchCoordinator.LaunchUi {
        private val owner = WeakReference(activity)

        override fun runOnUi(update: Runnable) {
            owner.get()?.runOnUiThread {
                val host = owner.get() ?: return@runOnUiThread
                if (!host.isFinishing && !host.isDestroyed) update.run()
            }
        }

        override fun showAttached(instance: InstanceLifecycle.Instance) {
            showLaunchSuccess(InstanceLaunchCoordinator.LaunchNavigation(
                instance.bridgeToken(), instance.id(), instance.hostname(), instance.defaultUser(),
            ))
        }

        override fun showLaunchSuccess(navigation: InstanceLaunchCoordinator.LaunchNavigation) {
            if (!openTerminal) return
            val host = owner.get() ?: return
            if (!host.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) ||
                host.settingsManager.lastActiveInstanceId != navigation.instanceId
            ) return
            host.startActivity(Intent(host, TerminalActivity::class.java)
                .putExtra("bridgeToken", navigation.bridgeToken)
                .putExtra("instanceId", navigation.instanceId)
                .putExtra("hostname", navigation.hostname)
                .putExtra("defaultUser", navigation.defaultUser))
        }

        override fun showInstances() { owner.get()?.scheduleBackgroundRefresh() }
        // Progress and errors are delivered through WorkspaceSnapshot, not toasts.
        override fun resetCreateButtons() = Unit
        override fun showStatus(message: String) = Unit
        override fun showLaunchBusyStatus() = Unit
        override fun surfaceLaunchFailure(message: String) = Unit
    }

    private fun reconcileOfflineStop(instanceId: String): HostActionOutcome =
        FlutterLifecycleDelegation.reconcileOfflineStop(
            instanceStore, instanceId, OfflineInstanceStopReset.androidProbe(filesDir),
        )

    private fun archPowerRefusal(session: ExecutionSession?): HostActionOutcome? =
        if (ArchPowerGuard.of(session)?.busy == true) {
            HostActionOutcome(false, errorCode = "ARCH_UPGRADE_BUSY", message = ArchPowerGuard.BUSY)
        } else null

    private fun delegateInstanceStop(instanceId: String, force: Boolean): HostActionOutcome {
        val session = ExecutionSessionRegistry.get(instanceId) ?: return reconcileOfflineStop(instanceId)
        archPowerRefusal(session)?.let { return it }
        val controller = bridgeController
            ?: return HostActionOutcome(false, errorCode = "HOST_DETACHED", message = "请返回工作站后重试")
        val request = controller.stopRequestId(instanceId)
        backgroundExecutor.execute {
            try {
                val intent = if (force) {
                    PersistentTerminalSessionPool.StopIntent.FORCE
                } else {
                    PersistentTerminalSessionPool.StopIntent.GRACEFUL
                }
                ExecutionSessionRegistry.requestStop(instanceId, session, intent) {
                    if (force) {
                        session.terminate()
                    } else {
                        FlutterRestartHandoff.requestShutdown(session)
                    }
                }
                bridgeController?.buildAndPublishSnapshot()
            } catch (ex: Exception) {
                val mapped = FlutterHostErrorCopy.map(FlutterHostErrorCopy.Operation.STOP_INSTANCE, ex)
                android.util.Log.w(TAG, mapped.logLine())
                mainHandler.post {
                    if (isFinishing || isDestroyed || bridgeController !== controller) return@post
                    val failed = controller.failStop(instanceId, request, mapped.userMessage, mapped.retryable)
                        ?: return@post
                    flutterApi?.onCommandEvent(failed) { }
                    scheduleBackgroundRefresh()
                }
            }
        }
        return HostActionOutcome(
            accepted = true,
            completed = false,
            message = when {
                ArchPowerGuard.of(session) != null -> "正在核对 Arch 升级状态，确认安全后再关机"
                force -> "已发送强制断电请求"
                else -> "已发送正常关机请求"
            },
        )
    }

    companion object {
        private const val TAG = "OrchestellaFlutter"
        private const val REFRESH_INTERVAL_MS = 3000L
        private const val STATE_INSTALL_ORIGIN = "flutter_install_origin"

        fun createIntent(context: Context): Intent =
            Intent(context, OrchestellaFlutterActivity::class.java)
                .setAction(FlutterShellConfig.ACTION_OPEN_FLUTTER_WORKSTATION)
    }
}

/**
 * Stop, restart and explicit reset share a background Pigeon queue. A restart
 * may proceed only after DW-09 confirms the original guest has released its resources.
 */
internal object FlutterLifecycleDelegation {
    fun reconcileOfflineStop(
        store: InstanceLifecycle.Store,
        instanceId: String,
        probe: OfflineInstanceStopReset.RuntimeLivenessProbe,
    ): HostActionOutcome {
        if (InstanceLaunchGuard.isInFlight(instanceId)) {
            return HostActionOutcome(false, errorCode = "LAUNCH_IN_FLIGHT",
                message = "实例正在启动，请稍后再停止或复位", retryable = true)
        }
        return try {
            val result = OfflineInstanceStopReset.tryResetOffline(
                store, InstanceLifecycle.Controller(store, Clock.systemUTC()), instanceId,
                runtimeProbe = probe, reconcileDisconnected = true,
            )
            when (result) {
                OfflineInstanceStopReset.Outcome.RESET_TO_STOPPED ->
                    HostActionOutcome(true, completed = true, message = "实例已复位为已停止")
                OfflineInstanceStopReset.Outcome.ALREADY_STOPPED ->
                    HostActionOutcome(true, completed = true, message = "实例已处于停止状态")
                OfflineInstanceStopReset.Outcome.NOT_FOUND ->
                    HostActionOutcome(false, errorCode = "INSTANCE_NOT_FOUND", message = "未找到目标实例")
                OfflineInstanceStopReset.Outcome.REJECTED_UNCONFIRMED ->
                    HostActionOutcome(false, errorCode = "STOP_UNCONFIRMED",
                        message = "尚未确认运行资源已释放，已保留实例状态。请稍后重试。", retryable = true)
                OfflineInstanceStopReset.Outcome.REJECTED_INVALID_STATE ->
                    HostActionOutcome(false, errorCode = "NO_LIVE_SESSION", message = "当前实例状态不支持复位")
            }
        } catch (ex: Exception) {
            android.util.Log.w("FlutterLifecycle", WorkspaceFailure.RESET_STOPPED_FAILED.logLine(ex))
            WorkspaceFailure.RESET_STOPPED_FAILED.outcome()
        }
    }

    fun restartOffline(
        stopAction: () -> HostActionOutcome,
        startAction: () -> HostActionOutcome,
    ): HostActionOutcome {
        val stopOutcome = stopAction()
        return if (stopOutcome.completed) startAction() else stopOutcome
    }
}
