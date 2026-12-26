package io.github.nyzeep.orchestella

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import io.github.nyzeep.orchestella.flutterbridge.FlutterShellConfig
import io.github.nyzeep.orchestella.flutterbridge.FlutterShellConfig.Kind
import io.github.nyzeep.orchestella.flutterbridge.FlutterShellConfig.Launch
import io.github.nyzeep.orchestella.flutterbridge.OrchestellaFlutterActivity
import io.github.nyzeep.orchestella.ui.theme.ThemeApplier
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import io.github.nyzeep.orchestella.runtime.capability.AvfCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import java.time.Clock
import java.util.concurrent.Executors

/**
 * Launcher and notification trampoline. No home layout, permission prompt or
 * navigation stack is installed here. Every workspace entry goes to Prism.
 */
class MainActivity : AppCompatActivity() {
    private val launch by viewModels<MainLaunch>()

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeApplier.prepare(this)
        super.onCreate(savedInstanceState)
        FlutterShellConfig.retireOptOut(this)
        if (launch.pending == null) {
            val saved = savedInstanceState?.getBundle(STATE_HANDOFF)
            val previousId = savedInstanceState?.getString("pending_direct_launch_instance_id_v1")
            val request = when {
                FlutterShellConfig.fromHistory(intent) -> null
                saved != null -> FlutterShellConfig.restore(saved)
                !previousId.isNullOrBlank() -> Launch(Kind.INSTANCE, previousId)
                else -> FlutterShellConfig.consume(intent)
            }
            dispatch(request)
        }
        if (!isFinishing) launch.destination.observe(this) { destination ->
            if (destination != null && !isFinishing && !isDestroyed) handOff(destination)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dispatch(FlutterShellConfig.consume(intent))
    }

    private fun dispatch(request: Launch?) {
        // Do not replay the original extras after a configuration change.
        setIntent(Intent(this, MainActivity::class.java))
        if (request == null || (request.kind == Kind.DESKTOP && !DesktopEntryPolicy.isQaDesktopEntryEnabled())) {
            openPrismWorkspace()
            return
        }
        window.decorView.setBackgroundColor(ThemeStore(this).resolve().background)
        launch.start(application, request)
    }

    private fun handOff(destination: MainDestination) {
        if (destination is MainDestination.Failed) {
            Toast.makeText(this, destination.message, Toast.LENGTH_LONG).show()
            openPrismWorkspace()
            return
        }
        val ready = destination as MainDestination.Ready
        val nav = ready.navigation
        val session = ExecutionSessionRegistry.get(nav.instanceId)
        if (session !== ready.session || (ready.desktop &&
                (!DesktopEntryPolicy.isQaDesktopEntryEnabled() || !session.capabilityMatrix().supportsRfbDisplay()))) {
            openPrismWorkspace()
            return
        }
        val target = if (ready.desktop) {
            DesktopLaunchIntent.create(this, nav.instanceId, nav.bridgeToken, false)
        } else {
            Intent(this, TerminalActivity::class.java)
                .putExtra("bridgeToken", nav.bridgeToken)
                .putExtra("instanceId", nav.instanceId)
                .putExtra("hostname", nav.hostname)
                .putExtra("defaultUser", nav.defaultUser)
        }
        try {
            startActivity(target)
            finish()
        } catch (_: RuntimeException) {
            openPrismWorkspace()
        }
    }

    private fun openPrismWorkspace() {
        if (isFinishing || isDestroyed) return
        startActivity(OrchestellaFlutterActivity.createIntent(this).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        launch.pending?.let { outState.putBundle(STATE_HANDOFF, FlutterShellConfig.save(it)) }
        super.onSaveInstanceState(outState)
    }

    private companion object {
        const val STATE_HANDOFF = "prism_handoff_v1"
    }
}

internal sealed interface MainDestination {
    class Ready(
        val navigation: InstanceLaunchCoordinator.LaunchNavigation,
        val session: ExecutionSession,
        val desktop: Boolean,
    ) : MainDestination
    class Failed(val message: String) : MainDestination
}

/** Rotation keeps a single worker and a single pending handoff. Neither the
 * coordinator nor its long-lived guest watcher holds an Activity reference. */
internal class MainLaunch : ViewModel() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    val destination = MutableLiveData<MainDestination?>()
    @Volatile var pending: Launch? = null
        private set

    fun start(app: Application, request: Launch) {
        if (pending == request) return
        pending = request
        destination.value = null
        worker.execute {
            if (pending !== request) return@execute
            val feedback = Feedback(app, request)
            try {
                val store = InstanceLifecycle.FileStore(app.filesDir.toPath().resolve("instances"))
                val instance = load(app, store, request)
                if (pending !== request) return@execute
                if (request.kind == Kind.DESKTOP) {
                    feedback.runOnUi { feedback.showAttached(instance) }
                    return@execute
                }
                val bindings = AndroidLaunchBindings(app, store, SettingsManager(app)) {
                    AvfCapabilityEvaluator.evaluate(AvfHostFactsProbe.probe(app))
                }
                bindings.coordinator(feedback).launch(instance)
                // The coordinator posts the guarded success or failure first.
                // A stale generation may intentionally suppress that callback.
                feedback.runOnUi { feedback.fail() }
            } catch (_: Exception) {
                feedback.runOnUi { feedback.fail() }
            }
        }
    }

    private fun load(app: Application, store: InstanceLifecycle.FileStore, request: Launch): InstanceLifecycle.Instance {
        if (request.kind == Kind.INSTANCE || request.kind == Kind.DESKTOP) {
            return store.load(requireNotNull(request.id))
        }
        check(BuildConfig.IS_ISOLATED_QA_BUILD)
        val controller = InstanceLifecycle.Controller(store, Clock.systemUTC())
        val roots = app.filesDir.toPath().resolve("qa-uml-roots")
        val qa = IsolatedQaExecutionEntry()
        return when (request.kind) {
            Kind.ALPINE -> qa.ensureEphemeralAlpineInstance(store, controller, roots, request.id)
            Kind.DEBIAN -> qa.ensurePersistentDebianInstance(store, controller, roots, request.id)
            else -> error("Unsupported QA request")
        }
    }

    private inner class Feedback(private val app: Application, private val request: Launch) :
        InstanceLaunchCoordinator.LaunchUi {
        override fun runOnUi(update: Runnable) {
            main.post {
                if (pending === request && destination.value == null) update.run()
            }
        }

        override fun showAttached(instance: InstanceLifecycle.Instance) {
            showLaunchSuccess(InstanceLaunchCoordinator.LaunchNavigation(
                instance.bridgeToken(), instance.id(), instance.hostname(), instance.defaultUser(),
            ))
        }

        override fun showLaunchSuccess(navigation: InstanceLaunchCoordinator.LaunchNavigation) {
            val session = ExecutionSessionRegistry.get(navigation.instanceId) ?: return fail()
            destination.value = MainDestination.Ready(navigation, session, request.kind == Kind.DESKTOP)
        }

        fun fail() = surfaceLaunchFailure(app.getString(R.string.toast_instance_read_failed))
        override fun surfaceLaunchFailure(message: String) { destination.value = MainDestination.Failed(message) }
        override fun showLaunchBusyStatus() = surfaceLaunchFailure(app.getString(R.string.workspace_launch_busy))
        override fun resetCreateButtons() = Unit
        override fun showStatus(message: String) = Unit
        override fun showInstances() = Unit
    }

    override fun onCleared() {
        pending = null
        destination.value = null
        worker.shutdown()
    }
}
