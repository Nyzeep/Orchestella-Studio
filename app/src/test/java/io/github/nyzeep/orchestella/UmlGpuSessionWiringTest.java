package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuRuntimeReceipt;
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlEphemeralRootFixture;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuBackendSupervisor;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlLaunchSpec;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlProcessFactory;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlProcessHandle;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlRootReservationRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPOutputStream;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * W04-08 unit tests for UmlInstanceLauncher GPU toggle propagation into UmlLaunchSpec
 * and live UmlInstanceLauncher.Session GPU runtime receipt evaluation.
 */
public final class UmlGpuSessionWiringTest {
    private static final String TOKEN =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Rule public final TemporaryFolder tmp = new TemporaryFolder();

    private final List<String> cleanupInstanceIds = new ArrayList<>();

    @After
    public void tearDown() {
        for (String id : cleanupInstanceIds) {
            ExecutionSession session = ExecutionSessionRegistry.get(id);
            if (session != null) {
                try {
                    session.close();
                } catch (Exception ignored) {
                }
            }
            ExecutionSessionRegistry.unregister(id);
        }
        cleanupInstanceIds.clear();
    }

    @Test
    public void launcherPropagatesGpuToggleAndPreflightIntoSpecAndSessionVerdict() throws Exception {
        File nativeDir = tmp.newFolder("native-lib");
        Files.write(new File(nativeDir, "libuml_kernel.so").toPath(), "k".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(nativeDir, "libuml_stub.so").toPath(), "s".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(nativeDir, "libuml_kernel_full.so").toPath(), "kf".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(nativeDir, "libuml_stub_full.so").toPath(), "sf".getBytes(StandardCharsets.UTF_8));
        File filesDir = tmp.newFolder("files");

        UmlGpuCapabilityEvaluator.Assessment vulkanReady =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                        true, true, true, "vulkan-zink", true, "Adreno Vulkan 1.3");
        List<UmlLaunchSpec> capturedSpecs = new ArrayList<>();
        AtomicLong clockNs = new AtomicLong(1_000_000L);
        UmlRootReservationRegistry reservations = new UmlRootReservationRegistry();

