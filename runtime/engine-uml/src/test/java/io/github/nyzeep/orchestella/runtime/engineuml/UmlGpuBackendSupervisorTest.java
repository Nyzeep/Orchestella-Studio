package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class UmlGpuBackendSupervisorTest {
    private static final String VALID_TOKEN = "01234567".repeat(4) + "89abcdef".repeat(4);
    private static final String HARDWARE_PROBE_JSON =
            """
            {
              "available": true,
              "tier": "vulkan-native-1.2",
              "deviceName": "Synthetic Mobile GPU",
              "instanceApiVersion": "1.3.275",
              "deviceApiVersion": "1.2.270",
              "deviceType": "INTEGRATED_GPU",
              "quotaBytes": 536870912,
              "probeLatencyMs": 12,
              "renderSmokePassed": true,
              "missingCapabilities": [],
              "diagnosticReason": ""
            }
            """;

    @Rule public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void preflightHandlesMissingBinaryTimeoutCrashAndCpuOnlyWithoutLeakingProcesses()
            throws Exception {
        Path runtimeDir = tempFolder.newFolder("rt-preflight").toPath();
        UmlGpuQuotaPolicy quota = UmlGpuQuotaPolicy.forHostRamMb(4096L, 2048L);
        AtomicInteger spawnCount = new AtomicInteger();

        // 1. Missing binary never spawns and returns UNAVAILABLE.
        UmlGpuBackendSupervisor missingSupervisor =
                new UmlGpuBackendSupervisor(
                        (argv, env, wd) -> {
                            spawnCount.incrementAndGet();
                            throw new AssertionError("must not spawn when binary is missing");
                        },
                        null,
                        50L);
        UmlGpuPreflightResult missing =
                missingSupervisor.preflight(
                        runtimeDir.resolve("missing_vk_host.so"),
                        runtimeDir,
                        "inst-1",
                        "gen-missing",
                        quota,
                        200L);
        assertFalse(missing.available());
        assertEquals(UmlGpuTier.UNAVAILABLE, missing.tier());
        assertEquals(0, spawnCount.get());
        assertEquals(0, missingSupervisor.residualProcessCount());

        Path fakeBinary = createFakeBinary("libuml_vk_host.so");

        // 2. Probe timeout forcibly reaps probe subprocess and leaves 0 residual processes.
        FakeGpuProcess hungProbe = new FakeGpuProcess(1001L, 137, true, "");
        hungProbe.exitOnDestroy = false;
        hungProbe.exitOnDestroyForcibly = true;
        UmlGpuBackendSupervisor timeoutSupervisor =
                new UmlGpuBackendSupervisor((argv, env, wd) -> hungProbe, null, 80L);
        UmlGpuPreflightResult timedOut =
                timeoutSupervisor.preflight(
                        fakeBinary, runtimeDir, "inst-1", "gen-timeout", quota, 40L);
        assertFalse(timedOut.available());
        assertTrue(timedOut.diagnosticReason().toLowerCase().contains("timed out"));
        assertFalse(hungProbe.isAlive());
        assertEquals(0, timeoutSupervisor.residualProcessCount());

        // 3. Probe crash (SIGSEGV exit 139) returns UNAVAILABLE with 0 residual processes.
        FakeGpuProcess crashedProbe = new FakeGpuProcess(1002L, 139, false, "vulkan driver fault");
        UmlGpuBackendSupervisor crashSupervisor =
                new UmlGpuBackendSupervisor((argv, env, wd) -> crashedProbe, null, 80L);
        UmlGpuPreflightResult crashed =
                crashSupervisor.preflight(
                        fakeBinary, runtimeDir, "inst-1", "gen-crash", quota, 200L);
        assertFalse(crashed.available());
        assertTrue(crashed.diagnosticReason().contains("139"));
        assertEquals(0, crashSupervisor.residualProcessCount());

        // 4. CPU-only probe JSON is rejected as unavailable for hardware acceleration.
        UmlGpuBackendSupervisor cpuSupervisor =
                new UmlGpuBackendSupervisor(
                        (argv, env, wd) -> {
                            Path probeOut = Path.of(argValue(argv, "--probe-out"));
                            Files.writeString(
                                    probeOut,
                                    """
                                    {
                                      "available": true,
                                      "tier": "vulkan-native-1.2",
                                      "deviceName": "Software Rasterizer",
                                      "deviceType": "CPU",
                                      "renderSmokePassed": true
                                    }
                                    """,
                                    StandardCharsets.UTF_8);
                            return new FakeGpuProcess(1003L, 0, false, "");
                        },
                        null,
                        80L);
        UmlGpuPreflightResult cpuOnly =
                cpuSupervisor.preflight(fakeBinary, runtimeDir, "inst-1", "gen-cpu", quota, 200L);
        assertFalse(cpuOnly.available());
        assertEquals(UmlGpuTier.LLVMPIPE, cpuOnly.tier());
        assertEquals(0, cpuSupervisor.residualProcessCount());
    }

    @Test
    public void rejectsInvalidStartParametersAndOverCeilingQuotaWithoutSpawning() throws Exception {
        Path runtimeDir = tempFolder.newFolder("rt-invalid").toPath();
        Path fakeBinary = createFakeBinary("libuml_vk_host.so");
        List<UmlGpuBackendSupervisor.GpuDiagnosticEvent> events = new CopyOnWriteArrayList<>();
        AtomicInteger spawnCount = new AtomicInteger();

        UmlGpuBackendSupervisor supervisor =
                new UmlGpuBackendSupervisor(
                        (argv, env, wd) -> {
                            spawnCount.incrementAndGet();
                            return new FakeGpuProcess(2000L, 0, false, "");
                        },
                        events::add,
                        50L,
                        512L * UmlGpuQuotaPolicy.MIB);

        // Invalid port
        UmlGpuBackendSupervisor.StartOutcome badPort =
                supervisor.start(
                        new UmlGpuBackendSupervisor.StartRequest(
                                "inst-1",
                                "gen-1",
                                runtimeDir,
                                fakeBinary,
                                0,
                                VALID_TOKEN,
                                UmlGpuQuotaPolicy.ofVramMb(256L),
                                true,
                                200L,
                                200L));
        assertEquals(UmlGpuBackendSupervisor.State.UNAVAILABLE, badPort.state());

        // Invalid token
        UmlGpuBackendSupervisor.StartOutcome badToken =
                supervisor.start(
                        new UmlGpuBackendSupervisor.StartRequest(
                                "inst-1",
                                "gen-2",
                                runtimeDir,
                                fakeBinary,
                                65356,
                                "a".repeat(32),
                                UmlGpuQuotaPolicy.ofVramMb(256L),
                                true,
                                200L,
                                200L));
        assertEquals(UmlGpuBackendSupervisor.State.UNAVAILABLE, badToken.state());

        // Over supervisor ceiling (1024 MiB > 512 MiB ceiling)
        UmlGpuBackendSupervisor.StartOutcome overCeiling =
                supervisor.start(
                        new UmlGpuBackendSupervisor.StartRequest(
                                "inst-1",
                                "gen-3",
                                runtimeDir,
                                fakeBinary,
                                65356,
                                VALID_TOKEN,
                                UmlGpuQuotaPolicy.ofVramMb(1024L),
                                true,
                                200L,
                                200L));
        assertEquals(UmlGpuBackendSupervisor.State.UNAVAILABLE, overCeiling.state());
        assertTrue(overCeiling.diagnosticReason().toLowerCase().contains("ceiling"));

        assertEquals(0, spawnCount.get());
        assertEquals(0, supervisor.residualProcessCount());
        assertEquals(3, events.size());
    }

    @Test
    public void startsWithSanitizedEnvExactCliArgsNoSecretLeakAndConfirmedStop() throws Exception {
        Path runtimeDir = tempFolder.newFolder("rt-run").toPath();
        Path fakeBinary = createFakeBinary("libuml_vk_host.so");
        UmlGpuQuotaPolicy quota = UmlGpuQuotaPolicy.forHostRamMb(4096L, 2048L);
        List<List<String>> capturedArgvs = Collections.synchronizedList(new ArrayList<>());
        List<Map<String, String>> capturedEnvs = Collections.synchronizedList(new ArrayList<>());

        FakeGpuProcess daemon = new FakeGpuProcess(7777L, 0, true, "");
        daemon.exitOnDestroy = true;

        UmlGpuBackendSupervisor supervisor =
                new UmlGpuBackendSupervisor(
                        (argv, env, wd) -> {
                            capturedArgvs.add(List.copyOf(argv));
                            capturedEnvs.add(Map.copyOf(env));
                            if (argv.contains("--probe")) {
                                Path probeOut = Path.of(argValue(argv, "--probe-out"));
                                Files.writeString(
                                        probeOut, HARDWARE_PROBE_JSON, StandardCharsets.UTF_8);
                                return new FakeGpuProcess(7776L, 0, false, "");
                            }
                            Path readyFile = Path.of(argValue(argv, "--ready-file"));
                            Files.writeString(
                                    readyFile, "READY 65356 7777\n", StandardCharsets.UTF_8);
                            return daemon;
                        },
                        null,
                        100L);

        UmlGpuBackendSupervisor.StartOutcome outcome =
                supervisor.start(
                        new UmlGpuBackendSupervisor.StartRequest(
                                "inst-gpu",
                                "gen-run",
                                runtimeDir,
                                fakeBinary,
                                UmlNetworkProfile.GUEST_GPU_RELAY_PORT,
                                VALID_TOKEN,
                                quota,
                                true,
                                500L,
                                500L));

        assertEquals(UmlGpuBackendSupervisor.State.RUNNING, outcome.state());
        assertEquals(UmlGpuBackendSupervisor.State.RUNNING, supervisor.state());
        assertEquals(65356, outcome.listenPort());
        assertEquals(7777L, outcome.daemonPid());
        assertTrue(outcome.preflight().available());
        assertNotNull(outcome.endpointPaths());
        assertEquals(1, supervisor.residualProcessCount());

        assertEquals(2, capturedArgvs.size());
        List<String> daemonArgv = capturedArgvs.get(1);
        Map<String, String> daemonEnv = capturedEnvs.get(1);

        // Exact CLI arguments verified.
        assertEquals(fakeBinary.toString(), daemonArgv.get(0));
        assertEquals("65356", argValue(daemonArgv, "--port"));
        assertEquals(
                outcome.endpointPaths().tokenFile().toString(),
                argValue(daemonArgv, "--token-file"));
        assertEquals(Long.toString(quota.vramQuotaBytes()), argValue(daemonArgv, "--quota-bytes"));
        assertEquals(
                Long.toString(quota.maxSingleAllocBytes()),
                argValue(daemonArgv, "--max-single-alloc-bytes"));
        assertEquals(
                Integer.toString(quota.maxAllocCount()), argValue(daemonArgv, "--max-alloc-count"));
        assertEquals(Integer.toString(quota.maxHandles()), argValue(daemonArgv, "--max-handles"));
        assertEquals(
                outcome.endpointPaths().hostfsDir().toString(),
                argValue(daemonArgv, "--hostfs-dir"));
        assertEquals(
                outcome.endpointPaths().readyFile().toString(),
                argValue(daemonArgv, "--ready-file"));

        // Minimal sanitized env: only TMPDIR, never auth token in argv or env!
        assertEquals(Map.of("TMPDIR", outcome.endpointPaths().endpointDir().toString()), daemonEnv);
        for (String arg : daemonArgv) {
            assertFalse("auth token must never appear in argv", arg.contains(VALID_TOKEN));
        }
        for (String val : daemonEnv.values()) {
            assertFalse("auth token must never appear in env", val.contains(VALID_TOKEN));
        }

        // Confirmed stop reaps daemon, cleans endpoint dir, and is idempotent.
        UmlGpuBackendSupervisor.StopEvidence stop1 = supervisor.stop(200L);
        assertEquals(UmlGpuBackendSupervisor.StopResult.CONFIRMED, stop1.result());
        assertEquals("stopped", stop1.stage());
        assertEquals(7777L, stop1.pid());
        assertEquals(0, stop1.exitCode());
        assertTrue(stop1.reaped());
        assertFalse(stop1.forced());
        assertTrue(stop1.endpointCleaned());
        assertEquals(0, stop1.residualProcessCount());
        assertEquals(UmlGpuBackendSupervisor.State.STOPPED, supervisor.state());
        assertFalse(Files.exists(outcome.endpointPaths().endpointDir()));

        UmlGpuBackendSupervisor.StopEvidence stop2 = supervisor.stop(200L);
        assertEquals(UmlGpuBackendSupervisor.StopResult.ALREADY_STOPPED, stop2.result());
        assertEquals(0, stop2.residualProcessCount());
    }

    @Test
    public void crashWhileRunningTriggersSelfHealingFallbackWithoutCrashingHost()
            throws Exception {
        Path runtimeDir = tempFolder.newFolder("rt-crash").toPath();
        Path fakeBinary = createFakeBinary("libuml_vk_host.so");
        UmlGpuQuotaPolicy quota = UmlGpuQuotaPolicy.forHostRamMb(4096L, 2048L);
        CountDownLatch eventLatch = new CountDownLatch(1);
        List<UmlGpuBackendSupervisor.GpuDiagnosticEvent> events = new CopyOnWriteArrayList<>();

        FakeGpuProcess daemon = new FakeGpuProcess(8888L, 139, true, "driver SIGSEGV");
        UmlGpuBackendSupervisor supervisor =
                new UmlGpuBackendSupervisor(
                        (argv, env, wd) -> {
                            if (argv.contains("--probe")) {
                                Path probeOut = Path.of(argValue(argv, "--probe-out"));
                                Files.writeString(
                                        probeOut, HARDWARE_PROBE_JSON, StandardCharsets.UTF_8);
                                return new FakeGpuProcess(8887L, 0, false, "");
                            }
                            Path readyFile = Path.of(argValue(argv, "--ready-file"));
                            Files.writeString(
                                    readyFile, "READY 65356 8888\n", StandardCharsets.UTF_8);
                            return daemon;
                        },
                        event -> {
                            events.add(event);
                            if (event.unexpectedExit()) {
                                eventLatch.countDown();
                            }
                        },
                        100L);

        UmlGpuBackendSupervisor.StartOutcome outcome =
                supervisor.start(
                        new UmlGpuBackendSupervisor.StartRequest(
                                "inst-crash",
                                "gen-crash",
                                runtimeDir,
                                fakeBinary,
                                65356,
                                VALID_TOKEN,
                                quota,
                                false,
                                500L,
                                500L));
        assertEquals(UmlGpuBackendSupervisor.State.RUNNING, outcome.state());
        assertEquals(1, supervisor.residualProcessCount());

        // Simulate abrupt SIGSEGV (exit 139) of isolated Vulkan backend process.
        daemon.markExited(139);

        assertTrue(eventLatch.await(3, TimeUnit.SECONDS));
        assertEquals(UmlGpuBackendSupervisor.State.FALLBACK, supervisor.state());
        assertEquals(0, supervisor.residualProcessCount());
        assertFalse(Files.exists(outcome.endpointPaths().tokenFile()));
        assertFalse(Files.exists(outcome.endpointPaths().endpointDir()));

        UmlGpuBackendSupervisor.GpuDiagnosticEvent crashEvent = events.get(events.size() - 1);
        assertEquals("inst-crash", crashEvent.instanceId());
        assertEquals("gen-crash", crashEvent.launchGeneration());
        assertEquals(UmlGpuBackendSupervisor.State.FALLBACK, crashEvent.state());
        assertEquals(139, crashEvent.exitCode());
        assertTrue(crashEvent.unexpectedExit());
        assertFalse(crashEvent.userMessage().isBlank());

        // Subsequent stop after self-healing fallback is ALREADY_STOPPED.
        UmlGpuBackendSupervisor.StopEvidence postCrashStop = supervisor.stop(50L);
        assertEquals(UmlGpuBackendSupervisor.StopResult.ALREADY_STOPPED, postCrashStop.result());
        assertEquals(0, postCrashStop.residualProcessCount());

        // Restarting after SIGKILL crash preserves exact UmlGpuQuotaPolicy limits without relaxation.
        List<List<String>> recoveryArgvs = Collections.synchronizedList(new ArrayList<>());
        FakeGpuProcess recoveredDaemon = new FakeGpuProcess(8890L, 0, true, "");
        recoveredDaemon.exitOnDestroy = true;
        UmlGpuBackendSupervisor recoverySupervisor =
                new UmlGpuBackendSupervisor(
                        (argv, env, wd) -> {
                            recoveryArgvs.add(List.copyOf(argv));
                            if (argv.contains("--probe")) {
                                Path probeOut = Path.of(argValue(argv, "--probe-out"));
                                Files.writeString(
                                        probeOut, HARDWARE_PROBE_JSON, StandardCharsets.UTF_8);
                                return new FakeGpuProcess(8889L, 0, false, "");
                            }
                            Path readyFile = Path.of(argValue(argv, "--ready-file"));
                            Files.writeString(
                                    readyFile, "READY 65356 8890\n", StandardCharsets.UTF_8);
                            return recoveredDaemon;
                        },
                        null,
                        100L);
        UmlGpuBackendSupervisor.StartOutcome recovered =
                recoverySupervisor.start(
                        new UmlGpuBackendSupervisor.StartRequest(
                                "inst-crash",
                                "gen-recover",
                                runtimeDir,
                                fakeBinary,
                                65356,
                                VALID_TOKEN,
                                quota,
                                false,
                                500L,
                                500L));
        assertEquals(UmlGpuBackendSupervisor.State.RUNNING, recovered.state());
        List<String> daemonArgv = recoveryArgvs.get(1);
        assertEquals(Long.toString(quota.vramQuotaBytes()), argValue(daemonArgv, "--quota-bytes"));
        assertEquals(
                Long.toString(quota.maxSingleAllocBytes()),
                argValue(daemonArgv, "--max-single-alloc-bytes"));
        assertEquals(Integer.toString(quota.maxAllocCount()), argValue(daemonArgv, "--max-alloc-count"));
        assertEquals(Integer.toString(quota.maxHandles()), argValue(daemonArgv, "--max-handles"));
        assertEquals(UmlGpuBackendSupervisor.StopResult.CONFIRMED, recoverySupervisor.stop(50L).result());
    }

    @Test
    public void readyTimeoutReapsDaemonCleansEndpointAndFallsBackWithZeroResiduals()
            throws Exception {
        Path runtimeDir = tempFolder.newFolder("rt-ready-timeout").toPath();
        Path fakeBinary = createFakeBinary("libuml_vk_host.so");
        UmlGpuQuotaPolicy quota = UmlGpuQuotaPolicy.forHostRamMb(4096L, 2048L);
        List<UmlGpuBackendSupervisor.GpuDiagnosticEvent> events = new CopyOnWriteArrayList<>();

        FakeGpuProcess silentDaemon = new FakeGpuProcess(9100L, 137, true, "");
        silentDaemon.exitOnDestroy = false;
        silentDaemon.exitOnDestroyForcibly = true;

        UmlGpuBackendSupervisor supervisor =
                new UmlGpuBackendSupervisor(
                        (argv, env, wd) -> {
                            if (argv.contains("--probe")) {
                                Path probeOut = Path.of(argValue(argv, "--probe-out"));
                                Files.writeString(
                                        probeOut, HARDWARE_PROBE_JSON, StandardCharsets.UTF_8);
                                return new FakeGpuProcess(9099L, 0, false, "");
                            }
                            return silentDaemon;
                        },
                        events::add,
                        80L);

        UmlGpuBackendSupervisor.StartOutcome outcome =
                supervisor.start(
                        new UmlGpuBackendSupervisor.StartRequest(
                                "inst-hang",
                                "gen-hang",
                                runtimeDir,
                                fakeBinary,
                                65356,
                                VALID_TOKEN,
                                quota,
                                true,
                                50L,
                                200L));

        assertEquals(UmlGpuBackendSupervisor.State.FALLBACK, outcome.state());
        assertEquals(UmlGpuBackendSupervisor.State.FALLBACK, supervisor.state());
        assertNull(outcome.endpointPaths());
        assertFalse(silentDaemon.isAlive());
        assertEquals(0, supervisor.residualProcessCount());
        assertFalse(Files.exists(runtimeDir.resolve("gpu-inst-hang-gen-hang")));
        assertFalse(events.isEmpty());
        for (UmlGpuBackendSupervisor.GpuDiagnosticEvent ev : events) {
            assertFalse(
                    "userMessage must avoid implementation term 'backend': " + ev.userMessage(),
                    ev.userMessage().toLowerCase().contains("backend"));
        }
    }

    @Test
    public void stubbornProcessReportsUnconfirmedFailClosedUntilActuallyReapedOnRetry()
            throws Exception {
        Path runtimeDir = tempFolder.newFolder("rt-stubborn").toPath();
        Path fakeBinary = createFakeBinary("libuml_vk_host.so");
        UmlGpuQuotaPolicy quota = UmlGpuQuotaPolicy.forHostRamMb(4096L, 2048L);

        FakeGpuProcess stubborn = new FakeGpuProcess(9999L, 137, true, "");
        stubborn.exitOnDestroy = false;
        stubborn.exitOnDestroyForcibly = false;

        UmlGpuBackendSupervisor supervisor =
                new UmlGpuBackendSupervisor(
                        (argv, env, wd) -> {
                            if (argv.contains("--probe")) {
                                Path probeOut = Path.of(argValue(argv, "--probe-out"));
                                Files.writeString(
                                        probeOut, HARDWARE_PROBE_JSON, StandardCharsets.UTF_8);
                                return new FakeGpuProcess(9998L, 0, false, "");
                            }
                            Path readyFile = Path.of(argValue(argv, "--ready-file"));
                            Files.writeString(
                                    readyFile, "READY 65356 9999\n", StandardCharsets.UTF_8);
                            return stubborn;
                        },
                        null,
                        40L);

        UmlGpuBackendSupervisor.StartOutcome started =
                supervisor.start(
                        new UmlGpuBackendSupervisor.StartRequest(
                                "inst-stubborn",
                                "gen-stubborn",
                                runtimeDir,
                                fakeBinary,
                                65356,
                                VALID_TOKEN,
                                quota,
                                false,
                                500L,
                                500L));
        assertEquals(UmlGpuBackendSupervisor.State.RUNNING, started.state());

        // First stop fails to reap -> UNCONFIRMED fail-closed with residualProcessCount == 1.
        UmlGpuBackendSupervisor.StopEvidence unconfirmed = supervisor.stop(30L);
        assertEquals(UmlGpuBackendSupervisor.StopResult.UNCONFIRMED, unconfirmed.result());
        assertEquals("reap", unconfirmed.stage());
        assertEquals(9999L, unconfirmed.pid());
        assertFalse(unconfirmed.reaped());
        assertTrue(unconfirmed.forced());
        assertFalse(unconfirmed.endpointCleaned());
        assertEquals(1, unconfirmed.residualProcessCount());
        assertEquals(1, supervisor.residualProcessCount());
        assertTrue(Files.exists(started.endpointPaths().endpointDir()));

        // Process finally dies on OS side; retry reaps, cleans endpoint, and confirms stop.
        stubborn.markExited(137);
        UmlGpuBackendSupervisor.StopEvidence confirmed = supervisor.stop(30L);
        assertEquals(UmlGpuBackendSupervisor.StopResult.CONFIRMED, confirmed.result());
        assertEquals("stopped", confirmed.stage());
        assertEquals(137, confirmed.exitCode());
        assertTrue(confirmed.reaped());
        assertTrue(confirmed.endpointCleaned());
        assertEquals(0, confirmed.residualProcessCount());
        assertEquals(0, supervisor.residualProcessCount());
        assertEquals(UmlGpuBackendSupervisor.State.STOPPED, supervisor.state());
        assertFalse(Files.exists(started.endpointPaths().endpointDir()));
    }

    @Test
    public void earlyDaemonExitBeforeReadyFallsBackAndCleansEndpoint() throws Exception {
        Path runtimeDir = tempFolder.newFolder("rt-early-exit").toPath();
        Path fakeBinary = createFakeBinary("libuml_vk_host.so");
        UmlGpuQuotaPolicy quota = UmlGpuQuotaPolicy.forHostRamMb(4096L, 2048L);
        List<UmlGpuBackendSupervisor.GpuDiagnosticEvent> events = new CopyOnWriteArrayList<>();

        UmlGpuBackendSupervisor supervisor =
                new UmlGpuBackendSupervisor(
                        (argv, env, wd) -> {
                            if (argv.contains("--probe")) {
                                Path probeOut = Path.of(argValue(argv, "--probe-out"));
                                Files.writeString(
                                        probeOut, HARDWARE_PROBE_JSON, StandardCharsets.UTF_8);
                                return new FakeGpuProcess(9201L, 0, false, "");
                            }
                            return new FakeGpuProcess(9202L, 134, false, "abort on vkCreateInstance");
                        },
                        events::add,
                        80L);

        UmlGpuBackendSupervisor.StartOutcome outcome =
                supervisor.start(
                        new UmlGpuBackendSupervisor.StartRequest(
                                "inst-early",
                                "gen-early",
                                runtimeDir,
                                fakeBinary,
                                65356,
                                VALID_TOKEN,
                                quota,
                                false,
                                200L,
                                200L));

        assertEquals(UmlGpuBackendSupervisor.State.FALLBACK, outcome.state());
        assertEquals(0, supervisor.residualProcessCount());
        assertFalse(Files.exists(runtimeDir.resolve("gpu-inst-early-gen-early")));
        assertEquals(1, events.size());
        assertEquals("GPU_EARLY_EXIT", events.get(0).code());
        assertEquals(134, events.get(0).exitCode());
        assertTrue(events.get(0).unexpectedExit());
    }

    @Test
    public void startWithUnavailablePreflightTransitionsToUnavailableWithoutSpawningDaemon()
            throws Exception {
        Path runtimeDir = tempFolder.newFolder("rt-unavail").toPath();
        Path fakeBinary = createFakeBinary("libuml_vk_host.so");
        UmlGpuQuotaPolicy quota = UmlGpuQuotaPolicy.forHostRamMb(4096L, 2048L);
        AtomicInteger spawnCount = new AtomicInteger();
        List<UmlGpuBackendSupervisor.GpuDiagnosticEvent> events = new CopyOnWriteArrayList<>();

        UmlGpuBackendSupervisor supervisor =
                new UmlGpuBackendSupervisor(
                        (argv, env, wd) -> {
                            spawnCount.incrementAndGet();
                            assertTrue("only probe should be spawned", argv.contains("--probe"));
                            Path probeOut = Path.of(argValue(argv, "--probe-out"));
                            Files.writeString(
                                    probeOut,
                                    "{\"available\": false, \"tier\": \"unavailable\", \"diagnosticReason\": \"no vulkan icd\"}",
                                    StandardCharsets.UTF_8);
                            return new FakeGpuProcess(9301L, 0, false, "");
                        },
                        events::add,
                        80L);

        UmlGpuBackendSupervisor.StartOutcome outcome =
                supervisor.start(
                        new UmlGpuBackendSupervisor.StartRequest(
                                "inst-unavail",
                                "gen-unavail",
                                runtimeDir,
                                fakeBinary,
                                65356,
                                VALID_TOKEN,
                                quota,
                                true,
                                200L,
                                200L));

        assertEquals(UmlGpuBackendSupervisor.State.UNAVAILABLE, outcome.state());
        assertEquals(UmlGpuBackendSupervisor.State.UNAVAILABLE, supervisor.state());
        assertEquals(1, spawnCount.get());
        assertEquals(0, supervisor.residualProcessCount());
        assertFalse(Files.exists(runtimeDir.resolve("gpu-inst-unavail-gen-unavail")));
        assertEquals(1, events.size());
        assertEquals("GPU_PREFLIGHT_UNAVAILABLE", events.get(0).code());
    }

    @Test
    public void rejectsConcurrentStartWhileStartingWithoutSpawningDuplicateProcess()
            throws Exception {
        Path runtimeDir = tempFolder.newFolder("rt-concurrent-start").toPath();
        Path fakeBinary = createFakeBinary("libuml_vk_host.so");
        UmlGpuQuotaPolicy quota = UmlGpuQuotaPolicy.forHostRamMb(4096L, 2048L);
        CountDownLatch inStarting = new CountDownLatch(1);
        CountDownLatch allowReady = new CountDownLatch(1);
        AtomicInteger daemonSpawns = new AtomicInteger();

        FakeGpuProcess daemon = new FakeGpuProcess(7101L, 0, true, "");
        daemon.exitOnDestroy = true;

        UmlGpuBackendSupervisor supervisor =
                new UmlGpuBackendSupervisor(
                        (argv, env, wd) -> {
                            if (argv.contains("--probe")) {
                                Path probeOut = Path.of(argValue(argv, "--probe-out"));
                                Files.writeString(
                                        probeOut, HARDWARE_PROBE_JSON, StandardCharsets.UTF_8);
                                return new FakeGpuProcess(7100L, 0, false, "");
                            }
                            daemonSpawns.incrementAndGet();
                            Path readyFile = Path.of(argValue(argv, "--ready-file"));
                            inStarting.countDown();
                            Thread writer =
                                    new Thread(
                                            () -> {
                                                try {
                                                    if (allowReady.await(3, TimeUnit.SECONDS)) {
                                                        Files.writeString(
                                                                readyFile,
                                                                "READY 65356 7101\n",
                                                                StandardCharsets.UTF_8);
                                                    }
                                                } catch (Exception ignored) {
                                                }
                                            });
                            writer.setDaemon(true);
                            writer.start();
                            return daemon;
                        },
                        null,
                        100L);

        UmlGpuBackendSupervisor.StartRequest request =
                new UmlGpuBackendSupervisor.StartRequest(
                        "inst-conc",
                        "gen-conc",
                        runtimeDir,
                        fakeBinary,
                        65356,
                        VALID_TOKEN,
                        quota,
                        false,
                        2_000L,
                        500L);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<UmlGpuBackendSupervisor.StartOutcome> first =
                    pool.submit(() -> supervisor.start(request));
            assertTrue(inStarting.await(3, TimeUnit.SECONDS));
            assertEquals(UmlGpuBackendSupervisor.State.STARTING, supervisor.state());

            // Concurrent start while STARTING must be rejected without spawning a second process.
            UmlGpuBackendSupervisor.StartOutcome second = supervisor.start(request);
            assertEquals(UmlGpuBackendSupervisor.State.UNAVAILABLE, second.state());
            assertTrue(second.diagnosticReason().contains("STARTING"));
            assertEquals(1, daemonSpawns.get());
            assertEquals(UmlGpuBackendSupervisor.State.STARTING, supervisor.state());

            allowReady.countDown();
            UmlGpuBackendSupervisor.StartOutcome firstOutcome = first.get(3, TimeUnit.SECONDS);
            assertEquals(UmlGpuBackendSupervisor.State.RUNNING, firstOutcome.state());
            assertEquals(1, daemonSpawns.get());

            // Concurrent start while RUNNING is also rejected without spawning a second process.
            UmlGpuBackendSupervisor.StartOutcome third = supervisor.start(request);
            assertEquals(UmlGpuBackendSupervisor.State.UNAVAILABLE, third.state());
            assertTrue(third.diagnosticReason().contains("RUNNING"));
            assertEquals(1, daemonSpawns.get());
            assertEquals(UmlGpuBackendSupervisor.State.RUNNING, supervisor.state());

            assertEquals(UmlGpuBackendSupervisor.StopResult.CONFIRMED, supervisor.stop(100L).result());
        } finally {
            allowReady.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    public void stubbornProcessOnReadyTimeoutRetainsResidualAndCanBeStoppedLater()
            throws Exception {
        Path runtimeDir = tempFolder.newFolder("rt-stubborn-timeout").toPath();
        Path fakeBinary = createFakeBinary("libuml_vk_host.so");
        UmlGpuQuotaPolicy quota = UmlGpuQuotaPolicy.forHostRamMb(4096L, 2048L);

        FakeGpuProcess stubborn = new FakeGpuProcess(7201L, 137, true, "");
        stubborn.exitOnDestroy = false;
        stubborn.exitOnDestroyForcibly = false;

        UmlGpuBackendSupervisor supervisor =
                new UmlGpuBackendSupervisor(
                        (argv, env, wd) -> {
                            if (argv.contains("--probe")) {
                                Path probeOut = Path.of(argValue(argv, "--probe-out"));
                                Files.writeString(
                                        probeOut, HARDWARE_PROBE_JSON, StandardCharsets.UTF_8);
                                return new FakeGpuProcess(7200L, 0, false, "");
                            }
                            return stubborn;
                        },
                        null,
                        40L);

        UmlGpuBackendSupervisor.StartOutcome outcome =
                supervisor.start(
                        new UmlGpuBackendSupervisor.StartRequest(
                                "inst-stuck",
                                "gen-stuck",
                                runtimeDir,
                                fakeBinary,
                                65356,
                                VALID_TOKEN,
                                quota,
                                false,
                                40L,
                                200L));

        assertEquals(UmlGpuBackendSupervisor.State.FALLBACK, outcome.state());
        assertNotNull(outcome.endpointPaths());
        assertTrue(stubborn.isAlive());
        assertEquals(1, supervisor.residualProcessCount());

        // Attempting stop while still un-killable reports UNCONFIRMED and retains residual=1.
        UmlGpuBackendSupervisor.StopEvidence unconfirmed = supervisor.stop(30L);
        assertEquals(UmlGpuBackendSupervisor.StopResult.UNCONFIRMED, unconfirmed.result());
        assertEquals(1, unconfirmed.residualProcessCount());
        assertEquals(1, supervisor.residualProcessCount());

        // Once the OS finally terminates the stubborn process, stop retry reaps and cleans up.
        stubborn.markExited(137);
        UmlGpuBackendSupervisor.StopEvidence confirmed = supervisor.stop(30L);
        assertEquals(UmlGpuBackendSupervisor.StopResult.CONFIRMED, confirmed.result());
        assertTrue(confirmed.reaped());
        assertTrue(confirmed.endpointCleaned());
        assertEquals(0, confirmed.residualProcessCount());
        assertEquals(0, supervisor.residualProcessCount());
        assertFalse(Files.exists(outcome.endpointPaths().endpointDir()));
    }

    @Test
    public void watcherInterruptionWhileAliveDoesNotFalselyDecrementResidualCount()
            throws Exception {
        Path runtimeDir = tempFolder.newFolder("rt-watcher-int").toPath();
        Path fakeBinary = createFakeBinary("libuml_vk_host.so");
        UmlGpuQuotaPolicy quota = UmlGpuQuotaPolicy.forHostRamMb(4096L, 2048L);

        FakeGpuProcess daemon = new FakeGpuProcess(7301L, 0, true, "");
        daemon.exitOnDestroy = true;

        UmlGpuBackendSupervisor supervisor =
                new UmlGpuBackendSupervisor(
                        (argv, env, wd) -> {
                            if (argv.contains("--probe")) {
                                Path probeOut = Path.of(argValue(argv, "--probe-out"));
                                Files.writeString(
                                        probeOut, HARDWARE_PROBE_JSON, StandardCharsets.UTF_8);
                                return new FakeGpuProcess(7300L, 0, false, "");
                            }
                            Path readyFile = Path.of(argValue(argv, "--ready-file"));
                            Files.writeString(
                                    readyFile, "READY 65356 7301\n", StandardCharsets.UTF_8);
                            return daemon;
                        },
                        null,
                        100L);

        UmlGpuBackendSupervisor.StartOutcome outcome =
                supervisor.start(
                        new UmlGpuBackendSupervisor.StartRequest(
                                "inst-watch",
                                "gen-watch",
                                runtimeDir,
                                fakeBinary,
                                65356,
                                VALID_TOKEN,
                                quota,
                                false,
                                500L,
                                500L));
        assertEquals(UmlGpuBackendSupervisor.State.RUNNING, outcome.state());
        assertEquals(1, supervisor.residualProcessCount());

        Thread watcher = supervisor.activeWatcherThreadForTest();
        assertNotNull(watcher);
        watcher.interrupt();
        watcher.join(2_000L);
        assertFalse("watcher should exit after interrupt", watcher.isAlive());

        // Process is still alive, so residualProcessCount MUST remain 1 and state RUNNING.
        assertTrue(daemon.isAlive());
        assertEquals(1, supervisor.residualProcessCount());
        assertEquals(UmlGpuBackendSupervisor.State.RUNNING, supervisor.state());

        // Normal stop still reaps cleanly and brings residualProcessCount to 0.
        UmlGpuBackendSupervisor.StopEvidence stopEv = supervisor.stop(100L);
        assertEquals(UmlGpuBackendSupervisor.StopResult.CONFIRMED, stopEv.result());
        assertEquals(0, supervisor.residualProcessCount());
    }

    @Test
    public void stopDoesNotBlockConcurrentStateReadersWhileAwaitingExit() throws Exception {
        Path runtimeDir = tempFolder.newFolder("rt-nonblock-stop").toPath();
        Path fakeBinary = createFakeBinary("libuml_vk_host.so");
        UmlGpuQuotaPolicy quota = UmlGpuQuotaPolicy.forHostRamMb(4096L, 2048L);
        CountDownLatch destroyEntered = new CountDownLatch(1);

        FakeGpuProcess slowExitDaemon =
                new FakeGpuProcess(7401L, 0, true, "") {
                    @Override
                    public void destroy() {
                        destroyEntered.countDown();
                    }
                };
        slowExitDaemon.exitOnDestroy = false;
        slowExitDaemon.exitOnDestroyForcibly = true;

        UmlGpuBackendSupervisor supervisor =
                new UmlGpuBackendSupervisor(
                        (argv, env, wd) -> {
                            if (argv.contains("--probe")) {
                                Path probeOut = Path.of(argValue(argv, "--probe-out"));
                                Files.writeString(
                                        probeOut, HARDWARE_PROBE_JSON, StandardCharsets.UTF_8);
                                return new FakeGpuProcess(7400L, 0, false, "");
                            }
                            Path readyFile = Path.of(argValue(argv, "--ready-file"));
                            Files.writeString(
                                    readyFile, "READY 65356 7401\n", StandardCharsets.UTF_8);
                            return slowExitDaemon;
                        },
                        null,
                        100L);

        assertEquals(
                UmlGpuBackendSupervisor.State.RUNNING,
                supervisor
                        .start(
                                new UmlGpuBackendSupervisor.StartRequest(
                                        "inst-nonblock",
                                        "gen-nonblock",
                                        runtimeDir,
                                        fakeBinary,
                                        65356,
                                        VALID_TOKEN,
                                        quota,
                                        false,
                                        500L,
                                        500L))
                        .state());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // Stop will block in awaitProcessExit for 800ms grace period.
            Future<UmlGpuBackendSupervisor.StopEvidence> stopFuture =
                    pool.submit(() -> supervisor.stop(800L));
            assertTrue(destroyEntered.await(2, TimeUnit.SECONDS));

            // Concurrent state() read must complete almost immediately (< 150ms), proving lock is NOT held during waitFor.
            long readStartNs = System.nanoTime();
            Future<UmlGpuBackendSupervisor.State> readFuture = pool.submit(supervisor::state);
            UmlGpuBackendSupervisor.State observed = readFuture.get(150, TimeUnit.MILLISECONDS);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - readStartNs);
            assertEquals(UmlGpuBackendSupervisor.State.RUNNING, observed);
            assertTrue("state() read should not block on stop() waitFor: " + elapsedMs + "ms", elapsedMs < 150L);

            slowExitDaemon.markExited(0);
            UmlGpuBackendSupervisor.StopEvidence stopEv = stopFuture.get(2, TimeUnit.SECONDS);
            assertEquals(UmlGpuBackendSupervisor.StopResult.CONFIRMED, stopEv.result());
            assertEquals(UmlGpuBackendSupervisor.State.STOPPED, supervisor.state());
            assertEquals(0, supervisor.residualProcessCount());
        } finally {
            slowExitDaemon.markExited(0);
            pool.shutdownNow();
        }
    }

    @Test
    public void stopOnNeverStartedSupervisorReturnsAlreadyStopped() {
        UmlGpuBackendSupervisor supervisor =
                new UmlGpuBackendSupervisor(UmlGpuProcessFactory.systemDefault(), null, 50L);
        UmlGpuBackendSupervisor.StopEvidence evidence = supervisor.stop(50L);
        assertEquals(UmlGpuBackendSupervisor.StopResult.ALREADY_STOPPED, evidence.result());
        assertEquals(0, evidence.residualProcessCount());
    }

    @Test
    public void osNullFileMatchesCurrentPlatformWithoutJava9RedirectDiscard() {
        java.io.File nullSink = UmlGpuProcessFactory.osNullFile();
        assertNotNull(nullSink);
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        if (os.contains("win")) {
            assertEquals("NUL", nullSink.getPath());
        } else {
            assertEquals("/dev/null", nullSink.getPath());
        }
    }

    @Test
    public void passesCompositeSockWhenConfiguredAndRejectsOverlongCompositePath()
            throws Exception {
        Path runtimeDir = tempFolder.newFolder("rt-comp").toPath();
        Path fakeBinary = createFakeBinary("libuml_vk_host.so");
        UmlGpuQuotaPolicy quota = UmlGpuQuotaPolicy.forHostRamMb(4096L, 2048L);
        List<List<String>> capturedArgvs = Collections.synchronizedList(new ArrayList<>());

        FakeGpuProcess daemon = new FakeGpuProcess(7788L, 0, true, "");
        daemon.exitOnDestroy = true;

        UmlGpuBackendSupervisor supervisor =
                new UmlGpuBackendSupervisor(
                        (argv, env, wd) -> {
                            capturedArgvs.add(List.copyOf(argv));
                            if (argv.contains("--probe")) {
                                Path probeOut = Path.of(argValue(argv, "--probe-out"));
                                Files.writeString(probeOut, HARDWARE_PROBE_JSON, StandardCharsets.UTF_8);
                                return new FakeGpuProcess(7787L, 0, false, "");
                            }
                            Path readyFile = Path.of(argValue(argv, "--ready-file"));
                            Files.writeString(readyFile, "READY 65356 7788\n", StandardCharsets.UTF_8);
                            return daemon;
                        },
                        null,
                        100L);

        Path overlongSock = runtimeDir.resolve("a".repeat(110) + ".sock");
        UmlGpuBackendSupervisor.StartOutcome rejected =
                supervisor.start(
                        new UmlGpuBackendSupervisor.StartRequest(
                                "inst-comp",
                                "gen-bad",
                                runtimeDir,
                                fakeBinary,
                                65356,
                                VALID_TOKEN,
                                quota,
                                true,
                                200L,
                                200L,
                                overlongSock));
        assertEquals(UmlGpuBackendSupervisor.State.UNAVAILABLE, rejected.state());
        assertTrue(rejected.diagnosticReason().contains("sun_path"));
        assertTrue(capturedArgvs.isEmpty());

        Path validCompositeSock =
                UmlGpuEndpointLayout.resolve(
                                runtimeDir,
                                Paths.get("/tmp/c2"),
                                "inst-comp",
                                "gen-ok")
                        .compositeSocketFile();
        UmlGpuBackendSupervisor.StartOutcome started =
                supervisor.start(
                        new UmlGpuBackendSupervisor.StartRequest(
                                "inst-comp",
                                "gen-ok",
                                runtimeDir,
                                fakeBinary,
                                65356,
                                VALID_TOKEN,
                                quota,
                                true,
                                500L,
                                500L,
                                validCompositeSock));
        assertEquals(UmlGpuBackendSupervisor.State.RUNNING, started.state());
        List<String> daemonArgv = capturedArgvs.get(1);
        assertEquals(
                validCompositeSock.toAbsolutePath().normalize().toString(),
                argValue(daemonArgv, "--composite-sock"));
        assertEquals(UmlGpuBackendSupervisor.StopResult.CONFIRMED, supervisor.stop(100L).result());
    }

    private Path createFakeBinary(String name) throws IOException {
        Path file = tempFolder.newFile(name).toPath();
        Files.writeString(file, "#!/bin/sh\n", StandardCharsets.UTF_8);
        file.toFile().setExecutable(true);
        return file;
    }

    private static String argValue(List<String> argv, String flag) {
        int idx = argv.indexOf(flag);
        assertTrue("missing CLI flag " + flag + " in " + argv, idx >= 0 && idx + 1 < argv.size());
        return argv.get(idx + 1);
    }

    private static class FakeGpuProcess implements UmlGpuProcessHandle {
        private final long pid;
        private final AtomicBoolean alive;
        private final AtomicInteger exitCode;
        private final CountDownLatch exitLatch;
        private final byte[] stderrBytes;
        volatile boolean exitOnDestroy;
        volatile boolean exitOnDestroyForcibly;

        FakeGpuProcess(long pid, int exitCode, boolean initiallyAlive, String stderr) {
            this.pid = pid;
            this.exitCode = new AtomicInteger(exitCode);
            this.alive = new AtomicBoolean(initiallyAlive);
            this.exitLatch = new CountDownLatch(initiallyAlive ? 1 : 0);
            this.stderrBytes = stderr.getBytes(StandardCharsets.UTF_8);
        }

        void markExited(int code) {
            exitCode.set(code);
            alive.set(false);
            exitLatch.countDown();
        }

        @Override
        public long pid() {
            return pid;
        }

        @Override
        public boolean isAlive() {
            return alive.get();
        }

        @Override
        public int waitFor() throws InterruptedException {
            exitLatch.await();
            return exitCode.get();
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            return exitLatch.await(timeout, unit);
        }

        @Override
        public int exitValue() {
            if (alive.get()) {
                throw new IllegalThreadStateException("process still alive");
            }
            return exitCode.get();
        }

        @Override
        public void destroy() {
            if (exitOnDestroy) {
                markExited(exitCode.get());
            }
        }

        @Override
        public void destroyForcibly() {
            if (exitOnDestroyForcibly) {
                markExited(exitCode.get());
            }
        }

        @Override
        public InputStream stderr() {
            return new ByteArrayInputStream(stderrBytes);
        }
    }
}
