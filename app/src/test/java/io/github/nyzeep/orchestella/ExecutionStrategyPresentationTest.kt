package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuRuntimeReceipt
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.CapabilityMatrix
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.contract.SessionCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ExecutionStrategyPresentationTest {
    @Test
    fun umlProfilesHaveDistinctEngineLabelsAndTerminalOnlyCapabilities() {
        val full = ExecutionStrategyPresentation.forStrategy(ExecutionStrategy.USER_MODE_KERNEL, "full-smp-arm64")
        assertEquals("UML 独立内核（完整档 SMP）", full.label)
        assertEquals("UML 独立内核", full.compactLabel)
        assertEquals("纯终端", full.graphicsLabel)

        val fast = ExecutionStrategyPresentation.forStrategy(ExecutionStrategy.USER_MODE_KERNEL, "fast-up-arm64")
        assertEquals("UML 独立内核（快启档）", fast.label)
        assertEquals("UML 快启", fast.compactLabel)
        assertEquals("纯终端", fast.graphicsLabel)

        val unrecognized = ExecutionStrategyPresentation.forStrategy(ExecutionStrategy.USER_MODE_KERNEL, "future")
        assertEquals("UML 独立内核", unrecognized.label)
        assertNull(unrecognized.kernelProfile)
    }

    @Test
    fun guestGpuAndDisplayCapabilitiesDriveGraphicsLabelsIndependentlyOfTheEngine() {
        val qemu = ExecutionStrategyPresentation.forStrategy(
            ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
            matrix = CapabilityMatrix.softwareVirtualizationWithGraphics(),
        )
        assertEquals("QEMU 软件模拟", qemu.label)
        assertEquals("QEMU 模拟", qemu.compactLabel)
        assertEquals("2D 软件渲染", qemu.graphicsLabel)

        val avf = ExecutionStrategyPresentation.forStrategy(ExecutionStrategy.HARDWARE_VIRTUALIZATION)
        assertEquals("AVF 硬件虚拟化", avf.label)
        assertEquals("AVF 硬件", avf.compactLabel)
        assertEquals("纯终端", avf.graphicsLabel)

        val verifiedGpu = CapabilityMatrix.from(
            SessionCapabilities.builder(ExecutionStrategy.SOFTWARE_VIRTUALIZATION)
                .terminal(true)
                .bridge(true)
                .display(SessionCapabilities.DisplayTransport.RFB)
                .gpuAcceleration(true)
                .build(),
        )
        val withGpu = ExecutionStrategyPresentation.forStrategy(
            ExecutionStrategy.SOFTWARE_VIRTUALIZATION, matrix = verifiedGpu,
        )
        assertEquals("QEMU 软件模拟", withGpu.label)
        assertEquals("GPU 硬件加速", withGpu.graphicsLabel)
    }

    @Test
    fun runningUmlCanReportItsResolvedProfileWithoutPersistedMetadata() {
        val session = PresentationSession(CapabilityMatrix.userModeKernelBaseline(), "full-smp-arm64")
        val identity = ExecutionStrategyPresentation.forInstance(null, session)

        assertEquals("UML 独立内核（完整档 SMP）", identity.label)
        assertEquals("full-smp-arm64", identity.kernelProfile)
    }

    @Test
    fun umlGpuRuntimeVerdictProjectsVulkanZinkBasic3dAndHonestFallback() {
        val preLaunch = UmlGpuCapabilityEvaluator.evaluatePreLaunch(
            true,
            true,
            true,
            "vulkan-zink",
            true,
            "Adreno Vulkan 1.3",
        )
        val vulkanZinkReceipt = UmlGpuRuntimeReceipt(
            "vulkan-zink",
            "4.5",
            "1.3.275",
            true,
            UmlGpuCapabilityEvaluator.FALLBACK_REASON_NONE,
            true,
            true,
        )
        val vulkanZinkVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(preLaunch, true, vulkanZinkReceipt)
        val vulkanIdentity = ExecutionStrategyPresentation.forStrategy(
            ExecutionStrategy.USER_MODE_KERNEL,
            "full-smp-arm64",
            CapabilityMatrix.userModeKernelBaseline(),
            vulkanZinkVerdict,
        )
        assertEquals("GPU 硬件加速 (Vulkan/Zink)", vulkanIdentity.graphicsLabel)

        val basic3dReceipt = UmlGpuRuntimeReceipt(
            "basic-3d",
            "3.2",
            "1.1.0",
            true,
            UmlGpuCapabilityEvaluator.FALLBACK_REASON_NONE,
            false,
            false,
        )
        val basic3dVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(preLaunch, true, basic3dReceipt)
        val basic3dIdentity = ExecutionStrategyPresentation.forStrategy(
            ExecutionStrategy.USER_MODE_KERNEL,
            "full-smp-arm64",
            CapabilityMatrix.userModeKernelBaseline(),
            basic3dVerdict,
        )
        assertEquals("GPU 硬件加速 (Vulkan/Zink 基础 3D)", basic3dIdentity.graphicsLabel)

        val forgedLavapipeReceipt = UmlGpuRuntimeReceipt(
            "lavapipe",
            "4.5",
            "1.3.0",
            true,
            UmlGpuCapabilityEvaluator.FALLBACK_REASON_NONE,
            true,
            true,
        )
        val lavapipeVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(preLaunch, true, forgedLavapipeReceipt)
        val fallbackSession = PresentationSession(
            CapabilityMatrix.userModeKernelBaseline(),
            "full-smp-arm64",
            lavapipeVerdict,
        )
        val fallbackIdentity = ExecutionStrategyPresentation.forInstance(null, fallbackSession)
        assertEquals("2D 回退 (llvmpipe)", fallbackIdentity.graphicsLabel)
        assertFalse(fallbackIdentity.graphicsLabel.orEmpty().contains("GPU 硬件加速"))

        val disabledVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(preLaunch, false, vulkanZinkReceipt)
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.DISABLED, disabledVerdict.state())
        val disabledIdentity = ExecutionStrategyPresentation.forStrategy(
            ExecutionStrategy.USER_MODE_KERNEL,
            "full-smp-arm64",
            CapabilityMatrix.userModeKernelBaseline(),
            disabledVerdict,
        )
        assertEquals("2D 回退 (llvmpipe)", disabledIdentity.graphicsLabel)
        assertFalse(disabledIdentity.graphicsLabel.orEmpty().contains("GPU 硬件加速"))

        val preLaunchIdentity = ExecutionStrategyPresentation.forStrategy(
            ExecutionStrategy.USER_MODE_KERNEL,
            "full-smp-arm64",
            CapabilityMatrix.userModeKernelBaseline(),
            umlGpuAssessment = preLaunch,
        )
        assertEquals("GPU 硬件加速 (Vulkan/Zink)", preLaunchIdentity.graphicsLabel)

        val fastProfilePreLaunch = ExecutionStrategyPresentation.forStrategy(
            ExecutionStrategy.USER_MODE_KERNEL,
            "fast-up-arm64",
            CapabilityMatrix.userModeKernelBaseline(),
            umlGpuAssessment = preLaunch,
        )
        assertEquals("纯终端", fastProfilePreLaunch.graphicsLabel)
    }
}

internal class PresentationSession @JvmOverloads constructor(
    private val capabilities: CapabilityMatrix,
    private val profile: String? = null,
    private val umlGpuVerdict: UmlGpuCapabilityEvaluator.RuntimeVerdict? = null,
    private val liveDisplayStatus: String = "显示数据面不可用",
) : ExecutionSession {
    override fun capabilityMatrix(): CapabilityMatrix = capabilities
    override fun kernelProfile(): String? = profile
    override fun umlGpuRuntimeVerdict(): UmlGpuCapabilityEvaluator.RuntimeVerdict? = umlGpuVerdict
    override fun displayStatus(): String = liveDisplayStatus
    override fun waitFor(): Int = error("presentation does not wait on a session")
    override fun terminalInput() = error("presentation does not use terminal streams")
    override fun terminalOutput() = error("presentation does not use terminal streams")
    override fun controlInput() = error("presentation does not use control streams")
    override fun controlOutput() = error("presentation does not use control streams")
    override fun close() = Unit
}
