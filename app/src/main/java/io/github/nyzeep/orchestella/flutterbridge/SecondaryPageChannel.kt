package io.github.nyzeep.orchestella.flutterbridge

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import io.github.nyzeep.orchestella.ExecutionSessionRegistry
import io.github.nyzeep.orchestella.GpuDeviceModelProbeOwner
import io.github.nyzeep.orchestella.MirrorSpeedTester
import io.github.nyzeep.orchestella.PvmCompileGate
import io.github.nyzeep.orchestella.UmlInstanceLauncher
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.engineqemu.VirglJniBridge
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog.KernelProfile
import io.github.nyzeep.orchestella.runtime.engineuml.UmlKernelPayloadContract
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.ssh.SshProfileStore
import io.github.nyzeep.orchestella.ssh.clientUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Short-lived, user-initiated operations. Never include credentials in workspace snapshots. */
internal class SecondaryPageChannel(private val activity: Activity, messenger: BinaryMessenger) {
    private val channel = MethodChannel(messenger, "orchestella/secondary_pages/v1")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val access = VirtualizationAccess(activity, channel, scope)
    private var loginId: String? = null
    private var revision = 0
    private var revealed = false
    private var addedProtection = false

    init {
        channel.setMethodCallHandler { call, reply ->
            scope.launch {
                try {
                    val id = call.arguments as? String
                    when (call.method) {
                        "ssh.open" -> {
                            val address = withContext(Dispatchers.IO) {
                                val profile = SshProfileStore(activity.applicationContext).getAllProfiles()
                                    .single { it.id == id }
                                checkNotNull(profile.clientUri())
                            }
                            check(activity.hasWindowFocus() && !activity.isFinishing && !activity.isDestroyed)
                            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)))
                            reply.success(null)
                        }
                        "hardware.gpu" -> reply.success(withContext(Dispatchers.IO) {
                            val option = graphics(requireNotNull(id))
                            mapOf("id" to id, "title" to option.title, "available" to option.available,
                                "detail" to option.detail)
                        })
                        "crash.path" -> reply.success(withContext(Dispatchers.IO) {
                            selected(requireNotNull(id)).crashDiagnostic()?.logPath()?.toString()
                        })
                        "login.show" -> reply.success(login(requireNotNull(id), copy = false))
                        "login.copy" -> reply.success(login(requireNotNull(id), copy = true))
                        "login.conceal" -> {
                            if (id == loginId) {
                                revision++
                                revealed = false
                            }
                            reply.success(null)
                        }
                        "login.hide" -> {
                            if (id == loginId) hide()
                            reply.success(null)
                        }
                        "mirrors" -> reply.success(withContext(Dispatchers.IO) {
                            val candidates = MirrorSpeedTester.defaultSystemCandidates().map {
                                MirrorSpeedTester.MirrorCandidate(it.name(), it.url().replaceFirst("http://", "https://"))
                            }
                            MirrorSpeedTester.probeAll(candidates, 3000).map {
                                val time = if (it.isSuccess) "${it.latencyMs()} ms" else "未响应"
                                "${it.candidate().name()}  $time"
                            }
                        })
                        "compiler.included" -> reply.success(PvmCompileGate.included)
                        "compat.read" -> reply.success(access.read())
                        "compat.close" -> {
                            access.stop()
                            reply.success(null)
                        }
                        "compat.check", "compat.request", "compat.manager", "compat.setup", "compat.copy" -> {
                            access.action(call.method)
                            reply.success(null)
                        }
                        else -> reply.notImplemented()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    reply.error("UNAVAILABLE", "无法完成操作，请重新打开页面后重试。", null)
                }
            }
        }
    }

    private fun selected(id: String): InstanceLifecycle.Instance {
        val store = InstanceLifecycle.FileStore(activity.filesDir.toPath().resolve("instances"))
        return store.load(id).also { check(it.id() == id) }
    }

    private fun graphics(id: String): InstanceGraphicsOption {
        val instance = selected(id)
        val session = ExecutionSessionRegistry.getLiveSession(id)?.takeIf { it.isAlive }?.rawSession()
        val strategy = session?.capabilityMatrix()?.executionStrategy()
            ?: instance.executionIdentity().strategy().strategy()
        val option = when (strategy) {
            ExecutionStrategy.USER_MODE_KERNEL -> {
                val profile = session?.kernelProfile()?.takeIf { it.isNotBlank() } ?: instance.kernelProfile()
                val kernel = if (profile.isNullOrBlank()) KernelProfile.FAST_UP_ARM64
                    else UmlKernelPayloadContract.fromProfileId(profile)
                InstanceGraphicsOption.uml(
                    UmlInstanceLauncher.evaluateHostUmlGpuPreLaunch(activity.applicationContext, kernel),
                    session?.umlGpuRuntimeVerdict(),
                )
            }
            ExecutionStrategy.SOFTWARE_VIRTUALIZATION -> InstanceGraphicsOption.qemu(
                VirglJniBridge.isAvailable(), GpuDeviceModelProbeOwner.supportedOrConservativeFalse(),
                session?.gpuAccelerationStatus(),
            )
            else -> InstanceGraphicsOption("GPU 加速", false, "此引擎未提供图形加速设置。")
        }
        check(ExecutionSessionRegistry.getLiveSession(id)?.takeIf { it.isAlive }?.rawSession() === session)
        return option
    }

    private suspend fun login(id: String, copy: Boolean): String? {
        check(activity.hasWindowFocus() && !activity.isFinishing && !activity.isDestroyed)
        if (copy) check(loginId == id && revealed) else {
            loginId = id
            revealed = false
        }
        val request = ++revision
        val value = withContext(Dispatchers.IO) {
            selected(id).guestPassword().takeIf { it.isNotBlank() }
        }
        check(request == revision && loginId == id && activity.hasWindowFocus() &&
            !activity.isFinishing && !activity.isDestroyed)
        if (copy) {
            val data = ClipData.newPlainText("Linux", checkNotNull(value))
            data.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
            checkNotNull(activity.getSystemService(ClipboardManager::class.java)).setPrimaryClip(data)
            return null
        }
        if (value != null && activity.window.attributes.flags and FLAG_SECURE == 0) {
            activity.window.addFlags(FLAG_SECURE)
            addedProtection = true
        }
        revealed = value != null
        return value
    }

    private fun hide() {
        revision++
        loginId = null
        revealed = false
        if (addedProtection) activity.window.clearFlags(FLAG_SECURE)
        addedProtection = false
    }

    fun detach() {
        channel.setMethodCallHandler(null)
        scope.cancel()
        hide()
        access.stop()
    }
}
