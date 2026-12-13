package io.github.nyzeep.orchestella

import android.content.Context
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.AcceleratorFacts
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.AcceleratorMode
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.AcceleratorPolicy
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.AcceleratorReasonCode
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.CompileBackend
import io.github.nyzeep.orchestella.runtime.fastlane.distcc.AcceleratorUplink

/** Eligibility is not runtime readiness. Only the coordinator's lease and a
 * successful per-job AXP1 handshake can admit bytes to the protected worker. */
internal object PvmCompileGate {
    const val included = BuildConfig.ACCELERATOR_LANE_ENABLED && BuildConfig.UML_COMPILE_BRIDGE

    enum class Status(val label: String) {
        NOT_BUILT("本构建未包含编译桥"),
        OFF("默认关闭"),
        NO_PLATFORM("未确认 pVM 支持与授权"),
        NO_PAYLOAD("缺少配套加速载荷"),
        UNTRUSTED("加速扩展签名不匹配"),
        VERSION("加速扩展版本不匹配"),
        INVALID("编译器清单或引擎不匹配"),
        NO_PAIRING("缺少有效的编译桥配对标识"),
        UNSAFE_BUDGET("温度或电量不允许加速"),
        UNVERIFIED("无法确认编译条件"),
        CANDIDATE("预检通过，尚未确认加速"),
        LISTENING("编译桥监听中，按任务校验"),
        START_FAILED("未启动受保护编译器"),
        BIND_FAILED("本机编译端口不可用"),
        CHANNEL_FAILED("受保护编译连接失败");

        fun detail(): String = when (this) {
            OFF -> "在系统设置中按需开启，仅用于 QEMU 内的 distcc 编译，独立 UML 实例不受影响。"
            CANDIDATE -> "请冷启动 QEMU，待本页显示编译桥监听后，再按示例用 distcc 提交。普通命令不会自动加速。"
            LISTENING -> "在当前 QEMU 客户机中安装 distcc 和 clang 后，按需提交。示例：\n" +
                "DISTCC_HOSTS=${AcceleratorUplink.GVPROXY_HOST_ALIAS}:" +
                "${PortForwardingRule.COMPILE_SUBMITTER_HOST_PORT}/1 distcc clang -c " +
                "--target=${AcceleratorLaunchDispatcher.GUEST_COMPILER_TRIPLE} hello.c\n" +
                "每次提交都要等待载荷并校验握手。未接入或失败时保留本地编译。"
            else -> "$label。本次不启用 pVM，仍可在实例内正常编译。"
        }
    }

    // The bridge already owns this fabric. Never retain an Activity, handle
    // or worker after shutdown. A stale disarm cannot clear a newer binding.
    private val binding = java.util.concurrent.atomic.AtomicReference<FabricOrchestrator?>()
    @Volatile private var lastFailure: Status? = null

    fun onBind(fabric: FabricOrchestrator, bound: Boolean) {
        if (!fabric.hasNativeCompiler()) return
        if (bound) binding.set(fabric) else lastFailure = Status.BIND_FAILED
    }

    fun onClose(fabric: FabricOrchestrator?) {
        if (fabric != null) binding.compareAndSet(fabric, null)
    }

    fun onAttempt(started: Boolean) {
        lastFailure = if (started) null else Status.START_FAILED
    }

    fun display(context: Context, requested: Boolean): Status {
        if (requested && included) {
            val active = binding.get()
            if (active != null) return if (active.hasNativeCompiler()) Status.LISTENING else Status.CHANNEL_FAILED
        }
        val status = inspect(context, requested).status
        return if (status == Status.CANDIDATE) lastFailure ?: status else status
    }

    data class Check(val status: Status, val facts: AcceleratorFacts = AcceleratorFacts.unknown())

    /** Only the protected compiler is opted into; a custom non-protected VM
     * is not a substitute if this check fails. No pVM probe when opted out. */
    fun inspect(context: Context, requested: Boolean): Check {
        if (!included) return Check(Status.NOT_BUILT)
        if (!requested) return Check(Status.OFF)
        return try {
            val facts = AndroidAcceleratorFactProvider.create(context).read()
            if (!facts.protectedVmSupported()) return Check(Status.NO_PLATFORM)
            val resolver = AccelExtensionResolver(context)
            val payload = resolver.resolve()
            evaluate(facts, payload) { resolver.pairingMarker(payload) != null }
        } catch (_: Exception) {
            Check(Status.UNVERIFIED)
        } catch (_: LinkageError) {
            Check(Status.UNVERIFIED)
        }
    }

    internal fun evaluate(
        facts: AcceleratorFacts,
        payload: AccelExtensionResolver.Resolution,
        paired: () -> Boolean,
    ): Check {
        if (!facts.protectedVmSupported()) return Check(Status.NO_PLATFORM)
        when (payload.decision.status) {
            AccelExtensionRules.Status.EXTENSION_MISSING -> return Check(Status.NO_PAYLOAD)
            AccelExtensionRules.Status.UNTRUSTED -> return Check(Status.UNTRUSTED)
            AccelExtensionRules.Status.VERSION_MISMATCH -> return Check(Status.VERSION)
            AccelExtensionRules.Status.ENGINE_REJECTED,
            AccelExtensionRules.Status.MANIFEST_UNREADABLE -> return Check(Status.INVALID)
            AccelExtensionRules.Status.OK -> Unit
        }
        val manifest = payload.manifest ?: return Check(Status.INVALID)
        if (payload.payloadApkPath.isNullOrBlank() ||
            manifest.memoryMiB() > AcceleratorLaunchDispatcher.ACCEL_REQUEST.ramMiB ||
            manifest.engine() != AccelExtensionRules.REQUIRED_ENGINE ||
            manifest.targetTriple() != facts.payloadTargetTriple() ||
            manifest.compilerVersion() != facts.payloadCompilerVersion()
        ) return Check(Status.INVALID)
        val decision = AcceleratorPolicy.decide(facts, AcceleratorLaunchDispatcher.GUEST_COMPILER_TRIPLE)
        if (decision.mode() != AcceleratorMode.QEMU_PLUS_ACCEL || decision.backend() != CompileBackend.PVM_PAYLOAD) {
            return Check(if (decision.reasonCode() == AcceleratorReasonCode.THERMAL_BUDGET) {
                Status.UNSAFE_BUDGET
            } else Status.INVALID)
        }
        if (!paired()) return Check(Status.NO_PAIRING)
        return Check(Status.CANDIDATE, facts)
    }
}
