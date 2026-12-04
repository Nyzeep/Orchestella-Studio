package io.github.nyzeep.orchestella.runtime.contract;

import java.util.EnumSet;

/** Public strategy-neutral capability-matrix behavior. */
public final class FullLinuxContractTest {
    public static void main(String[] arguments) {
        exposesSoftwareVirtualizationBadgeAsData();
        refusesAnIncompleteBaselineMatrix();
        exposesRfbGraphicsCapabilityAndBadges();
        exposesUserModeKernelBaselineAndRejectsUnsupportedCapabilities();
    }

    private static void exposesSoftwareVirtualizationBadgeAsData() {
        FullLinuxContract.CapabilityMatrix matrix =
                FullLinuxContract.CapabilityMatrix.softwareVirtualizationBaseline();

        assertEquals(
                FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
                matrix.executionStrategy(),
                "selected strategy");
        assertEquals("QEMU 软件模拟", matrix.performanceBadge(), "honest performance badge");
        assertTrue(matrix.supports(FullLinuxContract.Capability.TERMINAL), "terminal capability");
        assertTrue(matrix.supports(FullLinuxContract.Capability.BRIDGE_HANDSHAKE), "bridge capability");
        assertFalse(matrix.supports(FullLinuxContract.Capability.HARDWARE_ACCELERATION), "no false hardware claim");
        assertFalse(matrix.supports(FullLinuxContract.Capability.GRAPHICS_RFB), "no default graphics in baseline");
        assertEquals("无图形通道", matrix.graphicsBadge(), "no graphics badge");
    }

    private static void exposesRfbGraphicsCapabilityAndBadges() {
        FullLinuxContract.CapabilityMatrix softwareGraphics =
                FullLinuxContract.CapabilityMatrix.softwareVirtualizationWithGraphics();
        assertTrue(softwareGraphics.supports(FullLinuxContract.Capability.GRAPHICS_RFB), "software RFB support");
        assertFalse(softwareGraphics.supports(FullLinuxContract.Capability.GRAPHICS_WAYLAND),
                "the QEMU display path is RFB, not Wayland");
        assertEquals("RFB 显示（本地套接字）", softwareGraphics.graphicsBadge(), "software graphics badge");

        FullLinuxContract.CapabilityMatrix hardwareGraphics =
                FullLinuxContract.CapabilityMatrix.hardwareVirtualizationWithGraphics();
        assertTrue(hardwareGraphics.supports(FullLinuxContract.Capability.GRAPHICS_RFB), "hardware RFB support");
        assertTrue(hardwareGraphics.supports(FullLinuxContract.Capability.HARDWARE_ACCELERATION), "hardware acceleration");
        assertEquals("RFB 显示（vsock CPU 拷贝）", hardwareGraphics.graphicsBadge(), "hardware graphics badge");
    }

    private static void refusesAnIncompleteBaselineMatrix() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new FullLinuxContract.CapabilityMatrix(
                                FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
                                EnumSet.of(FullLinuxContract.Capability.TERMINAL)),
                "software baseline requires its normal-path capabilities");
    }

    private static void exposesUserModeKernelBaselineAndRejectsUnsupportedCapabilities() {
        FullLinuxContract.CapabilityMatrix umlBaseline =
                FullLinuxContract.CapabilityMatrix.userModeKernelBaseline();
        assertEquals(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                umlBaseline.executionStrategy(),
                "UML strategy");
        assertEquals("UML 独立内核", umlBaseline.performanceBadge(), "UML performance badge");
        assertEquals("无图形通道", umlBaseline.graphicsBadge(), "UML graphics badge");
        assertEquals("无音频输出", umlBaseline.audioBadge(), "UML audio badge");
        assertEquals("无剪贴板同步", umlBaseline.clipboardBadge(), "UML clipboard badge");
        for (FullLinuxContract.Capability capability : FullLinuxContract.Capability.values()) {
            assertFalse(umlBaseline.supports(capability), "unverified capability must stay off: " + capability);
        }

        assertThrows(
                IllegalArgumentException.class,
                () -> new FullLinuxContract.CapabilityMatrix(
                        FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                        EnumSet.of(FullLinuxContract.Capability.HARDWARE_ACCELERATION)),
                "UML cannot claim hardware acceleration");

        FullLinuxContract.CapabilityMatrix umlWithRfb = new FullLinuxContract.CapabilityMatrix(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                EnumSet.of(FullLinuxContract.Capability.GRAPHICS_RFB));
        assertTrue(umlWithRfb.supportsRfbDisplay(), "UML structurally allows verified RFB display");
        assertFalse(umlWithRfb.supports(FullLinuxContract.Capability.GRAPHICS_WAYLAND),
                "UML RFB never claims Wayland");
        assertEquals("RFB 显示（UML 私有回环）", umlWithRfb.graphicsBadge(), "UML RFB graphics badge");

        assertThrows(
                IllegalArgumentException.class,
                () -> new FullLinuxContract.CapabilityMatrix(
                        FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                        EnumSet.of(FullLinuxContract.Capability.GRAPHICS_WAYLAND)),
                "UML cannot claim unsupported Wayland graphics capability");

        assertThrows(
                IllegalArgumentException.class,
                () -> new FullLinuxContract.CapabilityMatrix(
                        FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                        EnumSet.of(FullLinuxContract.Capability.AUDIO_OUTPUT)),
                "UML cannot claim unsupported audio capability");
    }

    private static void assertTrue(boolean condition, String description) {
        if (!condition) {
            throw new AssertionError(description);
        }
    }

    private static void assertFalse(boolean condition, String description) {
        assertTrue(!condition, description);
    }

    private static void assertEquals(Object expected, Object actual, String description) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(description + ": expected=" + expected + ", actual=" + actual);
        }
    }

    private static <T extends Throwable> T assertThrows(
            Class<T> type, ThrowingRunnable operation, String description) {
        try {
            operation.run();
        } catch (Throwable throwable) {
            if (type.isInstance(throwable)) {
                return type.cast(throwable);
            }
            throw new AssertionError(description + ": unexpected exception", throwable);
        }
        throw new AssertionError(description + ": expected exception " + type.getName());
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run();
    }
}
