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
                live?.gpuDeviceActive() == true -> "VirGL 设备已接线，实际 3D 渲染未验证"
                fallback != null -> "当前会话使用 2D 渲染 · " + when (fallback) {
                    GpuFallbackReason.NATIVE_UNAVAILABLE -> "驱动未打包"
                    GpuFallbackReason.INIT_FAILED -> "驱动初始化失败"
                    GpuFallbackReason.QEMU_DEVICE_MODEL_UNSUPPORTED -> "QEMU 设备模型不支持"
                    GpuFallbackReason.NONE -> "原因未知"
                }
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
                verdict?.state() == Uml.RuntimeState.ACTIVE && verdict.hardwareAccelerated() &&
                    verdict.tier().isHardwareAccelerated && !Uml.isSoftwareRendererToken(verdict.renderer()) ->
                    verdict.statusBadgeText()
                verdict?.state() == Uml.RuntimeState.DISABLED -> "${Uml.BADGE_LLVMPIPE_FALLBACK}（已手动关闭）"
                verdict?.state() == Uml.RuntimeState.FALLBACK -> fallback(verdict.fallbackReason())
                !available -> fallback(assessment?.fallbackReason())
                else -> "宿主预检通过，实际加速需由 Linux 图形探测确认。"
            }
            return InstanceGraphicsOption(Uml.TOGGLE_LABEL, available, detail)
        }

        private fun fallback(reason: String?): String {
            val message = when (reason) {
                Uml.FALLBACK_REASON_QA_CHANNEL_REQUIRED -> "需 4 KB QA 隔离通道"
                Uml.FALLBACK_REASON_FULL_PROFILE_REQUIRED -> "需使用 UML 完整档"
                Uml.FALLBACK_REASON_BACKEND_NOT_BUNDLED -> "宿主 Vulkan 加速组件未打包"
                Uml.FALLBACK_REASON_CPU_SOFTWARE_RENDERER_REJECTED -> "检测到 CPU 软件渲染"
                Uml.FALLBACK_REASON_USER_DISABLED -> "已手动关闭"
                Uml.FALLBACK_REASON_PENDING_GUEST_PROBE -> "等待 Linux 图形探测回执"
                Uml.FALLBACK_REASON_HOST_VULKAN_UNAVAILABLE, "", null -> "宿主 Vulkan 预检未就绪"
                else -> "运行时已回退"
            }
            return "${Uml.BADGE_LLVMPIPE_FALLBACK}（$message）"
        }
    }
}
