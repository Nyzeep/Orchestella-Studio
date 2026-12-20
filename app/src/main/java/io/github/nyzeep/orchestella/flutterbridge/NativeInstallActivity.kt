package io.github.nyzeep.orchestella.flutterbridge

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import io.flutter.FlutterInjector
import io.flutter.embedding.android.FlutterFragmentActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.FlutterEngineGroup
import io.flutter.embedding.engine.dart.DartExecutor
import io.github.nyzeep.orchestella.OrchestellaApplication
import io.github.nyzeep.orchestella.ui.screens.wizard.WizardController
import io.github.nyzeep.orchestella.ui.theme.ThemeStore

/** A private Flutter surface. Only the retained Android controller can commit an instance. */
class NativeInstallActivity : FlutterFragmentActivity() {
    private lateinit var session: Session
    private var engine: FlutterEngine? = null
    private var bridge: InstallWizardChannel? = null
    private val folder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (::session.isInitialized && session.picker == "folder") {
            session.picker = null
            session.controller.onSharedDirPicked(uri)
            bridge?.refresh()
        }
    }
    private val archive = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (::session.isInitialized && session.picker == "archive") {
            session.picker = null
            session.controller.onLocalRootfsPicked(uri)
            bridge?.refresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val distro = intent.getStringExtra(DISTRO)
        val id = intent.getStringExtra(REQUEST)
        if (id.isNullOrBlank() || distro.isNullOrBlank() || !WizardController.isKnownWizardDistro(distro)) {
            closeInstaller(Activity.RESULT_FIRST_USER)
            return
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val palette = ThemeStore(this).resolve()
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(palette.background))
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !palette.isDark
            isAppearanceLightNavigationBars = !palette.isDark
        }
        session = ViewModelProvider(this)[Session::class.java]
        session.open(distro, savedInstanceState)
        session.onCreated = { closeInstaller(Activity.RESULT_OK, it) }
        if (session.createdId != null) closeInstaller(Activity.RESULT_OK, session.createdId) else attachBridge()
    }

    override fun provideFlutterEngine(context: Context): FlutterEngine {
        val group = (application as OrchestellaApplication).getFlutterEngineGroup()
        val entry = DartExecutor.DartEntrypoint(FlutterInjector.instance().flutterLoader().findAppBundlePath(), "installMain")
        return group.createAndRunEngine(FlutterEngineGroup.Options(context).setDartEntrypoint(entry))
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        engine = flutterEngine
        // Restored fragments can attach synchronously inside super.onCreate().
        attachBridge()
    }

    private fun attachBridge() {
        val messenger = engine?.dartExecutor?.binaryMessenger ?: return
        if (!::session.isInitialized || bridge != null || isFinishing) return
        bridge = InstallWizardChannel(this, messenger, session, pick = { kind ->
            session.picker = kind
            try {
                if (kind == "folder") folder.launch(null) else archive.launch(arrayOf("*/*"))
            } catch (failure: RuntimeException) {
                session.picker = null
                throw failure
            }
        }, leave = { uncertain ->
            closeInstaller(if (uncertain) Activity.RESULT_FIRST_USER else Activity.RESULT_CANCELED)
        })
    }

    private fun closeInstaller(code: Int, instanceId: String? = null) {
        if (isFinishing || isDestroyed) return
        setResult(code, Intent().putExtra(REQUEST, intent.getStringExtra(REQUEST)).putExtra(INSTANCE, instanceId))
        finish()
    }

    override fun onStop() {
        bridge?.stopAuthorization()
        super.onStop()
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        bridge?.detach()
        bridge = null
        engine = null
        super.cleanUpFlutterEngine(flutterEngine)
    }

    override fun onDestroy() {
        if (::session.isInitialized) session.onCreated = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(out: Bundle) {
        if (::session.isInitialized) {
            val draft = Bundle()
            session.controller.saveDraft().forEach { (key, value) -> draft.putString(key, value) }
            out.putBundle(DRAFT, draft)
            out.putString("picker", session.picker)
            out.putString("editor", session.editor)
        }
        super.onSaveInstanceState(out)
    }

    class Session(private val app: Application) : AndroidViewModel(app) {
        lateinit var controller: WizardController
        var createdId: String? = null
        var onCreated: ((String) -> Unit)? = null
        var showClient = false
        var picker: String? = null
        var editor: String? = null

        fun open(distro: String, saved: Bundle?) {
            if (::controller.isInitialized) return
            picker = saved?.getString("picker")
            editor = saved?.getString("editor")
            val draft = saved?.getBundle(DRAFT)?.let { b ->
                b.keySet().mapNotNull { k -> b.getString(k)?.let { k to it } }.toMap()
            }
            controller = WizardController(app, distro, WizardController.Callbacks(
                onCreated = {
                    createdId = it
                    onCreated?.invoke(it)
                },
                onShowShizukuClient = { showClient = true },
            ), draft)
        }

        override fun onCleared() {
            if (::controller.isInitialized) controller.dispose()
        }
    }

    companion object {
        const val REQUEST = "install-request"
        const val INSTANCE = "installed-instance"
        private const val DISTRO = "install-distro"
        private const val DRAFT = "install-draft"
        fun intent(context: Context, id: String, distro: String) =
            Intent(context, NativeInstallActivity::class.java).putExtra(REQUEST, id).putExtra(DISTRO, distro)
    }
}

internal fun installResult(requestId: String, resultCode: Int, data: Intent?): CreateInstanceResultData {
    val matches = data?.getStringExtra(NativeInstallActivity.REQUEST) == requestId
    val created = data?.getStringExtra(NativeInstallActivity.INSTANCE)?.takeIf { it.isNotBlank() }
    return when {
        matches && resultCode == Activity.RESULT_OK && created != null ->
            CreateInstanceResultData(requestId, CommandStatus.COMPLETED, created, null, "装配完成", false)
        matches && resultCode == Activity.RESULT_CANCELED ->
            CreateInstanceResultData(requestId, CommandStatus.REJECTED, null, "INSTALL_CANCELLED", "已退出向导", true)
        else -> CreateInstanceResultData(requestId, CommandStatus.FAILED, null, "INSTALL_RESULT_UNKNOWN",
            "未确认装配结果，请先核对实例列表。", false)
    }
}

/** One Android launch owns the gate even when its original Dart isolate detaches. */
internal class InstallHandoff(restoredRequest: String? = null) {
    var pending: String? = restoredRequest
        private set
    private var waiter: ((Result<CreateInstanceResultData>) -> Unit)? = null

    fun begin(id: String, callback: (Result<CreateInstanceResultData>) -> Unit): Boolean {
        if (pending != null) return false
        pending = id
        waiter = callback
        return true
    }

    fun detachChannel() {
        val callback = waiter ?: return
        waiter = null
        pending?.let { callback(Result.success(CreateInstanceResultData(it, CommandStatus.FAILED,
            null, "INSTALL_RESULT_UNKNOWN", "安装界面已重建。请核对实例列表，不要重复提交。", false))) }
    }

    fun finish(outcome: CreateInstanceResultData, select: (String) -> Unit) {
        if (outcome.requestId != pending) return
        val callback = waiter
        pending = null
        waiter = null
        if (outcome.status == CommandStatus.COMPLETED) outcome.createdInstanceId?.let(select)
        callback?.invoke(Result.success(outcome))
    }
}
