package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.capability.GpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.runtime.contract.StorageContract;
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig;
import io.github.nyzeep.orchestella.runtime.engineqemu.GpuAccelerationStatus;
import io.github.nyzeep.orchestella.runtime.engineqemu.GpuFallbackReason;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle;
import io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumSet;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Pure JVM unit tests for InstanceCardUiModel presentation mappings (Ticket 52 / AC-4).
 */
public final class InstanceCardUiModelTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-10-06T12:00:00Z"), ZoneOffset.UTC);

    private Path tempDir;
    private InstanceLifecycle.FileStore store;
    private InstanceLifecycle.Controller controller;

    @Before
    public void setUp() throws IOException {
        tempDir = Files.createTempDirectory("instance-card-test-");
        store = new InstanceLifecycle.FileStore(tempDir);
        controller = new InstanceLifecycle.Controller(store, FIXED_CLOCK);
    }

    @After
    public void tearDown() throws IOException {
        if (tempDir != null && Files.exists(tempDir)) {
            try (var s = Files.walk(tempDir)) {
                s.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {}
                });
            }
        }
    }

    @Test
    public void mapsRunningInstanceWithBreathingAndDisabledEditAndDelete() throws Exception {
        Path rootVol = tempDir.resolve("alpine-run.raw");
        Files.createFile(rootVol);

        VmHardwareConfig customConfig = VmHardwareConfig.builder()
                .cpuCores(4)
                .ramMegabytes(3072)
                .diskCapacityBytes(16L * 1024L * 1024L * 1024L)
                .gpuAccelerationEnabled(true)
                .build();

        InstanceLifecycle.Instance instance = controller.create(
                new InstanceLifecycle.DistroReference("alpine", "3.20"),
                rootVol,
                customConfig);

        controller.beginProvisioning(instance.id());
        controller.completeProvisioning(instance.id());
        instance = controller.start(instance.id());

        assertEquals(InstanceLifecycle.State.RUNNING, instance.state());

        InstanceCardUiModel model = InstanceCardUiModel.Companion.from(
                instance, true, null, FullLinuxContract.CapabilityMatrix.hardwareVirtualizationWithGraphics());

        assertEquals("Alpine", model.getDistroDisplayName());
        assertEquals("3.20", model.getDistroVersion());
        assertTrue("RUNNING state must have breathing animation enabled", model.isBreathing());
        assertTrue(model.getStateBadgeText().contains("运行中"));
        assertEquals("AVF 硬件虚拟化", model.getRuntimeIdentity().getLabel());
        assertEquals(R.color.status_running, model.getStateBadgeColorRes());

        // Safety assertions
        assertFalse("Cannot edit hardware config while running", model.getCanConfigureHardware());
        assertFalse("Cannot clone instance while running", model.getCanClone());
        assertFalse("Cannot delete instance while running", model.getCanDelete());
        assertFalse("Cannot launch an already running instance", model.getCanLaunch());
        assertTrue("Can open terminal while running", model.getCanOpenTerminal());
        assertTrue("Can launch desktop when supported and running", model.getCanLaunchDesktop());

        // Hardware formatting
        assertEquals(4, model.getCpuCores());
        assertEquals(3072, model.getRamMb());
        assertEquals(16, model.getDiskGb());
        assertFalse(model.getGpuEnabled());
        assertEquals("4 vCPU · 3072 MB · 16 GB", model.getHardwareSpecsText());

        assertEquals("运行中", model.getIpAddress());
        InstanceCardUiModel qemuModel = InstanceCardUiModel.Companion.from(
                instance, true, NetworkGatewayDaemon.GUEST_IP,
                FullLinuxContract.CapabilityMatrix.softwareVirtualizationBaseline());
        assertEquals(NetworkGatewayDaemon.GUEST_IP, qemuModel.getIpAddress());
    }

    @Test
    public void mapsStoppedInstanceWithActiveEditAndDeleteAndNoBreathing() throws Exception {
        Path rootVol = tempDir.resolve("debian-stop.raw");
        Files.createFile(rootVol);

        InstanceLifecycle.Instance instance = controller.create(
                new InstanceLifecycle.DistroReference("debian", "12"),
                rootVol);
        controller.beginProvisioning(instance.id());
        instance = controller.completeProvisioning(instance.id());

        assertEquals(InstanceLifecycle.State.STOPPED, instance.state());

        InstanceCardUiModel model = InstanceCardUiModel.Companion.from(instance);

        assertEquals("Debian", model.getDistroDisplayName());
        assertFalse("STOPPED state must not have breathing animation", model.isBreathing());
        assertEquals("■ 已停止", model.getStateBadgeText());
        assertEquals(R.color.status_stopped, model.getStateBadgeColorRes());

        assertTrue("Can edit hardware config when stopped", model.getCanConfigureHardware());
        assertTrue("Can clone instance when stopped", model.getCanClone());
        assertTrue("Can delete instance when stopped", model.getCanDelete());
        assertTrue("Can launch when stopped", model.getCanLaunch());
        assertFalse("Cannot open terminal when stopped", model.getCanOpenTerminal());
        assertFalse("Cannot launch desktop when stopped", model.getCanLaunchDesktop());
    }

    @Test
    public void showsFullSmpIdentityForAnOfflineUmlInstance() throws Exception {
        var disk = Files.createFile(tempDir.resolve("debian-uml.raw"));
        var created = controller.create(
                new InstanceLifecycle.DistroReference("debian", "13"),
                disk,
                VmHardwareConfig.defaultConfig(),
                InstanceUserConfig.defaultRoot(),
                ExecutionPolicyContract.InstanceExecutionIdentity.explicit(
                        FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                        StorageContract.RootVolumeFormat.RAW_SPARSE),
                "full-smp-arm64");
        controller.beginProvisioning(created.id());
        var stopped = controller.completeProvisioning(created.id());

        var card = InstanceCardUiModel.Companion.from(stopped);

        assertEquals("UML 独立内核（完整档 SMP）", card.getRuntimeIdentity().getLabel());
        assertEquals("纯终端", card.getRuntimeIdentity().getGraphicsLabel());
        assertFalse(card.getStateBadgeText().contains("QEMU"));
    }

    @Test
    public void keepsTheExplicitQemuIdentityAfterReloadingMetadata() throws Exception {
        var disk = Files.createFile(tempDir.resolve("debian-qemu.raw"));
        var created = controller.create(
                new InstanceLifecycle.DistroReference("debian", "13"),
                disk,
                VmHardwareConfig.defaultConfig(),
                InstanceUserConfig.defaultRoot(),
                ExecutionPolicyContract.InstanceExecutionIdentity.explicit(
                        FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
                        StorageContract.RootVolumeFormat.RAW_SPARSE));

        var card = InstanceCardUiModel.Companion.from(store.load(created.id()));

        assertEquals("QEMU 软件模拟", card.getRuntimeIdentity().getLabel());
        assertEquals("○ 已创建", card.getStateBadgeText());
    }

    @Test
    public void mapsCrashedInstanceWithDiagnosticBadge() throws Exception {
        Path rootVol = tempDir.resolve("alpine-crashed.raw");
        Files.createFile(rootVol);
        Path crashLog = tempDir.resolve("crash.log");
        Files.write(crashLog, "Fatal segfault in guest kernel\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        InstanceLifecycle.Instance instance = controller.create(
                new InstanceLifecycle.DistroReference("alpine", "3.20"),
                rootVol);
        controller.beginProvisioning(instance.id());
        controller.completeProvisioning(instance.id());
        controller.start(instance.id());

        InstanceLifecycle.CrashDiagnostic diagnostic = new InstanceLifecycle.CrashDiagnostic(
                FIXED_CLOCK.millis(),
                139,
                crashLog,
                "Segmentation fault"
        );
        instance = controller.recordAbnormalTermination(instance.id(), diagnostic);

        assertEquals(InstanceLifecycle.State.CRASHED, instance.state());

        InstanceCardUiModel model = InstanceCardUiModel.Companion.from(instance, true);

        assertFalse("CRASHED must not be breathing", model.isBreathing());
        assertTrue(model.getStateBadgeText().contains("异常终止"));
        assertTrue("CRASHED badge must advertise recovery or diagnostic guidance",
                model.getStateBadgeText().contains("重新启动"));
        assertEquals(R.color.status_crashed, model.getStateBadgeColorRes());
        assertTrue("Must indicate diagnostic available", model.getHasCrashDiagnostic());
        assertNotNull(model.getCrashDiagnostic());
        assertEquals(139, model.getCrashDiagnostic().exitCode());
        assertEquals("Segmentation fault", model.getCrashDiagnostic().message());

        assertTrue("DW-09: Can cold-restore launch crashed instance", model.getCanLaunch());
        assertTrue("Can delete crashed instance", model.getCanDelete());
        assertFalse("Cannot clone crashed instance", model.getCanClone());
        assertFalse("Cannot edit hardware directly on crashed instance", model.getCanConfigureHardware());
    }

    @Test
    public void missingHardwareDefaultsToGpuOff() throws Exception {
        Path rootVol = Files.createFile(tempDir.resolve("missing-hardware.raw"));
        InstanceLifecycle.Instance instance = controller.create(
                new InstanceLifecycle.DistroReference("alpine", "3.20"), rootVol);

        // The production store normalizes missing hardware before creating the instance.
        var hardwareConfig = InstanceLifecycle.Instance.class.getDeclaredField("hardwareConfig");
        hardwareConfig.setAccessible(true);
        hardwareConfig.set(instance, null);

        InstanceCardUiModel model = InstanceCardUiModel.Companion.from(instance);
        assertFalse(model.getGpuEnabled());
        assertEquals("2 vCPU · 2048 MB · 8 GB", model.getHardwareSpecsText());
    }

    @Test
    public void runningCardRequiresVerifiedGpuRenderingAndThePackagedPrerequisites() throws Exception {
        Path rootVol = Files.createFile(tempDir.resolve("gpu-session.raw"));
        InstanceLifecycle.Instance created = controller.create(
                new InstanceLifecycle.DistroReference("alpine", "3.20"), rootVol,
                VmHardwareConfig.defaultConfig(true));
        controller.beginProvisioning(created.id());
        controller.completeProvisioning(created.id());
        InstanceLifecycle.Instance running = controller.start(created.id());
        var supported = GpuCapabilityEvaluator.evaluate(true, true);
        var unsupported = GpuCapabilityEvaluator.evaluate(true, false);
        var baseline = FullLinuxContract.CapabilityMatrix.softwareVirtualizationBaseline();
        var capabilities = EnumSet.copyOf(baseline.capabilities());
        capabilities.add(FullLinuxContract.Capability.GPU_HARDWARE_ACCELERATION);
        var verified = new FullLinuxContract.CapabilityMatrix(
                baseline.executionStrategy(), capabilities);

        var active = GpuAccelerationStatus.active(1024);
        var fallback = GpuAccelerationStatus.fallback(
                GpuFallbackReason.QEMU_DEVICE_MODEL_UNSUPPORTED, 0, 1024);

        var wiringOnly = InstanceCardUiModel.Companion.from(
                running, false, null, baseline, active, supported);
        assertFalse(wiringOnly.getGpuEnabled());
        assertFalse(wiringOnly.getHardwareSpecsText().contains("GPU加速"));

        var incompatible = InstanceCardUiModel.Companion.from(
                running, false, null, verified, active, unsupported);
        assertFalse(incompatible.getGpuEnabled());
        assertFalse(incompatible.getHardwareSpecsText().contains("GPU加速"));

        var software = InstanceCardUiModel.Companion.from(
                running, false, null, verified, fallback, unsupported);
        assertFalse(software.getGpuEnabled());
        assertTrue(software.getHardwareSpecsText().endsWith(" · 2D 回退"));

        var accelerated = InstanceCardUiModel.Companion.from(
                running, false, null, verified, active, supported);
        assertTrue(accelerated.getGpuEnabled());
        assertTrue(accelerated.getHardwareSpecsText().endsWith(" · GPU加速"));
    }

    @Test
    public void mapsGpuDisabledHardwareSpecsProperly() throws Exception {
        Path rootVol = tempDir.resolve("alpine-nogpu.raw");
        Files.createFile(rootVol);

        VmHardwareConfig config = VmHardwareConfig.builder()
                .cpuCores(2)
                .ramMegabytes(2048)
                .diskCapacityBytes(8L * 1024L * 1024L * 1024L)
                .gpuAccelerationEnabled(false)
                .build();

        InstanceLifecycle.Instance instance = controller.create(
                new InstanceLifecycle.DistroReference("alpine", "3.20"),
                rootVol,
                config);

        InstanceCardUiModel model = InstanceCardUiModel.Companion.from(instance);
        assertFalse(model.getGpuEnabled());
        assertEquals("2 vCPU · 2048 MB · 8 GB", model.getHardwareSpecsText());
    }
}
