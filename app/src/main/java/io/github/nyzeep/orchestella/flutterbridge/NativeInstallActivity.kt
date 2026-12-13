package io.github.nyzeep.orchestella.flutterbridge

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import io.github.nyzeep.orchestella.ShizukuClientDialog
import io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry
import io.github.nyzeep.orchestella.ui.oe3.tokens.LocalOe3PageBottomPadding
import io.github.nyzeep.orchestella.ui.screens.wizard.WizardController
import io.github.nyzeep.orchestella.ui.screens.wizard.WizardScreen
import io.github.nyzeep.orchestella.ui.theme.ThemeApplier
import io.github.nyzeep.orchestella.ui.shell.setOe3HostContent

/** Purpose-scoped, non-exported installer; it never starts or switches the legacy shell. */
class NativeInstallActivity : AppCompatActivity() {
    private lateinit var session: Session

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeApplier.prepare(this)
        super.onCreate(savedInstanceState)
        val distro = intent.getStringExtra(DISTRO)
        val id = intent.getStringExtra(REQUEST)
        if (id.isNullOrBlank() || distro.isNullOrBlank() || DistroCatalogRegistry.getInstance().get(distro)?.id() != distro) {
            setResult(Activity.RESULT_FIRST_USER, Intent().putExtra(REQUEST, id))
            finish()
            return
        }
        val draft = savedInstanceState?.getBundle(DRAFT)?.let { b ->
            b.keySet().mapNotNull { k -> b.getString(k)?.let { k to it } }.toMap()
        }
        session = ViewModelProvider(this)[Session::class.java]
        session.open(distro, draft)
        // The host owns the wallpaper/gradient, user radius, font, surface opacity
        // and system bars. OeScaffold already reserves the status bar once.
        setOe3HostContent {
            LaunchedEffect(session.createdId) {
                session.createdId?.let { created ->
                    setResult(Activity.RESULT_OK, Intent().putExtra(REQUEST, id).putExtra(INSTANCE, created))
                    finish()
                }
            }
            LaunchedEffect(session.showAuthorization) {
                if (session.showAuthorization) {
                    session.showAuthorization = false
                    ShizukuClientDialog().show(supportFragmentManager, "installer-auth")
                }
            }
            CompositionLocalProvider(LocalOe3PageBottomPadding provides 12.dp) {
                WizardScreen(
                    controller = session.controller,
                    modifier = Modifier
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                        .imePadding(),
                    onExit = {
                        setResult(Activity.RESULT_CANCELED, Intent().putExtra(REQUEST, id))
                        finish()
                    },
                    onLeaveSubmission = {
                        setResult(Activity.RESULT_FIRST_USER, Intent().putExtra(REQUEST, id))
                        finish()
                    },
                )
            }
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        if (::session.isInitialized) {
            val draft = Bundle()
            session.controller.saveDraft().forEach { (key, value) -> draft.putString(key, value) }
            out.putBundle(DRAFT, draft)
        }
        super.onSaveInstanceState(out)
    }

    class Session(private val app: Application) : AndroidViewModel(app) {
        lateinit var controller: WizardController
        var createdId by mutableStateOf<String?>(null)
        var showAuthorization by mutableStateOf(false)
        fun open(distro: String, draft: Map<String, String>?) {
            if (::controller.isInitialized) return
            controller = WizardController(app, distro, WizardController.Callbacks(
                onCreated = { createdId = it }, onShowShizukuClient = { showAuthorization = true },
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
