package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.runtime.capability.GpuCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator as Uml
import io.github.nyzeep.orchestella.runtime.engineqemu.GpuAccelerationStatus
import io.github.nyzeep.orchestella.runtime.engineqemu.GpuFallbackReason

/** What the quota editor may offer, separately from what a live session actually achieved. */
internal data class InstanceGraphicsOption(
    val title: String,
    val available: Boolean,
    val detail: String,
) {
    companion object {
        const val UML_BACKEND_MISSING = "此版本未包含 Vulkan 加速组件。"

        fun qemu(
            driver: Boolean,
            deviceModel: Boolean,
            live: GpuAccelerationStatus?,
        ): InstanceGraphicsOption {
            val capabilities = GpuCapabilityEvaluator.evaluate(driver, deviceModel)
            val fallback = live?.takeIf { it.state() == GpuAccelerationStatus.State.FALLBACK }?.reason()
            val enabled = capabilities.available() && fallback != GpuFallbackReason.NATIVE_UNAVAILABLE &&
                fallback != GpuFallbackReason.QEMU_DEVICE_MODEL_UNSUPPORTED
            val detail = when {
                live != null && live.state() != GpuAccelerationStatus.State.DISABLED -> qemuDesktop(live)
                !driver -> "VirGL 驱动不可用，桌面将使用 2D 渲染"
                !deviceModel -> "未确认 QEMU 支持 3D 设备模型，桌面将使用 2D 渲染"
                else -> "检测到 VirGL 驱动和 QEMU 3D 设备模型"
            }
            return InstanceGraphicsOption("GPU 3D 加速（VirGL）", enabled, detail)
        }

        fun uml(assessment: Uml.Assessment?, verdict: Uml.RuntimeVerdict?): InstanceGraphicsOption {
            val available = assessment?.available() == true &&
                verdict?.fallbackReason() != Uml.FALLBACK_REASON_BACKEND_NOT_BUNDLED
            val detail = when {
                available && verdict?.state() == Uml.RuntimeState.ACTIVE && verdict.hardwareAccelerated() &&
                    verdict.tier().isHardwareAccelerated && !Uml.isSoftwareRendererToken(verdict.renderer()) ->
                    verdict.statusBadgeText()
                verdict?.state() == Uml.RuntimeState.DISABLED -> "${Uml.BADGE_LLVMPIPE_FALLBACK}（已手动关闭）"
                verdict?.state() == Uml.RuntimeState.FALLBACK -> fallback(verdict.fallbackReason())
                !available -> fallback(assessment?.fallbackReason())
                else -> "宿主预检通过，实际加速需由 Linux 图形探测确认。"
            }
            return InstanceGraphicsOption(Uml.TOGGLE_LABEL, available, detail)
        }

        /** Live desktop diagnostics never run a probe and never forward renderer names or guest logs. */
        fun qemuDesktop(live: GpuAccelerationStatus): String = when {
            live.gpuDeviceActive() -> "VirGL 设备已接线，实际 3D 渲染未验证"
            live.state() == GpuAccelerationStatus.State.DISABLED -> "本次启动未启用 VirGL 加速。"
            else -> "当前会话使用 2D 渲染 · " + when (live.reason()) {
                GpuFallbackReason.NATIVE_UNAVAILABLE -> "驱动未打包"
                GpuFallbackReason.INIT_FAILED -> "驱动初始化失败"
                GpuFallbackReason.QEMU_DEVICE_MODEL_UNSUPPORTED -> "QEMU 设备模型不支持"
                GpuFallbackReason.NONE -> "原因未知"
            }
        }

        fun umlDesktop(
            verdict: Uml.RuntimeVerdict?, fullProfile: Boolean, backendBundled: Boolean, pixman: Boolean,
            desktopBlends: Long = 0,
        ): String {
            val client = when {
                !backendBundled -> UML_BACKEND_MISSING
                !fullProfile -> "Vulkan 加速需要 UML 完整档。"
                verdict == null -> "尚未确认 Vulkan 加速状态。"
                verdict.state() == Uml.RuntimeState.DISABLED -> "本次启动未启用 Vulkan 加速。"
                verdict.state() == Uml.RuntimeState.PENDING_GUEST_PROBE -> "尚未收到有效的 Linux 图形回执。"
                verdict.state() == Uml.RuntimeState.ACTIVE && verdict.hardwareAccelerated() ->
                    "应用渲染 · " + verdict.statusBadgeText()
                else -> fallback(verdict.fallbackReason())
            }
            if (!pixman) return client
            return if (desktopBlends > 0 && fullProfile && backendBundled &&
                verdict?.state() == Uml.RuntimeState.ACTIVE && verdict.hardwareAccelerated()
            ) "$client\n桌面合成 · 宿主 Vulkan 已混合透明图层 ${desktopBlends} 次，其余由 Pixman 处理"
            else "$client\n桌面合成 · Pixman（CPU）"
        }

        private fun fallback(reason: String?): String {
            val message = when (reason) {
                Uml.FALLBACK_REASON_QA_CHANNEL_REQUIRED -> "当前版本未开放 UML 硬件加速"
                Uml.FALLBACK_REASON_FULL_PROFILE_REQUIRED -> "需使用 UML 完整档"
                Uml.FALLBACK_REASON_BACKEND_NOT_BUNDLED -> "宿主 Vulkan 加速组件未打包"
                Uml.FALLBACK_REASON_CPU_SOFTWARE_RENDERER_REJECTED, "cpu-vulkan-rejected" -> "检测到 CPU 软件渲染"
                "vulkan-probe-failed" -> "Linux Vulkan 探测失败"
                "no-gpu-channel" -> "Linux 未检测到 GPU 通道"
                "compositor-init-failed" -> "桌面合成器初始化失败"
                "HOST_SUPERVISOR_FALLBACK", "HOST_SUPERVISOR_STOPPED" -> "宿主 Vulkan 服务已停止"
                "HOST_SUPERVISOR_UNAVAILABLE", "HOST_SUPERVISOR_IDLE", "HOST_SUPERVISOR_STARTING",
                "HOST_SUPERVISOR_UNKNOWN" -> "宿主 Vulkan 服务未就绪"
                Uml.FALLBACK_REASON_USER_DISABLED -> "已手动关闭"
                Uml.FALLBACK_REASON_PENDING_GUEST_PROBE -> "等待 Linux 图形探测回执"
                Uml.FALLBACK_REASON_HOST_VULKAN_UNAVAILABLE, "", null -> "宿主 Vulkan 预检未就绪"
                else -> "运行时已回退"
            }
            return "${Uml.BADGE_LLVMPIPE_FALLBACK}（$message）"
        }
    }
}
