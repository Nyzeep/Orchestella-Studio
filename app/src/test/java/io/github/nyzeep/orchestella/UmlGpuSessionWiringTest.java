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
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuEndpointLayout;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuProcessFactory;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuProcessHandle;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuQuotaPolicy;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceBudget;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlLaunchSpec;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlProcessFactory;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlProcessHandle;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlRootReservationRegistry;
import io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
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

    @Test(timeout = 15000)
    public void realGpuSupervisorStagesCredsHostfsPropagatesCrashToCoordinatorAndCleansUp()
            throws Exception {
        verifyLiveTier("vulkan-zink-gl43", "1.3.275", UmlGpuCapabilityEvaluator.Tier.VULKAN_ZINK);
    }

    @Test(timeout = 15000)
    public void liveBasicTierCapsTheSessionEvenAfterStrongGuestReceipts() throws Exception {
        verifyLiveTier("basic-3d", "1.3.275", UmlGpuCapabilityEvaluator.Tier.BASIC_3D);
    }

    @Test(timeout = 15000)
    public void liveApiDowngradeAlsoCapsTheGuestProbeAndSession() throws Exception {
        verifyLiveTier("vulkan-zink-gl43", "1.1.128", UmlGpuCapabilityEvaluator.Tier.BASIC_3D);
    }

    private void verifyLiveTier(String reportedTier, String deviceApi, UmlGpuCapabilityEvaluator.Tier expected)
            throws Exception {
        File nativeDir = tmp.newFolder("native-lib-live-gpu");
        Files.write(new File(nativeDir, "libuml_kernel.so").toPath(), "k".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(nativeDir, "libuml_stub.so").toPath(), "s".getBytes(StandardCharsets.UTF_8));
        File vkHostBin = new File(nativeDir, UmlKernelAssets.GpuBackend.HOST_LIB_NAME);
        Files.write(vkHostBin.toPath(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
        vkHostBin.setExecutable(true);
        File filesDir = tmp.newFolder("files-live-gpu");

        UmlGpuCapabilityEvaluator.Assessment vulkanReady =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                        true, true, true, "vulkan-zink", true, "Adreno Vulkan 1.3");
        List<UmlLaunchSpec> capturedSpecs = new ArrayList<>();
        AtomicLong clockNs = new AtomicLong(1_000_000L);
        UmlRootReservationRegistry reservations = new UmlRootReservationRegistry();
        LoopbackEndpointRegistry endpoints = new LoopbackEndpointRegistry();
        UmlInstanceBudget budget = new UmlInstanceBudget(
                () -> new UmlInstanceBudget.HostMemorySnapshot(65536, 65536, false),
                () -> 0,
                UmlInstanceBudget.BudgetPolicy.defaults());
        AtomicReference<FakeGpuDaemonHandle> daemonHandleRef = new AtomicReference<>();
        AtomicInteger capturedPort = new AtomicInteger(-1);

        UmlGpuProcessFactory fakeGpuFactory = (argv, env, workingDir) -> {
            if (argv.contains("--probe")) {
                Path probeOut = Paths.get(argValue(argv, "--probe-out"));
                Files.write(
                        probeOut,
                        ("{\"available\":true,\"tier\":\"" + reportedTier + "\","
                                + "\"deviceName\":\"Adreno 740\",\"instanceApiVersion\":\"1.3.275\","
                                + "\"deviceApiVersion\":\"" + deviceApi + "\",\"deviceType\":\"INTEGRATED_GPU\","
                                + "\"quotaBytes\":" + argValue(argv, "--quota-bytes") + ",\"renderSmokePassed\":true}\n")
                                .getBytes(StandardCharsets.UTF_8));
                return FakeGpuDaemonHandle.exitedImmediately(41001L, 0);
            }
            int port = Integer.parseInt(argValue(argv, "--port"));
            capturedPort.set(port);
            Path readyFile = Paths.get(argValue(argv, "--ready-file"));
            long pid = 42002L;
            Files.write(
                    readyFile,
                    ("READY " + port + " " + pid + "\n").getBytes(StandardCharsets.UTF_8));
            FakeGpuDaemonHandle daemon = new FakeGpuDaemonHandle(pid);
            daemonHandleRef.set(daemon);
            return daemon;
        };

        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                recordingFactory(capturedSpecs),
                reservations,
                budget,
                endpoints,
                minimalTarSource(),
                clockNs::get,
                100L,
                200L,
                200L,
                (qa, profile) -> vulkanReady,
                fakeGpuFactory,
                () -> UmlGpuQuotaPolicy.forHostRamMb(8192, 4096),
                () -> true,
                credsDir -> {
                    Files.write(credsDir.resolve("libvulkan_orchestella.so"), bElfStub());
                    Files.write(
                            credsDir.resolve("orchestella_icd.json"),
                            ("{\"file_format_version\":\"1.0.0\",\"ICD\":{\"library_path\":\"/usr/local/lib/orchestella/libvulkan_orchestella.so\"}}\n")
                                    .getBytes(StandardCharsets.UTF_8));
                });

        String id = "uml-live-gpu-1";
        cleanupInstanceIds.add(id);
        Path rootVol = filesDir.toPath().resolve("live-gpu.raw");
        Files.createFile(rootVol);
        VmHardwareConfig gpuOnConfig = VmHardwareConfig.builder()
                .cpuCores(2)
                .ramMegabytes(1024)
                .diskCapacityBytes(VmHardwareConfig.MIN_DISK_CAPACITY_BYTES)
                .gpuAccelerationEnabled(true)
                .build();

        ExecutionSession rawSession = launcher.launch(new InstanceStrategyLauncher.LaunchParameters(
                id,
                TOKEN,
                "alpine-minirootfs.tar.gz",
                rootVol.toString(),
                filesDir.toPath().resolve("rt-live-gpu").toString(),
                filesDir.toPath().resolve("inputs").toString(),
                null,
                gpuOnConfig));
        UmlInstanceLauncher.Session session = (UmlInstanceLauncher.Session) rawSession;

        assertEquals(1, capturedSpecs.size());
        UmlLaunchSpec spec = capturedSpecs.get(0);
        assertTrue(spec.gpuAccelerationEnabled());
        assertTrue(spec.argv().contains(UmlLaunchSpec.KERNEL_ARG_GPU_ENABLED));
        assertNotNull("um.gpuhfs hostfs dir must be passed", spec.gpuHostfsDir());
        assertTrue(spec.argv().contains("um.gpuhfs=" + spec.gpuHostfsDir().toAbsolutePath()));
        assertNotNull("boot-creds dir must be staged for GPU transport", spec.credsHostfsDir());
        assertTrue(Files.isRegularFile(spec.credsHostfsDir().resolve("gpu.token")));
        assertTrue(UmlGpuEndpointLayout.isValidHexToken(
                new String(
                        Files.readAllBytes(spec.credsHostfsDir().resolve("gpu.token")),
                        StandardCharsets.US_ASCII)));
        assertEquals(
                String.valueOf(capturedPort.get()),
                new String(
                        Files.readAllBytes(spec.credsHostfsDir().resolve("gpu.port")),
                        StandardCharsets.US_ASCII).trim());
        String probeJson = new String(
                Files.readAllBytes(spec.credsHostfsDir().resolve("gpu.probe.json")),
                StandardCharsets.UTF_8);
        assertTrue(probeJson.contains("\"Adreno 740\""));
        assertTrue(Files.isRegularFile(spec.credsHostfsDir().resolve("libvulkan_orchestella.so")));
        assertTrue(Files.isRegularFile(spec.credsHostfsDir().resolve("orchestella_icd.json")));
        assertEquals(42002L, session.getGpuDaemonPid());
        assertTrue(endpoints.hasActiveEndpointForInstance(id));

        boolean high = expected == UmlGpuCapabilityEvaluator.Tier.VULKAN_ZINK;
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.PENDING_GUEST_PROBE, session.umlGpuRuntimeVerdict().state());
        assertEquals(expected, session.umlGpuRuntimeVerdict().tier());
        assertTrue(probeJson.contains("\"tier\":\"" + (high ? reportedTier : "basic-3d") + "\""));
        var strong = new UmlGpuRuntimeReceipt("vulkan-zink", "4.6", "1.3.275", true, "", true, true);
        session.updateUmlGpuRuntimeReceipt(strong);
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.ACTIVE, session.umlGpuRuntimeVerdict().state());
        assertEquals(expected, session.umlGpuRuntimeVerdict().tier());
        assertEquals(high, session.umlGpuRuntimeVerdict().productivityGl43OrVk12Ready());
        session.updateUmlGpuRuntimeReceipt(UmlGpuRuntimeReceipt.softwareFallback("llvmpipe", "test"));
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK, session.umlGpuRuntimeVerdict().state());
        session.updateUmlGpuRuntimeReceipt(strong);
        assertEquals(expected, session.umlGpuRuntimeVerdict().tier());
        assertEquals(high, session.umlGpuRuntimeVerdict().productivityGl43OrVk12Ready());

        ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor();
        CountDownLatch fallbackLatch = new CountDownLatch(1);
        List<UmlGpuCapabilityEvaluator.RuntimeVerdict> coordinatorObserved = new CopyOnWriteArrayList<>();
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
                session,
                id,
                null,
                1920,
                1080,
                1.0,
                new DesktopSessionCoordinator.Host() {
                    @Override public boolean isFinishing() { return false; }
                    @Override public boolean isDestroyed() { return false; }
                },
                (target, client, lifecycle, msg) -> {},
                exec);
        coordinator.setUmlGpuVerdictListener(verdict -> {
            coordinatorObserved.add(verdict);
            if (verdict != null && verdict.state() == UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK) {
                fallbackLatch.countDown();
            }
        });

        try {
            // Simulate unexpected host daemon crash (SIGSEGV -> 139) without polling FEATURE STATUS.
            daemonHandleRef.get().crashWithExitCode(139);
            assertTrue("DesktopSessionCoordinator must observe immediate FALLBACK on daemon crash",
                    fallbackLatch.await(3, TimeUnit.SECONDS));
            assertEquals(-1L, session.getGpuDaemonPid());
            assertEquals(
                    UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK,
                    session.umlGpuRuntimeVerdict().state());
            assertEquals("HOST_SUPERVISOR_FALLBACK", session.umlGpuRuntimeVerdict().fallbackReason());
            assertFalse(session.umlGpuRuntimeVerdict().hardwareAccelerated());
            assertFalse(coordinatorObserved.isEmpty());
            assertEquals(
                    UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK,
                    coordinatorObserved.get(coordinatorObserved.size() - 1).state());

            // Late hardware receipt after crash must NEVER restore ACTIVE.
            session.updateUmlGpuRuntimeReceipt(new UmlGpuRuntimeReceipt(
                    "vulkan-zink", "4.6", "1.3.275", true, "", true, true));
            assertEquals(
                    UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK,
                    session.umlGpuRuntimeVerdict().state());
            assertEquals("HOST_SUPERVISOR_FALLBACK", session.umlGpuRuntimeVerdict().fallbackReason());
        } finally {
            coordinator.onActivityDestroyed();
            exec.shutdownNow();
        }

        // Closing session stops supervisor cleanly, releases port lease, and leaves 0 residual procs.
        UmlGpuBackendSupervisor gpuSup = session.gpuSupervisorForTest();
        assertNotNull(gpuSup);
        session.close();
        assertEquals(0, gpuSup.residualProcessCount());
        assertFalse("GPU loopback port lease must be released on close",
                endpoints.hasActiveEndpointForInstance(id));
    }

    @Test
    public void liveProbeMustConfirmHardwareAndCurrentQuotaBeforeStartingDaemon() throws Exception {
        File nativeDir = tmp.newFolder("native-recheck");
        Files.write(nativeDir.toPath().resolve("libuml_kernel.so"), new byte[]{1});
        Files.write(nativeDir.toPath().resolve("libuml_stub.so"), new byte[]{1});
        File backend = new File(nativeDir, UmlKernelAssets.GpuBackend.HOST_LIB_NAME);
        Files.write(backend.toPath(), new byte[]{1});
        assertTrue(backend.setExecutable(true));
        File filesDir = tmp.newFolder("recheck");
        var previous = UmlGpuCapabilityEvaluator.evaluatePreLaunch(true, true, true, "vulkan-zink", true, "ok");
        var config = VmHardwareConfig.builder().cpuCores(2).ramMegabytes(1024)
                .diskCapacityBytes(VmHardwareConfig.MIN_DISK_CAPACITY_BYTES).gpuAccelerationEnabled(true).build();
        for (String invalid : List.of("quota", "renderer")) {
            String id = "uml-recheck-" + invalid;
            cleanupInstanceIds.add(id);
            var endpoints = new LoopbackEndpointRegistry();
            List<UmlLaunchSpec> specs = new ArrayList<>();
            AtomicInteger probes = new AtomicInteger();
            UmlGpuProcessFactory factory = (argv, env, dir) -> {
                assertTrue("invalid live probe must never start a daemon", argv.contains("--probe"));
                probes.incrementAndGet();
                String quota = invalid.equals("quota") ? "1" : argValue(argv, "--quota-bytes");
                String renderer = invalid.equals("renderer") ? "llvmpipe" : "fixture";
                String json = "{\"available\":true,\"tier\":\"vulkan-zink-gl43\",\"renderSmokePassed\":true,"
                        + "\"deviceType\":\"INTEGRATED_GPU\",\"instanceApiVersion\":\"1.3\",\"deviceApiVersion\":\"1.3\","
                        + "\"quotaBytes\":" + quota + ",\"deviceName\":\"" + renderer + "\"}";
                Files.write(Paths.get(argValue(argv, "--probe-out")), json.getBytes(StandardCharsets.UTF_8));
                return FakeGpuDaemonHandle.exitedImmediately(43003L, 0);
            };
            var launcher = new UmlInstanceLauncher(nativeDir, filesDir, recordingFactory(specs),
                    new UmlRootReservationRegistry(), new UmlInstanceBudget(
                            () -> new UmlInstanceBudget.HostMemorySnapshot(65536, 65536, false),
                            () -> 0, UmlInstanceBudget.BudgetPolicy.defaults()),
                    endpoints, minimalTarSource(), System::nanoTime, 100L, 200L, 200L,
                    (qa, profile) -> previous, factory, () -> UmlGpuQuotaPolicy.ofVramMb(128), () -> true, null);
            var session = (UmlInstanceLauncher.Session) launcher.launch(new InstanceStrategyLauncher.LaunchParameters(
                    id, TOKEN, "alpine-minirootfs.tar.gz", Files.createFile(filesDir.toPath().resolve(id + ".raw")).toString(),
                    filesDir.toPath().resolve(id).toString(), filesDir.toPath().resolve("inputs").toString(), null, config));
            assertEquals(1, probes.get());
            assertFalse(specs.get(0).gpuAccelerationEnabled());
            assertEquals(-1L, session.getGpuDaemonPid());
            assertFalse(endpoints.hasActiveEndpointForInstance(id));
            session.close();
        }
    }

    @Test
    public void lowHostRamQuotaFallsBackGracefullyWithoutBlockingLaunchAndLaunchFailureReleasesGpu()
            throws Exception {
        File nativeDir = tmp.newFolder("native-lib-quota-fail");
        Files.write(new File(nativeDir, "libuml_kernel.so").toPath(), "k".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(nativeDir, "libuml_stub.so").toPath(), "s".getBytes(StandardCharsets.UTF_8));
        File vkHostBin = new File(nativeDir, UmlKernelAssets.GpuBackend.HOST_LIB_NAME);
        Files.write(vkHostBin.toPath(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
        vkHostBin.setExecutable(true);
        File filesDir = tmp.newFolder("files-quota-fail");

        UmlGpuCapabilityEvaluator.Assessment vulkanReady =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                        true, true, true, "vulkan-zink", true, "Adreno Vulkan 1.3");
        List<UmlLaunchSpec> capturedSpecs = new ArrayList<>();
        AtomicLong clockNs = new AtomicLong(1_000_000L);
        UmlRootReservationRegistry reservations = new UmlRootReservationRegistry();
        LoopbackEndpointRegistry endpoints = new LoopbackEndpointRegistry();
        UmlInstanceBudget budget = new UmlInstanceBudget(
                () -> new UmlInstanceBudget.HostMemorySnapshot(65536, 65536, false),
                () -> 0,
                UmlInstanceBudget.BudgetPolicy.defaults());

        // 1. Quota below 64 MiB floor -> software fallback, never blocks launch.
        UmlInstanceLauncher lowRamLauncher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                recordingFactory(capturedSpecs),
                reservations,
                budget,
                endpoints,
                minimalTarSource(),
                clockNs::get,
                100L,
                200L,
                200L,
                (qa, profile) -> vulkanReady,
                (argv, env, workingDir) -> {
                    throw new AssertionError("GPU daemon must not spawn when quota is below floor");
                },
                () -> UmlGpuQuotaPolicy.forHostRamMb(128, 128),
                () -> true,
                null);

        String lowRamId = "uml-low-ram-fallback";
        cleanupInstanceIds.add(lowRamId);
        Path lowRamVol = filesDir.toPath().resolve("lowram.raw");
        Files.createFile(lowRamVol);
        VmHardwareConfig gpuOnConfig = VmHardwareConfig.builder()
                .cpuCores(2)
                .ramMegabytes(1024)
                .diskCapacityBytes(VmHardwareConfig.MIN_DISK_CAPACITY_BYTES)
                .gpuAccelerationEnabled(true)
                .build();

        UmlInstanceLauncher.Session lowRamSession = (UmlInstanceLauncher.Session) lowRamLauncher.launch(
                new InstanceStrategyLauncher.LaunchParameters(
                        lowRamId,
                        TOKEN,
                        "alpine-minirootfs.tar.gz",
                        lowRamVol.toString(),
                        filesDir.toPath().resolve("rt-lowram").toString(),
                        filesDir.toPath().resolve("inputs").toString(),
                        null,
                        gpuOnConfig));
        assertFalse(capturedSpecs.get(0).gpuAccelerationEnabled());
        assertEquals(null, capturedSpecs.get(0).gpuHostfsDir());
        assertEquals(-1L, lowRamSession.getGpuDaemonPid());
        assertEquals(
                UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK,
                lowRamSession.umlGpuRuntimeVerdict().state());
        assertFalse(endpoints.hasActiveEndpointForInstance(lowRamId));

        // 2. UML spawn failure AFTER GPU supervisor started -> stops daemon & releases port lease.
        AtomicReference<FakeGpuDaemonHandle> spawnedDaemon = new AtomicReference<>();
        UmlGpuProcessFactory gpuFactory = (argv, env, workingDir) -> {
            if (argv.contains("--probe")) {
                Path probeOut = Paths.get(argValue(argv, "--probe-out"));
                Files.write(
                        probeOut,
                        ("{\"available\":true,\"tier\":\"vulkan-zink-gl43\","
                                + "\"deviceName\":\"Adreno 740\",\"deviceApiVersion\":\"1.3.275\","
                                + "\"instanceApiVersion\":\"1.3.275\",\"quotaBytes\":" + argValue(argv, "--quota-bytes") + ","
                                + "\"deviceType\":\"INTEGRATED_GPU\",\"renderSmokePassed\":true}\n")
                                .getBytes(StandardCharsets.UTF_8));
                return FakeGpuDaemonHandle.exitedImmediately(43001L, 0);
            }
            int port = Integer.parseInt(argValue(argv, "--port"));
            Path readyFile = Paths.get(argValue(argv, "--ready-file"));
            Files.write(
                    readyFile,
                    ("READY " + port + " 43002\n").getBytes(StandardCharsets.UTF_8));
            FakeGpuDaemonHandle daemon = new FakeGpuDaemonHandle(43002L);
            spawnedDaemon.set(daemon);
            return daemon;
        };
        UmlInstanceLauncher failingSpawnLauncher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                (spec, cols, rows) -> {
                    throw new IOException("simulated UML spawn failure");
                },
                reservations,
                budget,
                endpoints,
                minimalTarSource(),
                clockNs::get,
                100L,
                200L,
                200L,
                (qa, profile) -> vulkanReady,
                gpuFactory,
                () -> UmlGpuQuotaPolicy.forHostRamMb(8192, 4096),
                () -> true,
                null);

        String failId = "uml-spawn-fail-gpu-cleanup";
        Path failVol = filesDir.toPath().resolve("fail.raw");
        Files.createFile(failVol);
        try {
            failingSpawnLauncher.launch(new InstanceStrategyLauncher.LaunchParameters(
                    failId,
                    TOKEN,
                    "alpine-minirootfs.tar.gz",
                    failVol.toString(),
                    filesDir.toPath().resolve("rt-fail").toString(),
                    filesDir.toPath().resolve("inputs").toString(),
                    null,
                    gpuOnConfig));
            throw new AssertionError("expected IOException from failing UML process factory");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("simulated UML spawn failure"));
        }
        assertNotNull(spawnedDaemon.get());
        assertFalse("GPU daemon must be stopped on UML spawn failure", spawnedDaemon.get().isAlive());
        assertFalse("GPU port lease must be released on UML spawn failure",
                endpoints.hasActiveEndpointForInstance(failId));
    }

    private static String argValue(List<String> argv, String flag) {
        int idx = argv.indexOf(flag);
        if (idx < 0 || idx + 1 >= argv.size()) {
            throw new AssertionError("missing flag " + flag + " in " + argv);
        }
        return argv.get(idx + 1);
    }

    private static byte[] bElfStub() {
        return new byte[] {0x7f, 'E', 'L', 'F', 2, 1, 1, 0};
    }

    private static final class FakeGpuDaemonHandle implements UmlGpuProcessHandle {
        private final long pid;
        private final AtomicBoolean alive = new AtomicBoolean(true);
        private final CountDownLatch exitLatch = new CountDownLatch(1);
        private volatile int exitCode = 0;

        FakeGpuDaemonHandle(long pid) {
            this.pid = pid;
        }

        static FakeGpuDaemonHandle exitedImmediately(long pid, int code) {
            FakeGpuDaemonHandle h = new FakeGpuDaemonHandle(pid);
            h.exitCode = code;
            h.alive.set(false);
            h.exitLatch.countDown();
            return h;
        }

        void crashWithExitCode(int code) {
            this.exitCode = code;
            this.alive.set(false);
            this.exitLatch.countDown();
        }

        @Override public long pid() { return pid; }
        @Override public boolean isAlive() { return alive.get(); }
        @Override public int waitFor() throws InterruptedException {
            exitLatch.await();
            return exitCode;
        }
        @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            return exitLatch.await(timeout, unit);
        }
        @Override public int exitValue() {
            if (alive.get()) {
                throw new IllegalThreadStateException("still alive");
            }
            return exitCode;
        }
        @Override public void destroy() {
            crashWithExitCode(143);
        }
        @Override public void destroyForcibly() {
            crashWithExitCode(137);
        }
        @Override public InputStream stderr() {
            return new ByteArrayInputStream(new byte[0]);
        }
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
