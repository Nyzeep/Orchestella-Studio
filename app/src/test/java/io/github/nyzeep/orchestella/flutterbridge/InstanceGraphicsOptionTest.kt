package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator as Uml
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuRuntimeReceipt
import io.github.nyzeep.orchestella.runtime.engineqemu.GpuAccelerationStatus as Session
import io.github.nyzeep.orchestella.runtime.engineqemu.GpuFallbackReason as Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The same projection supplies the Flutter switch, including the live reason and enabled state. */
class InstanceGraphicsOptionTest {
    @Test fun qemuRequiresBothTheNativeDriverAndDeviceModelEvenWhenDisabledAtLaunch() {
        for (session in listOf(null, Session.disabled())) {
            for (driver in listOf(false, true)) for (model in listOf(false, true)) {
                val option = InstanceGraphicsOption.qemu(driver, model, session)
                assertEquals(driver && model, option.available)
                assertTrue(option.detail.contains(when {
                    !driver -> "VirGL 驱动不可用"
                    !model -> "未确认 QEMU 支持 3D 设备模型"
                    else -> "检测到 VirGL 驱动和 QEMU 3D 设备模型"
                }))
            }
        }
    }

    @Test fun qemuActiveReportsWiringWithoutPromisingVerifiedAcceleration() {
        val option = InstanceGraphicsOption.qemu(false, false, Session.active(1024))
        assertFalse(option.available)
        assertEquals("VirGL 设备已接线，实际 3D 渲染未验证", option.detail)
    }

    @Test fun qemuLiveFallbackWinsAndOnlyAnInitFailureCanBeRetriedWithBothPrerequisites() {
        for ((reason, text) in mapOf(
            Reason.INIT_FAILED to "驱动初始化失败",
            Reason.NATIVE_UNAVAILABLE to "驱动未打包",
            Reason.QEMU_DEVICE_MODEL_UNSUPPORTED to "QEMU 设备模型不支持",
        )) {
            val session = Session.fallback(reason, -1, 1024)
            for (model in listOf(true, false)) {
                val option = InstanceGraphicsOption.qemu(true, model, session)
                assertEquals("当前会话使用 2D 渲染 · $text", option.detail)
                assertEquals(model && reason == Reason.INIT_FAILED, option.available)
            }
        }
    }

    private val assessment = Uml.evaluatePreLaunch(true, true, true, "vulkan-zink", true, "Host Vulkan")

    @Test fun desktopSeparatesClientRenderingFromPixmanAndOmitsUntrustedGuestFields() {
        val active = Uml.evaluateRuntime(assessment, true, UmlGpuRuntimeReceipt(
            "vulkan-zink", "4.5", "1.3.0", true, "", true, true,
        ))
        val mixed = InstanceGraphicsOption.umlDesktop(active, true, true, true)
        assertTrue(mixed.contains("应用渲染 · GPU 硬件加速"))
        assertTrue(mixed.contains("桌面合成 · Pixman（CPU）"))
        val blended = InstanceGraphicsOption.umlDesktop(active, true, true, true, 3)
        assertTrue(blended.contains("宿主 Vulkan 已混合透明图层 3 次"))
        assertTrue(blended.contains("其余由 Pixman 处理"))
        assertFalse(InstanceGraphicsOption.umlDesktop(active, true, true, false, 3).contains("透明图层"))
        assertFalse(InstanceGraphicsOption.umlDesktop(null, true, true, true, 3).contains("透明图层"))
        assertFalse(InstanceGraphicsOption.umlDesktop(active, false, true, false).contains("GPU 硬件加速"))
        assertFalse(InstanceGraphicsOption.umlDesktop(active, true, false, false).contains("GPU 硬件加速"))
        assertFalse(InstanceGraphicsOption.uml(null, active).detail.contains("GPU 硬件加速"))
        val pending = Uml.evaluateRuntime(assessment, true, null)
        assertTrue(InstanceGraphicsOption.umlDesktop(pending, true, true, false).contains("尚未收到"))
        for (reason in listOf("HOST_SUPERVISOR_FALLBACK", "cpu-vulkan-rejected", "private-guest-field")) {
            val fallback = Uml.evaluateRuntime(assessment, true, UmlGpuRuntimeReceipt.softwareFallback(
                "llvmpipe (private-renderer)", reason,
            ))
            val text = InstanceGraphicsOption.umlDesktop(fallback, true, true, false)
            assertTrue(text.contains("2D 回退"))
            assertFalse(text.contains("private"))
            assertFalse(text.contains(reason))
        }
        assertTrue(InstanceGraphicsOption.qemuDesktop(Session.active(1024)).contains("未验证"))
        assertTrue(InstanceGraphicsOption.qemuDesktop(Session.disabled()).contains("未启用 VirGL"))
    }

    @Test fun umlHostProbeIsIndependentOfQemuAndDoesNotClaimLiveAcceleration() {
        val option = InstanceGraphicsOption.uml(assessment, null)
        assertTrue(option.available)
        assertEquals(Uml.TOGGLE_LABEL, option.title)
        assertTrue(option.detail.contains("预检通过"))
        assertFalse(option.detail.contains("GPU 硬件加速"))
        assertFalse(InstanceGraphicsOption.uml(null, null).available)
        val unavailable = Uml.evaluatePreLaunch(true, true, true, "unavailable", false, "No Vulkan ICD")
        assertFalse(InstanceGraphicsOption.uml(unavailable, null).available)
        assertTrue(InstanceGraphicsOption.uml(unavailable, null).detail.contains("2D 回退"))
    }

    @Test fun umlUsesTheGuestTierAndRejectsSoftwareRenderersEvenWithPositiveFlags() {
        fun render(renderer: String, gl: String, vk: String, full: Boolean) = InstanceGraphicsOption.uml(
            assessment,
            Uml.evaluateRuntime(assessment, true, UmlGpuRuntimeReceipt(
                renderer, gl, vk, true, Uml.FALLBACK_REASON_NONE, full, full,
            )),
        )
        assertEquals("GPU 硬件加速 (Vulkan/Zink 基础 3D)", render("basic-3d", "3.2", "1.1.0", false).detail)
        for (renderer in listOf("lavapipe", "llvmpipe")) {
            val option = render(renderer, "4.5", "1.3.0", true)
            assertTrue(option.detail.contains("2D 回退 (llvmpipe)"))
            assertFalse(option.detail.contains("GPU 硬件加速"))
        }
        val disabled = InstanceGraphicsOption.uml(assessment, Uml.evaluateRuntime(assessment, false, null))
        assertTrue(disabled.detail.contains("已手动关闭"))
    }
}