        UmlInstanceLauncher enabledLauncher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                recordingFactory(capturedSpecs),
                reservations,
                minimalTarSource(),
                clockNs::get,
                100L,
                200L,
                200L,
                (qa, profile) -> vulkanReady,
                () -> UmlGpuBackendSupervisor.State.RUNNING);

        String enabledId = "uml-gpu-on";
        cleanupInstanceIds.add(enabledId);
        Path rootVolOn = filesDir.toPath().resolve("on.raw");
        Files.createFile(rootVolOn);
        VmHardwareConfig gpuOnConfig = VmHardwareConfig.builder()
                .cpuCores(2)
                .ramMegabytes(1024)
                .diskCapacityBytes(VmHardwareConfig.MIN_DISK_CAPACITY_BYTES)
                .gpuAccelerationEnabled(true)
                .build();

        ExecutionSession sessionOn = enabledLauncher.launch(new InstanceStrategyLauncher.LaunchParameters(
                enabledId,
                TOKEN,
                "alpine-minirootfs.tar.gz",
                rootVolOn.toString(),
                filesDir.toPath().resolve("rt-on").toString(),
                filesDir.toPath().resolve("inputs").toString(),
                null,
                gpuOnConfig));

        assertEquals(1, capturedSpecs.size());
        UmlLaunchSpec specOn = capturedSpecs.get(0);
        assertTrue(specOn.gpuAccelerationEnabled());
        assertTrue(specOn.argv().contains(UmlLaunchSpec.KERNEL_ARG_GPU_ENABLED));
        assertFalse(specOn.environment().containsKey(UmlLaunchSpec.ENV_GPU_DISABLED));

        // Before Guest probe arrives, verdict must stay PENDING_GUEST_PROBE (never ACTIVE!).
        assertNotNull(sessionOn.umlGpuRuntimeVerdict());
        assertEquals(
                UmlGpuCapabilityEvaluator.RuntimeState.PENDING_GUEST_PROBE,
                sessionOn.umlGpuRuntimeVerdict().state());
        assertFalse(sessionOn.umlGpuRuntimeVerdict().hardwareAccelerated());

        // Verified Vulkan/Zink receipt upgrades verdict to ACTIVE.
        sessionOn.updateUmlGpuRuntimeReceipt(new UmlGpuRuntimeReceipt(
                "vulkan-zink", "4.5", "1.3.275", true, "", true, true));
        assertEquals(
                UmlGpuCapabilityEvaluator.RuntimeState.ACTIVE,
                sessionOn.umlGpuRuntimeVerdict().state());
        assertTrue(sessionOn.umlGpuRuntimeVerdict().hardwareAccelerated());
        assertEquals("GPU 硬件加速 (Vulkan/Zink)", sessionOn.umlGpuRuntimeVerdict().statusBadgeText());

        // Forged lavapipe receipt downgrades verdict fail-closed to FALLBACK.
        sessionOn.updateUmlGpuRuntimeReceipt(new UmlGpuRuntimeReceipt(
                "lavapipe", "4.5", "1.3.0", true, "NONE", true, true));
        assertEquals(
                UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK,
                sessionOn.umlGpuRuntimeVerdict().state());
        assertFalse(sessionOn.umlGpuRuntimeVerdict().hardwareAccelerated());
        assertEquals("2D 回退 (llvmpipe)", sessionOn.umlGpuRuntimeVerdict().statusBadgeText());

        // User GPU toggle OFF must emit orchestella.gpu=0 AND ORCHESTELLA_GPU_DISABLED=1
        // and keep session verdict DISABLED even if a guest receipt arrives.
        String disabledId = "uml-gpu-off";
        cleanupInstanceIds.add(disabledId);
        Path rootVolOff = filesDir.toPath().resolve("off.raw");
        Files.createFile(rootVolOff);
        VmHardwareConfig gpuOffConfig = VmHardwareConfig.builder()
                .cpuCores(2)
                .ramMegabytes(1024)
                .diskCapacityBytes(VmHardwareConfig.MIN_DISK_CAPACITY_BYTES)
                .gpuAccelerationEnabled(false)
                .build();

        ExecutionSession sessionOff = enabledLauncher.launch(new InstanceStrategyLauncher.LaunchParameters(
                disabledId,
                TOKEN,
                "alpine-minirootfs.tar.gz",
                rootVolOff.toString(),
                filesDir.toPath().resolve("rt-off").toString(),
                filesDir.toPath().resolve("inputs").toString(),
                null,
                gpuOffConfig));

        assertEquals(2, capturedSpecs.size());
        UmlLaunchSpec specOff = capturedSpecs.get(1);
        assertFalse(specOff.gpuAccelerationEnabled());
        assertTrue(specOff.argv().contains(UmlLaunchSpec.KERNEL_ARG_GPU_DISABLED));
        assertEquals("1", specOff.environment().get(UmlLaunchSpec.ENV_GPU_DISABLED));
        assertEquals(
                UmlGpuCapabilityEvaluator.RuntimeState.DISABLED,
                sessionOff.umlGpuRuntimeVerdict().state());
        assertFalse(sessionOff.umlGpuRuntimeVerdict().hardwareAccelerated());

        sessionOff.updateUmlGpuRuntimeReceipt(new UmlGpuRuntimeReceipt(
                "vulkan-zink", "4.5", "1.3.275", true, "", true, true));
        assertEquals(
                UmlGpuCapabilityEvaluator.RuntimeState.DISABLED,
                sessionOff.umlGpuRuntimeVerdict().state());
        assertFalse(sessionOff.umlGpuRuntimeVerdict().hardwareAccelerated());
    }

    @Test
    public void launcherFailsClosedWhenHostSupervisorNotRunningOrPreflightUnavailable() throws Exception {
        File nativeDir = tmp.newFolder("native-lib-fc");
        Files.write(new File(nativeDir, "libuml_kernel.so").toPath(), "k".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(nativeDir, "libuml_stub.so").toPath(), "s".getBytes(StandardCharsets.UTF_8));
        File filesDir = tmp.newFolder("files-fc");

        UmlGpuCapabilityEvaluator.Assessment vulkanReady =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                        true, true, true, "vulkan-zink", true, "Adreno Vulkan 1.3");
        List<UmlLaunchSpec> capturedSpecs = new ArrayList<>();
        AtomicLong clockNs = new AtomicLong(1_000_000L);
        UmlRootReservationRegistry reservations = new UmlRootReservationRegistry();

        UmlInstanceLauncher supervisorDownLauncher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                recordingFactory(capturedSpecs),
                reservations,
                minimalTarSource(),
                clockNs::get,
                100L,
                200L,
                200L,
                (qa, profile) -> vulkanReady,
                () -> UmlGpuBackendSupervisor.State.FALLBACK);

        String id = "uml-gpu-supervisor-fallback";
        cleanupInstanceIds.add(id);
        Path rootVol = filesDir.toPath().resolve("fc.raw");
        Files.createFile(rootVol);
        VmHardwareConfig gpuOnConfig = VmHardwareConfig.builder()
                .cpuCores(2)
                .ramMegabytes(1024)
                .diskCapacityBytes(VmHardwareConfig.MIN_DISK_CAPACITY_BYTES)
                .gpuAccelerationEnabled(true)
                .build();

        ExecutionSession session = supervisorDownLauncher.launch(new InstanceStrategyLauncher.LaunchParameters(
                id,
                TOKEN,
                "alpine-minirootfs.tar.gz",
                rootVol.toString(),
                filesDir.toPath().resolve("rt-fc").toString(),
                filesDir.toPath().resolve("inputs").toString(),
                null,
                gpuOnConfig));

        assertEquals(1, capturedSpecs.size());
        assertFalse(capturedSpecs.get(0).gpuAccelerationEnabled());
        assertTrue(capturedSpecs.get(0).argv().contains(UmlLaunchSpec.KERNEL_ARG_GPU_DISABLED));
        assertEquals("1", capturedSpecs.get(0).environment().get(UmlLaunchSpec.ENV_GPU_DISABLED));
        assertEquals(
                UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK,
                session.umlGpuRuntimeVerdict().state());
        assertFalse(session.umlGpuRuntimeVerdict().hardwareAccelerated());
    }

    private static UmlProcessFactory recordingFactory(List<UmlLaunchSpec> captured) {
        return (spec, cols, rows) -> {
            captured.add(spec);
            return new FakeUmlProcessHandle(1000L + captured.size());
        };
    }

    private static UmlEphemeralRootFixture.TarSource minimalTarSource() throws IOException {
        byte[] tarGz = buildMinimalTarGz();
        return () -> new ByteArrayInputStream(tarGz);
    }

    private static byte[] buildMinimalTarGz() throws IOException {
        ByteArrayOutputStream tar = new ByteArrayOutputStream();
        byte[] header = new byte[512];
        byte[] name = "bin/sh".getBytes(StandardCharsets.UTF_8);
        System.arraycopy(name, 0, header, 0, name.length);
        writeOctal(header, 100, 8, 0755);
        writeOctal(header, 108, 8, 0);
        writeOctal(header, 116, 8, 0);
        writeOctal(header, 124, 12, 0);
        writeOctal(header, 136, 12, 0);
        for (int i = 148; i < 156; i++) header[i] = ' ';
        header[156] = '0';
        System.arraycopy("ustar\0".getBytes(StandardCharsets.US_ASCII), 0, header, 257, 6);
        header[263] = '0';
        header[264] = '0';
        int sum = 0;
        for (byte b : header) sum += (b & 0xFF);
        writeOctal(header, 148, 8, sum);
        tar.write(header);
        tar.write(new byte[1024]);
        ByteArrayOutputStream gzOut = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(gzOut)) {
            gz.write(tar.toByteArray());
        }
        return gzOut.toByteArray();
    }

    private static void writeOctal(byte[] buf, int off, int len, long value) {
        String s = Long.toOctalString(value);
        int pad = len - 1 - s.length();
        for (int i = 0; i < pad; i++) buf[off + i] = '0';
        for (int i = 0; i < s.length(); i++) buf[off + pad + i] = (byte) s.charAt(i);
        buf[off + len - 1] = 0;
    }

    private static final class FakeUmlProcessHandle implements UmlProcessHandle {
        private final long pid;
        private final AtomicBoolean alive = new AtomicBoolean(true);

        FakeUmlProcessHandle(long pid) {
            this.pid = pid;
        }

        @Override public long pid() { return pid; }
        @Override public boolean isAlive() { return alive.get(); }
        @Override public int waitFor() { alive.set(false); return 0; }
        @Override public boolean waitFor(long timeout, TimeUnit unit) { alive.set(false); return true; }
        @Override public void destroy() { alive.set(false); }
        @Override public void destroyForcibly() { alive.set(false); }
        @Override public OutputStream terminalInput() { return new ByteArrayOutputStream(); }
        @Override public InputStream terminalOutput() { return new ByteArrayInputStream(new byte[0]); }
        @Override public OutputStream controlInput() { return new ByteArrayOutputStream(); }
        @Override public InputStream controlOutput() { return new ByteArrayInputStream(new byte[0]); }
        @Override public boolean resizeTerminal(int columns, int rows) { return true; }
        @Override public void closeChannels() {}
    }
}
