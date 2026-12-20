package io.github.nyzeep.orchestella

import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMethodCodec
import io.github.nyzeep.orchestella.PersistentTerminalSessionPool.StopIntent
import io.github.nyzeep.orchestella.flutterbridge.DockerEngineAction
import io.github.nyzeep.orchestella.flutterbridge.DockerEngineControl
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Additional container controls are confined to the isolated full UML build. */
internal class DockerServiceChannel private constructor(
    messenger: BinaryMessenger,
    private val store: InstanceLifecycle.Store,
) {
    companion object {
        fun attach(messenger: BinaryMessenger, store: InstanceLifecycle.Store): DockerServiceChannel? =
            if (BuildConfig.IS_ISOLATED_QA_BUILD && BuildConfig.UML_BUNDLED_FULL_PROFILE) {
                DockerServiceChannel(messenger, store)
            } else null
    }

    private val channel = MethodChannel(
        messenger, "orchestella/docker_services/v1", StandardMethodCodec.INSTANCE, messenger.makeBackgroundTaskQueue(),
    )
    @Volatile private var attached = true

    init {
        channel.setMethodCallHandler { call, reply ->
            val snapshot = try {
                request(call)
            } catch (_: Exception) {
                // A lost reply never justifies a second start or stop. Do not
                // pass guest text, paths or raw bridge exceptions to Flutter.
                reply.error("UNCONFIRMED", "未能确认容器状态，请刷新后再操作。", null)
                return@setMethodCallHandler
            }
            reply.success(snapshot)
        }
    }

    fun detach() {
        attached = false
        channel.setMethodCallHandler(null)
    }

    private fun request(call: MethodCall): Map<String, Any> {
        val instanceId = requireNotNull(call.argument<String>("instanceId"))
        val generation = requireNotNull(call.argument<String>("sessionGeneration"))
        val id = call.argument<String>("containerId")
        DockerServiceProtocol.validate(call.method, id)
        val live = checkNotNull(ExecutionSessionRegistry.getLiveSession(instanceId))
        val session = live.rawSession()
        check(session is UmlInstanceLauncher.Session)
        fun current() = attached && live.isAlive &&
            ExecutionSessionRegistry.generation(instanceId, session) == generation &&
            !InstanceLaunchGuard.isSuperseded(instanceId, generation) &&
            ExecutionSessionRegistry.stopIntent(instanceId, session) == StopIntent.NONE

        check(current())
        // Repeat the engine's distro, build, kernel, bridge authentication
        // and generation checks. STATUS never starts a dormant daemon.
        val status = DockerEngineControl.request(store, instanceId, DockerEngineAction.STATUS, generation)
        check(status.sessionGeneration == generation && status.installed &&
            (status.state == "ready" || (status.state == "installed" && status.phase == "service-active")))
        check(current())
        val hub = checkNotNull(session.secondaryTerminals())
        val pty = hub.open(132, 32)
        val task = FutureTask {
            DockerServiceProtocol.exchange(pty.terminalOutput(), pty.terminalInput(), call.method, id, ::current)
        }
        val rows = try {
            Thread(task, "docker-service-pty").apply { isDaemon = true }.start()
            task.get(40, TimeUnit.SECONDS)
        } finally {
            task.cancel(true)
            pty.close()
        }
        check(current())
        return mapOf(
            "instanceId" to instanceId,
            "sessionGeneration" to generation,
            "truncated" to (rows.size > DockerServiceProtocol.LIMIT),
            "containers" to rows.take(DockerServiceProtocol.LIMIT).map {
                mapOf(
                    "id" to it.id,
                    "name" to it.name,
                    "state" to it.state,
                    "exitCode" to it.exitCode,
                    "health" to it.health,
                    "controllable" to it.controllable,
                    "ports" to it.ports,
                )
            },
        )
    }
}
