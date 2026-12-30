package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.net.Uri;
import io.github.nyzeep.orchestella.RuntimeProcessSupervisor.StopResult;
import io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator;
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.BridgeControl;
import io.github.nyzeep.orchestella.runtime.contract.BridgeHandshake;
import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.runtime.contract.StorageContract;
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlBootPlan;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlBridgeAdapter;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlEphemeralRootFixture;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceBudget;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlKernelPayloadContract;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlLaunchSpec;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlProcessFactory;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlProcessHandle;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlReadinessTracker;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlRootReservationRegistry;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlRuntimeSupervisor;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlVolumeInspector;
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.AcceleratorFacts;
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.BatteryState;
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.ThermalState;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle;
import io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig;
import io.github.nyzeep.orchestella.runtime.instance.duallane.LaneClock;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.zip.GZIPOutputStream;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Pure-JVM integration and failure-injection contract suite for W3-01 / R-01:
 * {@link UmlInstanceLauncher}, {@link IsolatedQaExecutionEntry#ensureEphemeralAlpineInstance},
 * {@link BridgeConnector}, {@link PersistentTerminalSessionPool}, and
 * {@link InstanceLaunchCoordinator}.
 */
public final class UmlInstanceLauncherContractTest {
    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.ofEpochMilli(1_789_000_000_000L), ZoneOffset.UTC);
    private static final String TOKEN =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Rule public final TemporaryFolder tmp = new TemporaryFolder();

    private final List<String> cleanupInstanceIds = new ArrayList<>();

    @After
    public void cleanupRegistryAndGuards() {
        for (String id : cleanupInstanceIds) {
            ExecutionSessionRegistry.unregister(id);
            UmlInstanceLauncher.takeLastCleanupResult(id);
            InstanceLaunchGuard.end(id);
        }
        cleanupInstanceIds.clear();
    }

    @Test(timeout = 20_000)
    public void happyPathThreeMilestonesPtyResizeCtrlCCleanExitAndRootReuse() throws Exception {
        Path root = tmp.newFolder("happy").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(new File(filesDir, "instances").mkdirs());
        assertTrue(nativeDir.mkdirs());
        Files.createFile(nativeDir.toPath().resolve("libuml_kernel.so"));
        Files.createFile(nativeDir.toPath().resolve("libuml_stub.so"));

        Path storeDir = filesDir.toPath().resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, FIXED_CLOCK);

        IsolatedQaExecutionEntry qaEntry = new IsolatedQaExecutionEntry(() -> true, () -> 4096);
        InstanceLifecycle.Instance alpine = qaEntry.ensureEphemeralAlpineInstance(
                store, controller, filesDir.toPath().resolve("qa-uml-roots"));
        cleanupInstanceIds.add(alpine.id());
        assertEquals(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                alpine.executionIdentity().strategy().strategy());
        assertEquals(StorageContract.RootVolumeFormat.RAW_SPARSE,
                alpine.executionIdentity().volumeFormat().format());
        assertEquals(alpine.id(), qaEntry.ensureEphemeralAlpineInstance(
                store, controller, filesDir.toPath().resolve("qa-uml-roots")).id());

        byte[] tarGz = buildMinimalAlpineTarGz();
        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicLong monoNanos = new AtomicLong(1_000_000L);
        List<UmlLaunchSpec> capturedSpecs = new ArrayList<>();

        CountDownLatch exitGate = new CountDownLatch(1);
        FakeUmlProcessHandle handle1 = new FakeUmlProcessHandle(4101L, exitGate, 0);
        FakeUmlProcessHandle handle2 = new FakeUmlProcessHandle(4102L, new CountDownLatch(0), 0);
        AtomicInteger spawnCount = new AtomicInteger();
        UmlProcessFactory factory = (spec, cols, rows) -> {
            capturedSpecs.add(spec);
            return spawnCount.getAndIncrement() == 0 ? handle1 : handle2;
        };

        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir, filesDir, factory, registry,
                () -> new ByteArrayInputStream(tarGz),
                () -> monoNanos.addAndGet(1_000_000L),
                500L, 500L, 500L);

        RecordingUmlFaceLane faceLane = new RecordingUmlFaceLane();
        RecordingUi ui = new RecordingUi();
        InstanceLaunchCoordinator coordinator = coordinator(
                store, filesDir, true, launcher, faceLane, ui);

        AtomicReference<Throwable> coordinatorFailure = new AtomicReference<>();
        CountDownLatch launchDone = new CountDownLatch(1);
        Thread coordinatorThread = new Thread(() -> {
            try {
                InstanceLaunchCoordinator.LaunchOutcome outcome = coordinator.launch(alpine);
                if (outcome instanceof InstanceLaunchCoordinator.LaunchOutcome.Failed failed) {
                    coordinatorFailure.set(failed.getFailure());
                }
            } finally {
                launchDone.countDown();
            }
        }, "qa-coordinator-1");
        coordinatorThread.start();

        UmlInstanceLauncher.Session session =
                (UmlInstanceLauncher.Session) awaitRegisteredSession(alpine.id(), 5_000);
        assertEquals(1, spawnCount.get());
        awaitCondition(() -> ui.successes.size() == 1, 3_000, "UI navigation not surfaced");
        assertEquals(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                session.capabilityMatrix().executionStrategy());
        assertEquals("fast-up-arm64", session.kernelProfile());
        assertFalse(session.capabilityMatrix().supports(FullLinuxContract.Capability.GRAPHICS_RFB));
        assertFalse(session.capabilityMatrix().supports(FullLinuxContract.Capability.AUDIO_OUTPUT));
        assertFalse(session.capabilityMatrix().supports(FullLinuxContract.Capability.HARDWARE_ACCELERATION));
        assertFalse(session.capabilityMatrix().supports(FullLinuxContract.Capability.SHARED_DIRECTORY));
        assertEquals(
                FullLinuxContract.CapabilityMatrix.userModeKernelBaseline().performanceBadge(),
                session.capabilityMatrix().performanceBadge());
        assertTrue("ephemeral root must be reserved while live", registry.isReserved(alpine.rootVolume()));
        assertTrue("spec must include console=tty0", capturedSpecs.get(0).argv().contains("console=tty0"));
        // W02·03: the UP payload must never see the ncpus knob, even though the QA entry
        // pins cpuCores=1 — the resolved value stays 1 and the argv keeps its legacy shape.
        assertEquals(1, capturedSpecs.get(0).vcpus());
        assertFalse(capturedSpecs.get(0).smpKernel());
        assertTrue("the UP kernel argv must not carry the ncpus knob",
                capturedSpecs.get(0).argv().stream().noneMatch(arg -> arg.startsWith("ncpus=")));
        assertTrue("ephemeral rootfs must exist while live", Files.isDirectory(session.ephemeralRootDir()));
        assertFalse("ride-along face directory must stay untouched",
                Files.exists(filesDir.toPath().resolve("uml-rootfs")));
        assertEquals(0, faceLane.arms.get());

        // Process has started, but neither Bridge nor shell is ready yet.
        assertEquals(UmlReadinessTracker.Phase.PROCESS_STARTED,
                session.readinessTracker().snapshot().phase());

        // Start guest Bridge v1 adapter on pipe end and guest PTY echo simulator.
        CountDownLatch bridgeResized = new CountDownLatch(1);
        AtomicInteger bridgeResizeCols = new AtomicInteger();
        AtomicInteger bridgeResizeRows = new AtomicInteger();
        AtomicBoolean powerOffCalled = new AtomicBoolean(false);
        CountDownLatch powerReplyConsumed = new CountDownLatch(1);
        handle1.setOnHostControlReadAfterPowerOk(powerReplyConsumed::countDown);
        OutputStream guestControlOut = new java.io.FilterOutputStream(handle1.guestControlOut()) {
            private final StringBuilder outLine = new StringBuilder();
            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                out.write(b, off, len);
                String chunk = new String(b, off, len, StandardCharsets.US_ASCII);
                outLine.append(chunk);
                if (outLine.indexOf("ORCHESTELLA/OK power\n") >= 0 && powerOffCalled.get()) {
                    outLine.setLength(0);
                    out.flush();
                    // Wait until BridgeClient's reader consumes OK power and loops to next read()
                    // so coordinator exit-watcher does not close the pipe before OK power is delivered.
                    try {
                        powerReplyConsumed.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    handle1.alive.set(false);
                    exitGate.countDown();
                } else if (outLine.length() > 256) {
                    outLine.delete(0, outLine.length() - 128);
                }
            }
        };
        Thread guestBridgeThread = new Thread(() -> {
            try {
                UmlBridgeAdapter adapter = new UmlBridgeAdapter(
                        handle1.guestControlIn(),
                        guestControlOut,
                        alpine.bridgeToken(),
                        (cols, rows) -> {
                            bridgeResizeCols.set(cols);
                            bridgeResizeRows.set(rows);
                            if (cols == 120 && rows == 40) {
                                bridgeResized.countDown();
                            }
                            return true;
                        },
                        action -> {
                            if (action == BridgeControl.PowerAction.POWEROFF) {
                                powerOffCalled.set(true);
                            }
                            return true;
                        });
                adapter.serve();
            } catch (IOException ignored) {
            }
        }, "guest-bridge-1");
        guestBridgeThread.setDaemon(true);
        guestBridgeThread.start();

        CountDownLatch ctrlCSaw = new CountDownLatch(1);
        Thread guestPtyThread = new Thread(() -> {
            try {
                byte[] buf = new byte[256];
                int n;
                while ((n = handle1.guestPtyIn().read(buf)) != -1) {
                    for (int i = 0; i < n; i++) {
                        if (buf[i] == 0x03) {
                            ctrlCSaw.countDown();
                            handle1.guestPtyOut().write("^C\r\n".getBytes(StandardCharsets.UTF_8));
                            handle1.guestPtyOut().flush();
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }, "guest-pty-1");
        guestPtyThread.setDaemon(true);
        guestPtyThread.start();

        // Pre-Bridge OSC 133 prompt must not promote SHELL_READY before BRIDGE_READY.
        PersistentTerminalSessionPool.SessionHolder holder =
                PersistentTerminalSessionPool.getInstance().getHolder(alpine.id());
        assertNotNull("session holder must be published in terminal pool", holder);
        CountDownLatch readyLatch = new CountDownLatch(1);
        CountDownLatch initialPongLatch = new CountDownLatch(1);
        CountDownLatch initialResizeLatch = new CountDownLatch(1);
        AtomicReference<Throwable> bridgeServeError = new AtomicReference<>();
        Thread hostBridgeThread = new Thread(() -> {
            try {
                new BridgeConnector().serveSession(
                        session, alpine.bridgeToken(), 80, 24,
                        new BridgeConnector.Events() {
                            @Override public void onReady() { readyLatch.countDown(); }
                            @Override public void onPong() { initialPongLatch.countDown(); }
                            @Override public void onResize(int columns, int rows) { initialResizeLatch.countDown(); }
                        }, null, null, null);
            } catch (Throwable failure) {
                if (readyLatch.getCount() > 0) {
                    bridgeServeError.set(failure);
                }
            }
        }, "host-bridge-connector");
        hostBridgeThread.setDaemon(true);
        hostBridgeThread.start();
        assertTrue("Bridge handshake must succeed", readyLatch.await(5, TimeUnit.SECONDS));
        assertTrue("Bridge initial ping must succeed", initialPongLatch.await(5, TimeUnit.SECONDS));
        assertTrue("Bridge initial 80x24 resize must settle before 120x40 check",
                initialResizeLatch.await(5, TimeUnit.SECONDS));
        assertNull(bridgeServeError.get());
        assertTrue(session.readinessTracker().snapshot().bridgeReady());

        // Guest sends OSC 133 prompt after Bridge READY -> SHELL_READY milestone reached.
        String prompt = "\u001b]133;A;orchestella=1\u0007root@qa-uml-alpine:~# \u001b]133;B\u0007";
        handle1.guestPtyOut().write(prompt.getBytes(StandardCharsets.UTF_8));
        handle1.guestPtyOut().flush();
        awaitCondition(() -> session.readinessTracker().snapshot().shellReady(), 5_000,
                "SHELL_READY never observed");

        // Verify TIOCSWINSZ resize + Bridge resize + Ctrl-C delivery.
        assertTrue(session.resizeTerminalHost(120, 40));
        assertEquals(120, handle1.resizeCols.get());
        assertEquals(40, handle1.resizeRows.get());
        BridgeClient.Result resizeRes = session.bridgeClient().resize(120, 40);
        assertTrue(resizeRes.accepted());
        assertTrue(bridgeResized.await(3, TimeUnit.SECONDS));
        assertEquals(120, bridgeResizeCols.get());
        assertEquals(40, bridgeResizeRows.get());

        holder.sendBytes(new byte[] {0x03});
        assertTrue("Ctrl-C byte must reach UML PTY", ctrlCSaw.await(3, TimeUnit.SECONDS));
        awaitCondition(() -> holder.getTranscript().contains("^C"), 3_000,
                "PTY echo missing ^C");

        // Trigger clean guest shutdown and confirm coordinator releases root + ephemeral dir.
        session.terminate();
        assertTrue(powerOffCalled.get());
        UmlInstanceLauncher.Session.ShutdownEvidence shutdownEvidence = session.lastShutdownEvidence();
        assertNotNull("terminate must record structured shutdown evidence", shutdownEvidence);
        assertEquals(UmlInstanceLauncher.Session.GuestPoweroffOutcome.ACCEPTED,
                shutdownEvidence.guestPoweroffOutcome());
        assertTrue("clean guest poweroff must exit before host fallback destroy()",
                shutdownEvidence.guestExitedBeforeHostStop());
        assertFalse("clean guest poweroff must not require host fallback kill",
                shutdownEvidence.hostFallbackStopUsed());
        assertTrue("shutdown must release root reservation", shutdownEvidence.rootReleased());
        assertTrue("Coordinator launch thread must finish after guest exit",
                launchDone.await(5, TimeUnit.SECONDS));
        assertNull(coordinatorFailure.get());
        awaitCondition(
                () -> isStopped(store, alpine.id())
                        && !registry.isReserved(alpine.rootVolume())
                        && ExecutionSessionRegistry.get(alpine.id()) == null
                        && !InstanceLaunchGuard.isInFlight(alpine.id()),
                5_000, "coordinator exit-watcher did not transition instance1 to STOPPED and release root");
        assertFalse("ephemeral rootfs must be cleaned after reap",
                Files.exists(session.ephemeralRootDir()));

        // Timeline must contain UML_STARTED, SESSION_REGISTERED, BRIDGE_READY, SHELL_READY, STOP_CONFIRMED.
        Path timelineFile = filesDir.toPath().resolve("runtime").resolve(alpine.id())
                .resolve(LaunchTimeline.FILE_NAME);
        String timelineLine = String.join("\n", Files.readAllLines(timelineFile, StandardCharsets.UTF_8));
        assertTrue(timelineLine.contains("\"UML_STARTED\""));
        assertTrue(timelineLine.contains("\"SESSION_REGISTERED\""));
        assertTrue(timelineLine.contains("\"BRIDGE_READY\""));
        assertTrue(timelineLine.contains("\"SHELL_READY\""));
        assertTrue(timelineLine.contains("\"STOP_CONFIRMED\""));

        // Reuse the same persistent instance metadata & root volume for a second launch.
        InstanceLaunchCoordinator.LaunchOutcome second = coordinator.launch(store.load(alpine.id()));
        assertTrue(second instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched);
        assertEquals(2, spawnCount.get());
        awaitCondition(
                () -> isStopped(store, alpine.id())
                        && !registry.isReserved(alpine.rootVolume())
                        && ExecutionSessionRegistry.get(alpine.id()) == null
                        && !InstanceLaunchGuard.isInFlight(alpine.id()),
                5_000, "second coordinator launch did not finish transitioning to STOPPED and release root");
    }

    @Test(timeout = 15_000)
    public void terminateWhileBridgeReauthenticatingStillSendsGuestPoweroff() throws Exception {
        Path root = tmp.newFolder("reauth-terminate").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(filesDir.mkdirs());
        assertTrue(nativeDir.mkdirs());
        Path runtimeDir = root.resolve("runtime");
        Path rootVol = root.resolve("qa-uml.raw");
        Files.createFile(rootVol);
        String id = UUID.randomUUID().toString();
        cleanupInstanceIds.add(id);

        byte[] tarGz = buildMinimalAlpineTarGz();
        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        CountDownLatch exitGate = new CountDownLatch(1);
        FakeUmlProcessHandle handle = new FakeUmlProcessHandle(4199L, exitGate, 0);
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir, filesDir, (spec, cols, rows) -> handle, registry,
                () -> new ByteArrayInputStream(tarGz), System::nanoTime,
                200L, 200L, 200L);

        InstanceStrategyLauncher.LaunchParameters params = new InstanceStrategyLauncher.LaunchParameters(
                id, TOKEN, "alpine-minirootfs.tar.gz", rootVol.toString(),
                runtimeDir.toString(), root.toString(),
                "orchestellaqa", VmHardwareConfig.defaultConfig());
        UmlInstanceLauncher.Session session = (UmlInstanceLauncher.Session) launcher.launch(params);

        CountDownLatch enteredSecondHello = new CountDownLatch(1);
        CountDownLatch releaseSecondHello = new CountDownLatch(1);
        AtomicInteger helloCount = new AtomicInteger();
        AtomicBoolean powerOffCalled = new AtomicBoolean(false);
        InputStream gatedControlIn = new java.io.FilterInputStream(handle.guestControlIn()) {
            private final StringBuilder line = new StringBuilder();
            @Override
            public int read() throws IOException {
                int b = super.read();
                if (b >= 0) {
                    line.append((char) b);
                    if (b == '\n') {
                        String text = line.toString();
                        line.setLength(0);
                        if (text.startsWith("ORCHESTELLA/HELLO ") && helloCount.incrementAndGet() == 2) {
                            enteredSecondHello.countDown();
                            try {
                                releaseSecondHello.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    }
                }
                return b;
            }
        };

        Thread guestBridge = new Thread(() -> {
            try {
                new UmlBridgeAdapter(
                        gatedControlIn,
                        handle.guestControlOut(),
                        TOKEN,
                        (cols, rows) -> true,
                        action -> {
                            if (action == BridgeControl.PowerAction.POWEROFF) {
                                powerOffCalled.set(true);
                                handle.alive.set(false);
                                exitGate.countDown();
                            }
                            return true;
                        }).serve();
            } catch (IOException ignored) {
            }
        }, "guest-bridge-reauth-race");
        guestBridge.setDaemon(true);
        guestBridge.start();

        BridgeClient client = session.bridgeClient();
        client.startResponsePump(line -> "ORCHESTELLA/ERROR unsupported-command\n", 1500L, 1500L, 100L);
        assertTrue(client.handshake(TOKEN).accepted());

        AtomicReference<Throwable> resizeError = new AtomicReference<>();
        CountDownLatch resizeDone = new CountDownLatch(1);
        Thread concurrentResize = new Thread(() -> {
            try {
                assertTrue(client.resize(80, 24).accepted());
            } catch (Throwable failure) {
                resizeError.set(failure);
            } finally {
                resizeDone.countDown();
                try {
                    // Keep PipedOutputStream writer thread alive until shutdown completes.
                    exitGate.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
            }
        }, "concurrent-bridge-resize");
        concurrentResize.setDaemon(true);
        concurrentResize.start();

        assertTrue("concurrent resize must enter reauthenticate()",
                enteredSecondHello.await(3, TimeUnit.SECONDS));
        assertEquals("reauthenticating", client.readinessState());
        assertFalse("isReady() is transiently false while reauthenticating", client.isReady());

        AtomicReference<Throwable> terminateError = new AtomicReference<>();
        CountDownLatch terminateDone = new CountDownLatch(1);
        Thread terminateThread = new Thread(() -> {
            try {
                session.terminate();
            } catch (Throwable failure) {
                terminateError.set(failure);
            } finally {
                terminateDone.countDown();
            }
        }, "concurrent-terminate");
        terminateThread.start();

        awaitCondition(
                () -> terminateThread.getState() == Thread.State.BLOCKED || !terminateThread.isAlive(),
                3_000,
                "terminate thread neither blocked on BridgeClient nor exited");
        releaseSecondHello.countDown();

        assertTrue("terminate must complete", terminateDone.await(5, TimeUnit.SECONDS));
        assertNull("terminate must not throw", terminateError.get());
        assertTrue("concurrent resize must finish cleanly", resizeDone.await(5, TimeUnit.SECONDS));
        assertNull("concurrent resize must succeed before poweroff", resizeError.get());
        assertTrue("guest POWEROFF must be invoked even when terminate races reauthenticate()",
                powerOffCalled.get());
        assertFalse("root reservation must be released after terminate()", registry.isReserved(rootVol));
        UmlInstanceLauncher.Session.ShutdownEvidence evidence = session.lastShutdownEvidence();
        assertNotNull(evidence);
        assertEquals(UmlInstanceLauncher.Session.GuestPoweroffOutcome.ACCEPTED,
                evidence.guestPoweroffOutcome());
        assertTrue(evidence.guestExitedBeforeHostStop());
        assertFalse(evidence.hostFallbackStopUsed());
        assertTrue(evidence.rootReleased());
        ExecutionSessionRegistry.unregister(id);
    }

    @Test(timeout = 15_000)
    public void terminateHandlesLatePoweroffResponseWithinAndBeyondTimeout() throws Exception {
        byte[] tarGz = buildMinimalAlpineTarGz();

        // 1. Late OK power reply arriving within responseTimeoutMs -> clean guest poweroff, no host fallback.
        {
            Path root = tmp.newFolder("late-power-within").toPath();
            File filesDir = root.resolve("files").toFile();
            File nativeDir = root.resolve("native").toFile();
            assertTrue(filesDir.mkdirs());
            assertTrue(nativeDir.mkdirs());
            Path rootVol = root.resolve("qa-uml.raw");
            Files.createFile(rootVol);
            String id = UUID.randomUUID().toString();
            cleanupInstanceIds.add(id);

            UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
            CountDownLatch exitGate = new CountDownLatch(1);
            FakeUmlProcessHandle handle = new FakeUmlProcessHandle(4211L, exitGate, 0);
            UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                    nativeDir, filesDir, (spec, cols, rows) -> handle, registry,
                    () -> new ByteArrayInputStream(tarGz), System::nanoTime,
                    200L, 200L, 200L);
            UmlInstanceLauncher.Session session = (UmlInstanceLauncher.Session) launcher.launch(
                    new InstanceStrategyLauncher.LaunchParameters(
                            id, TOKEN, "alpine-minirootfs.tar.gz", rootVol.toString(),
                            root.resolve("runtime").toString(), root.toString(),
                            "orchestellaqa", VmHardwareConfig.defaultConfig()));

            CountDownLatch powerReceived = new CountDownLatch(1);
            CountDownLatch allowPowerReply = new CountDownLatch(1);
            AtomicBoolean powerOffCalled = new AtomicBoolean(false);
            OutputStream delayedGuestOut = new java.io.FilterOutputStream(handle.guestControlOut()) {
                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    String s = new String(b, off, len, StandardCharsets.US_ASCII);
                    if (s.contains("ORCHESTELLA/OK power")) {
                        try {
                            allowPowerReply.await(3, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        out.write(b, off, len);
                        out.flush();
                        handle.alive.set(false);
                        exitGate.countDown();
                        return;
                    }
                    out.write(b, off, len);
                }
            };
            Thread guest = new Thread(() -> {
                try {
                    new UmlBridgeAdapter(
                            handle.guestControlIn(), delayedGuestOut, TOKEN,
                            (c, r) -> true,
                            action -> {
                                if (action == BridgeControl.PowerAction.POWEROFF) {
                                    powerOffCalled.set(true);
                                    powerReceived.countDown();
                                }
                                return true;
                            }).serve();
                } catch (IOException ignored) {
                }
            }, "guest-bridge-late-ok");
            guest.setDaemon(true);
            guest.start();

            BridgeClient client = session.bridgeClient();
            client.startResponsePump(line -> "ORCHESTELLA/ERROR unsupported-command\n", 1500L, 1500L, 100L);
            assertTrue(client.handshake(TOKEN).accepted());

            AtomicReference<Throwable> err = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            Thread term = new Thread(() -> {
                try { session.terminate(); } catch (Throwable t) { err.set(t); } finally { done.countDown(); }
            }, "term-late-within");
            term.start();
            assertTrue("guest must receive POWEROFF before reply is released",
                    powerReceived.await(3, TimeUnit.SECONDS));
            assertEquals("terminate must wait for delayed OK power", 1, done.getCount());
            allowPowerReply.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertNull(err.get());
            assertTrue(powerOffCalled.get());
            UmlInstanceLauncher.Session.ShutdownEvidence ev = session.lastShutdownEvidence();
            assertNotNull(ev);
            assertEquals(UmlInstanceLauncher.Session.GuestPoweroffOutcome.ACCEPTED, ev.guestPoweroffOutcome());
            assertTrue(ev.guestExitedBeforeHostStop());
            assertFalse(ev.hostFallbackStopUsed());
            assertTrue(ev.rootReleased());
            assertFalse(registry.isReserved(rootVol));
            ExecutionSessionRegistry.unregister(id);
        }

        // 2. Reply withheld beyond responseTimeoutMs -> TRANSPORT_FAILED + host fallback stops and releases root.
        {
            Path root = tmp.newFolder("late-power-timeout").toPath();
            File filesDir = root.resolve("files").toFile();
            File nativeDir = root.resolve("native").toFile();
            assertTrue(filesDir.mkdirs());
            assertTrue(nativeDir.mkdirs());
            Path rootVol = root.resolve("qa-uml.raw");
            Files.createFile(rootVol);
            String id = UUID.randomUUID().toString();
            cleanupInstanceIds.add(id);

            UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
            CountDownLatch exitGate = new CountDownLatch(1);
            FakeUmlProcessHandle handle = new FakeUmlProcessHandle(4212L, exitGate, 0);
            UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                    nativeDir, filesDir, (spec, cols, rows) -> handle, registry,
                    () -> new ByteArrayInputStream(tarGz), System::nanoTime,
                    200L, 200L, 500L);
            UmlInstanceLauncher.Session session = (UmlInstanceLauncher.Session) launcher.launch(
                    new InstanceStrategyLauncher.LaunchParameters(
                            id, TOKEN, "alpine-minirootfs.tar.gz", rootVol.toString(),
                            root.resolve("runtime").toString(), root.toString(),
                            "orchestellaqa", VmHardwareConfig.defaultConfig()));

            CountDownLatch powerReceived = new CountDownLatch(1);
            CountDownLatch withholdReply = new CountDownLatch(1);
            Thread guest = new Thread(() -> {
                try {
                    new UmlBridgeAdapter(
                            handle.guestControlIn(),
                            new java.io.FilterOutputStream(handle.guestControlOut()) {
                                @Override
                                public void write(byte[] b, int off, int len) throws IOException {
                                    String s = new String(b, off, len, StandardCharsets.US_ASCII);
                                    if (s.contains("ORCHESTELLA/OK power")) {
                                        try { withholdReply.await(5, TimeUnit.SECONDS); }
                                        catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                                    }
                                    out.write(b, off, len);
                                }
                            },
                            TOKEN,
                            (c, r) -> true,
                            action -> {
                                if (action == BridgeControl.PowerAction.POWEROFF) {
                                    powerReceived.countDown();
                                }
                                return true;
                            }).serve();
                } catch (IOException ignored) {
                }
            }, "guest-bridge-timeout");
            guest.setDaemon(true);
            guest.start();

            BridgeClient client = session.bridgeClient();
            client.startResponsePump(line -> "ORCHESTELLA/ERROR unsupported-command\n", 150L, 1000L, 50L);
            assertTrue(client.handshake(TOKEN).accepted());

            session.terminate();
            withholdReply.countDown();
            assertTrue("guest received POWEROFF before timeout fallback",
                    powerReceived.await(1, TimeUnit.SECONDS));
            UmlInstanceLauncher.Session.ShutdownEvidence ev = session.lastShutdownEvidence();
            assertNotNull(ev);
            assertEquals(UmlInstanceLauncher.Session.GuestPoweroffOutcome.TRANSPORT_FAILED,
                    ev.guestPoweroffOutcome());
            assertNotNull(ev.failureDetail());
            assertFalse("timed-out guest was stopped via host fallback, never masqueraded as clean poweroff",
                    ev.guestExitedBeforeHostStop());
            assertTrue(ev.hostFallbackStopUsed());
            assertTrue(ev.rootReleased());
            assertFalse(registry.isReserved(rootVol));
            ExecutionSessionRegistry.unregister(id);
        }
    }

    @Test(timeout = 15_000)
    public void terminateFallsBackCleanlyWhenBridgeDisconnectedBeforeOrDuringPoweroff() throws Exception {
        byte[] tarGz = buildMinimalAlpineTarGz();

        // 1. Disconnected before terminate() -> SKIPPED_NOT_AUTHENTICATED, host fallback releases root.
        {
            Path root = tmp.newFolder("bridge-disc-before").toPath();
            File filesDir = root.resolve("files").toFile();
            File nativeDir = root.resolve("native").toFile();
            assertTrue(filesDir.mkdirs());
            assertTrue(nativeDir.mkdirs());
            Path rootVol = root.resolve("qa-uml.raw");
            Files.createFile(rootVol);
            String id = UUID.randomUUID().toString();
            cleanupInstanceIds.add(id);

            UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
            FakeUmlProcessHandle handle = new FakeUmlProcessHandle(4221L, new CountDownLatch(1), 0);
            UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                    nativeDir, filesDir, (spec, cols, rows) -> handle, registry,
                    () -> new ByteArrayInputStream(tarGz), System::nanoTime,
                    150L, 150L, 150L);
            UmlInstanceLauncher.Session session = (UmlInstanceLauncher.Session) launcher.launch(
                    new InstanceStrategyLauncher.LaunchParameters(
                            id, TOKEN, "alpine-minirootfs.tar.gz", rootVol.toString(),
                            root.resolve("runtime").toString(), root.toString(),
                            "orchestellaqa", VmHardwareConfig.defaultConfig()));

            Thread guest = new Thread(() -> {
                try {
                    new UmlBridgeAdapter(
                            handle.guestControlIn(), handle.guestControlOut(), TOKEN,
                            (c, r) -> true, a -> true).serve();
                } catch (IOException ignored) {
                }
            }, "guest-bridge-disc-before");
            guest.setDaemon(true);
            guest.start();

            BridgeClient client = session.bridgeClient();
            client.startResponsePump(line -> "ORCHESTELLA/ERROR unsupported-command\n", 1000L, 1000L, 50L);
            assertTrue(client.handshake(TOKEN).accepted());
            handle.guestControlOut().close();
            awaitCondition(() -> !client.isControlAuthenticated(), 3_000,
                    "bridge disconnect was not observed before terminate()");

            session.terminate();
            UmlInstanceLauncher.Session.ShutdownEvidence ev = session.lastShutdownEvidence();
            assertNotNull(ev);
            assertEquals(UmlInstanceLauncher.Session.GuestPoweroffOutcome.SKIPPED_NOT_AUTHENTICATED,
                    ev.guestPoweroffOutcome());
            assertTrue(ev.hostFallbackStopUsed());
            assertTrue(ev.rootReleased());
            assertFalse(registry.isReserved(rootVol));
            ExecutionSessionRegistry.unregister(id);
        }

        // 2. Disconnected mid-POWEROFF -> TRANSPORT_FAILED, host fallback stops immediately without 8s stall.
        {
            Path root = tmp.newFolder("bridge-disc-during").toPath();
            File filesDir = root.resolve("files").toFile();
            File nativeDir = root.resolve("native").toFile();
            assertTrue(filesDir.mkdirs());
            assertTrue(nativeDir.mkdirs());
            Path rootVol = root.resolve("qa-uml.raw");
            Files.createFile(rootVol);
            String id = UUID.randomUUID().toString();
            cleanupInstanceIds.add(id);

            UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
            FakeUmlProcessHandle handle = new FakeUmlProcessHandle(4222L, new CountDownLatch(1), 0);
            UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                    nativeDir, filesDir, (spec, cols, rows) -> handle, registry,
                    () -> new ByteArrayInputStream(tarGz), System::nanoTime,
                    150L, 150L, 150L);
            UmlInstanceLauncher.Session session = (UmlInstanceLauncher.Session) launcher.launch(
                    new InstanceStrategyLauncher.LaunchParameters(
                            id, TOKEN, "alpine-minirootfs.tar.gz", rootVol.toString(),
                            root.resolve("runtime").toString(), root.toString(),
                            "orchestellaqa", VmHardwareConfig.defaultConfig()));

            AtomicBoolean powerSeen = new AtomicBoolean(false);
            Thread guest = new Thread(() -> {
                try {
                    new UmlBridgeAdapter(
                            handle.guestControlIn(), handle.guestControlOut(), TOKEN,
                            (c, r) -> true,
                            action -> {
                                if (action == BridgeControl.PowerAction.POWEROFF) {
                                    powerSeen.set(true);
                                    try { handle.guestControlOut().close(); } catch (IOException ignored) { }
                                }
                                return true;
                            }).serve();
                } catch (IOException ignored) {
                }
            }, "guest-bridge-disc-during");
            guest.setDaemon(true);
            guest.start();

            BridgeClient client = session.bridgeClient();
            client.startResponsePump(line -> "ORCHESTELLA/ERROR unsupported-command\n", 1000L, 1000L, 50L);
            assertTrue(client.handshake(TOKEN).accepted());

            long startNanos = System.nanoTime();
            session.terminate();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue("mid-POWEROFF disconnect must not wait 8s systemd window (elapsedMs=" + elapsedMs + ")",
                    elapsedMs < 3_000L);
            assertTrue(powerSeen.get());
            UmlInstanceLauncher.Session.ShutdownEvidence ev = session.lastShutdownEvidence();
            assertNotNull(ev);
            assertEquals(UmlInstanceLauncher.Session.GuestPoweroffOutcome.TRANSPORT_FAILED,
                    ev.guestPoweroffOutcome());
            assertTrue(ev.hostFallbackStopUsed());
            assertTrue(ev.rootReleased());
            assertFalse(registry.isReserved(rootVol));
            ExecutionSessionRegistry.unregister(id);
        }
    }

    @Test(timeout = 15_000)
    public void terminateWhenProcessAlreadyExitedSkipsPoweroffAndReleasesRoot() throws Exception {
        Path root = tmp.newFolder("already-exited").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(filesDir.mkdirs());
        assertTrue(nativeDir.mkdirs());
        Path rootVol = root.resolve("qa-uml.raw");
        Files.createFile(rootVol);
        String id = UUID.randomUUID().toString();
        cleanupInstanceIds.add(id);

        byte[] tarGz = buildMinimalAlpineTarGz();
        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        CountDownLatch exitGate = new CountDownLatch(1);
        FakeUmlProcessHandle handle = new FakeUmlProcessHandle(4231L, exitGate, 0);
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir, filesDir, (spec, cols, rows) -> handle, registry,
                () -> new ByteArrayInputStream(tarGz), System::nanoTime,
                200L, 200L, 200L);
        UmlInstanceLauncher.Session session = (UmlInstanceLauncher.Session) launcher.launch(
                new InstanceStrategyLauncher.LaunchParameters(
                        id, TOKEN, "alpine-minirootfs.tar.gz", rootVol.toString(),
                        root.resolve("runtime").toString(), root.toString(),
                        "orchestellaqa", VmHardwareConfig.defaultConfig()));

        AtomicBoolean powerOffCalled = new AtomicBoolean(false);
        Thread guest = new Thread(() -> {
            try {
                new UmlBridgeAdapter(
                        handle.guestControlIn(), handle.guestControlOut(), TOKEN,
                        (c, r) -> true,
                        action -> {
                            powerOffCalled.set(true);
                            return true;
                        }).serve();
            } catch (IOException ignored) {
            }
        }, "guest-bridge-already-exited");
        guest.setDaemon(true);
        guest.start();

        BridgeClient client = session.bridgeClient();
        client.startResponsePump(line -> "ORCHESTELLA/ERROR unsupported-command\n", 4000L, 4000L, 100L);
        assertTrue(client.handshake(TOKEN).accepted());

        // Process dies before terminate() while control pipe is still open.
        handle.alive.set(false);
        exitGate.countDown();

        long startNanos = System.nanoTime();
        session.terminate();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertTrue("terminate() on exited process must not block on Bridge timeout (elapsedMs=" + elapsedMs + ")",
                elapsedMs < 2_000L);
        assertFalse("already-exited process must not receive POWEROFF", powerOffCalled.get());
        UmlInstanceLauncher.Session.ShutdownEvidence ev = session.lastShutdownEvidence();
        assertNotNull(ev);
        assertEquals(UmlInstanceLauncher.Session.GuestPoweroffOutcome.SKIPPED_ALREADY_EXITED,
                ev.guestPoweroffOutcome());
        assertTrue(ev.guestExitedBeforeHostStop());
        assertFalse(ev.hostFallbackStopUsed());
        assertEquals(StopResult.ALREADY_STOPPED, ev.stopResult());
        assertTrue(ev.rootReleased());
        assertFalse(registry.isReserved(rootVol));
        ExecutionSessionRegistry.unregister(id);
    }

    @Test(timeout = 15_000)
    public void terminateRepeatedConcurrentlyAndSequentiallySendsSinglePoweroffAndKeepsGracefulWindow()
            throws Exception {
        Path root = tmp.newFolder("repeat-terminate").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(filesDir.mkdirs());
        assertTrue(nativeDir.mkdirs());
        Path rootVol = root.resolve("qa-uml.raw");
        Files.createFile(rootVol);
        String id = UUID.randomUUID().toString();
        cleanupInstanceIds.add(id);

        byte[] tarGz = buildMinimalAlpineTarGz();
        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        CountDownLatch exitGate = new CountDownLatch(1);
        FakeUmlProcessHandle handle = new FakeUmlProcessHandle(4241L, exitGate, 0);
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir, filesDir, (spec, cols, rows) -> handle, registry,
                () -> new ByteArrayInputStream(tarGz), System::nanoTime,
                200L, 200L, 200L);
        UmlInstanceLauncher.Session session = (UmlInstanceLauncher.Session) launcher.launch(
                new InstanceStrategyLauncher.LaunchParameters(
                        id, TOKEN, "alpine-minirootfs.tar.gz", rootVol.toString(),
                        root.resolve("runtime").toString(), root.toString(),
                        "orchestellaqa", VmHardwareConfig.defaultConfig()));

        AtomicInteger powerOffCount = new AtomicInteger();
        CountDownLatch powerAcked = new CountDownLatch(1);
        CountDownLatch releaseGuestExit = new CountDownLatch(1);
        Thread guest = new Thread(() -> {
            try {
                new UmlBridgeAdapter(
                        handle.guestControlIn(), handle.guestControlOut(), TOKEN,
                        (c, r) -> true,
                        action -> {
                            if (action == BridgeControl.PowerAction.POWEROFF) {
                                powerOffCount.incrementAndGet();
                                Thread delayedExit = new Thread(() -> {
                                    powerAcked.countDown();
                                    try { releaseGuestExit.await(5, TimeUnit.SECONDS); }
                                    catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                                    handle.alive.set(false);
                                    exitGate.countDown();
                                }, "delayed-guest-halt");
                                delayedExit.setDaemon(true);
                                delayedExit.start();
                            }
                            return true;
                        }).serve();
            } catch (IOException ignored) {
            }
        }, "guest-bridge-repeat");
        guest.setDaemon(true);
        guest.start();

        BridgeClient client = session.bridgeClient();
        client.startResponsePump(line -> "ORCHESTELLA/ERROR unsupported-command\n", 1500L, 1500L, 100L);
        assertTrue(client.handshake(TOKEN).accepted());

        AtomicReference<Throwable> err1 = new AtomicReference<>();
        AtomicReference<Throwable> err2 = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(2);
        Thread first = new Thread(() -> {
            try { session.terminate(); } catch (Throwable t) { err1.set(t); } finally { done.countDown(); }
        }, "terminate-1");
        first.start();

        assertTrue("first terminate must deliver POWEROFF", powerAcked.await(3, TimeUnit.SECONDS));
        Thread second = new Thread(() -> {
            try { session.terminate(); } catch (Throwable t) { err2.set(t); } finally { done.countDown(); }
        }, "terminate-2");
        second.start();

        // Second concurrent terminate() must block behind first instead of prematurely killing the guest.
        awaitCondition(() -> second.getState() == Thread.State.BLOCKED, 3_000,
                "second concurrent terminate() did not serialize behind first");
        assertTrue("guest must stay alive while graceful shutdown window is held", handle.isAlive());
        assertEquals("concurrent terminate() must not send duplicate POWEROFF", 1, powerOffCount.get());

        releaseGuestExit.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertNull(err1.get());
        assertNull(err2.get());
        assertEquals(1, powerOffCount.get());

        // Sequential repeat after confirmed stop is idempotent and preserves primary ACCEPTED evidence.
        session.terminate();
        assertEquals(1, powerOffCount.get());
        UmlInstanceLauncher.Session.ShutdownEvidence ev = session.lastShutdownEvidence();
        assertNotNull(ev);
        assertEquals(UmlInstanceLauncher.Session.GuestPoweroffOutcome.ACCEPTED, ev.guestPoweroffOutcome());
        assertTrue(ev.guestExitedBeforeHostStop());
        assertFalse(ev.hostFallbackStopUsed());
        assertTrue(ev.rootReleased());
        assertFalse(registry.isReserved(rootVol));
        ExecutionSessionRegistry.unregister(id);
    }

    @Test(timeout = 15_000)
    public void bridgeUnsupportedVersionUnauthorizedAndTimeoutNeverPromoteReady() throws Exception {
        byte[] tarGz = buildMinimalAlpineTarGz();

        // 1. Unsupported version rejection over Bridge pipe must never promote BRIDGE_READY / SHELL_READY.
        assertBridgeRejectionNeverPromotesReady(
                tarGz,
                handle -> "ORCHESTELLA/ERROR unsupported-version\n",
                false);

        // 2. Unauthorized rejection over Bridge pipe must never promote BRIDGE_READY / SHELL_READY.
        assertBridgeRejectionNeverPromotesReady(
                tarGz,
                handle -> "ORCHESTELLA/ERROR unauthorized\n",
                false);

        // 3. Handshake timeout must notify READINESS_FAILED and keep SHELL_READY false even after OSC 133 prompt.
        assertBridgeRejectionNeverPromotesReady(
                tarGz,
                null,
                true);
    }

    private void assertBridgeRejectionNeverPromotesReady(
            byte[] tarGz,
            java.util.function.Function<FakeUmlProcessHandle, String> errorLineFactory,
            boolean simulateTimeout) throws Exception {
        Path root = tmp.newFolder().toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(filesDir.mkdirs());
        assertTrue(nativeDir.mkdirs());
        Path runtimeDir = root.resolve("runtime");
        Path rootVol = root.resolve("qa-uml.raw");
        Files.createFile(rootVol);
        String id = UUID.randomUUID().toString();
        cleanupInstanceIds.add(id);

        CountDownLatch exitGate = new CountDownLatch(1);
        FakeUmlProcessHandle handle = new FakeUmlProcessHandle(4200L, exitGate, 0);
        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir, filesDir, (spec, cols, rows) -> handle, registry,
                () -> new ByteArrayInputStream(tarGz), System::nanoTime,
                200L, 200L, 200L);

        InstanceStrategyLauncher.LaunchParameters params = new InstanceStrategyLauncher.LaunchParameters(
                id, TOKEN, "alpine-minirootfs.tar.gz", rootVol.toString(),
                runtimeDir.toString(), root.toString(),
                "orchestellaqa", VmHardwareConfig.defaultConfig());

        UmlInstanceLauncher.Session session = (UmlInstanceLauncher.Session) launcher.launch(params);
        try {
            if (simulateTimeout) {
                session.bridgeClient().startResponsePump(null, 80L);
                try {
                    new BridgeConnector().serveSession(
                            session, TOKEN, 80, 24, null, null, null, null);
                    fail("stalled handshake must time out");
                } catch (IOException expectedTimeout) {
                    // Expected timeout through BridgeConnector.serveSession.
                }
            } else {
                Thread responder = new Thread(() -> {
                    try {
                        byte[] buf = new byte[256];
                        while (handle.guestControlIn().read(buf) != -1) {
                            String err = errorLineFactory.apply(handle);
                            handle.guestControlOut().write(err.getBytes(StandardCharsets.US_ASCII));
                            handle.guestControlOut().flush();
                        }
                    } catch (IOException ignored) {
                    }
                });
                responder.setDaemon(true);
                responder.start();
                try {
                    BridgeConnector.Session rejected = new BridgeConnector().serveSession(
                            session, TOKEN, 80, 24, null, null, null, null);
                    assertTrue("rejected handshake must return non-zero outcome",
                            rejected.outcome != 0);
                } catch (IOException expected) {
                    // Transport-level error/timeout rejection is also valid.
                }
            }

            // Even if PTY emits a full OSC 133 prompt, readiness stays rejected/unpromoted.
            session.markShellReady();
            UmlReadinessTracker.Snapshot snapshot = session.readinessTracker().snapshot();
            assertFalse("rejected Bridge must never be bridgeReady", snapshot.bridgeReady());
            assertFalse("rejected Bridge must never promote shellReady", snapshot.shellReady());
            assertEquals(UmlReadinessTracker.Phase.FAILED, snapshot.phase());
            if (simulateTimeout) {
                assertEquals(UmlReadinessTracker.RejectionReason.TIMEOUT, snapshot.rejectionReason());
            } else {
                assertEquals(UmlReadinessTracker.RejectionReason.UNAUTHORIZED, snapshot.rejectionReason());
            }
        } finally {
            exitGate.countDown();
            handle.alive.set(false);
            session.stopRuntime(200L);
        }
    }

    @Test(timeout = 15_000)
    public void unconfirmedStopRetainsRunningMetadataAndRootReservationUntilReaped() throws Exception {
        Path root = tmp.newFolder("unconfirmed").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(new File(filesDir, "instances").mkdirs());
        assertTrue(nativeDir.mkdirs());
        Path storeDir = filesDir.toPath().resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, FIXED_CLOCK);

        IsolatedQaExecutionEntry qaEntry = new IsolatedQaExecutionEntry(() -> true, () -> 4096);
        InstanceLifecycle.Instance alpine = qaEntry.ensureEphemeralAlpineInstance(
                store, controller, filesDir.toPath().resolve("qa-uml-roots"));
        cleanupInstanceIds.add(alpine.id());

        byte[] tarGz = buildMinimalAlpineTarGz();
        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();

        // Stubborn process ignores SIGTERM/SIGKILL until unlocked manually.
        CountDownLatch exitGate = new CountDownLatch(1);
        FakeUmlProcessHandle stubborn = new FakeUmlProcessHandle(4301L, exitGate, 137);
        stubborn.ignoreSignals = true;

        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir, filesDir, (spec, cols, rows) -> stubborn, registry,
                () -> new ByteArrayInputStream(tarGz), System::nanoTime,
                40L, 40L, 200L);

        // 1. Coordinator exit-watch hits UNCONFIRMED stop -> retains RUNNING metadata, session owner, and root reservation.
        InstanceLaunchCoordinator coordinator = coordinator(
                store, filesDir, true, launcher, new RecordingUmlFaceLane(), new RecordingUi());
        CountDownLatch coordinatorFinished = new CountDownLatch(1);
        AtomicReference<InstanceLaunchCoordinator.LaunchOutcome> outcomeRef = new AtomicReference<>();
        Thread launchThread = new Thread(() -> {
            outcomeRef.set(coordinator.launch(alpine));
            coordinatorFinished.countDown();
        }, "unconfirmed-coordinator");
        launchThread.start();

        UmlInstanceLauncher.Session liveSession =
                (UmlInstanceLauncher.Session) awaitRegisteredSession(alpine.id(), 5_000);
        // Unblock waitFor() while process stays alive and ignores signals -> STOP_UNCONFIRMED.
        exitGate.countDown();
        assertTrue(coordinatorFinished.await(5, TimeUnit.SECONDS));
        assertSame(InstanceLaunchCoordinator.LaunchOutcome.Launched.class,
                outcomeRef.get().getClass());
        assertEquals(InstanceLifecycle.State.RUNNING, store.load(alpine.id()).state());
        assertSame("unconfirmed stop retains active owner",
                liveSession, ExecutionSessionRegistry.get(alpine.id()));
        assertTrue(registry.isReserved(alpine.rootVolume()));

        InstanceStrategyLauncher.LaunchParameters blockedParams = new InstanceStrategyLauncher.LaunchParameters(
                alpine.id(),
                alpine.bridgeToken(),
                "alpine-minirootfs.tar.gz",
                alpine.rootVolume().toString(),
                filesDir.toPath().resolve("runtime").resolve(alpine.id()).toString(),
                filesDir.getAbsolutePath(),
                alpine.guestPassword(),
                alpine.hardwareConfig());
        try {
            launcher.launch(blockedParams);
            fail("restart while reservation held by unconfirmed cleanup must fail");
        } catch (UmlRootReservationRegistry.RootVolumeBusyException expected) {
            assertEquals(alpine.id(), expected.occupyingInstanceId());
            assertEquals(StopResult.UNCONFIRMED, UmlInstanceLauncher.takeLastCleanupResult(alpine.id()));
        }

        // Kernel finally exits -> retry stop confirms and releases root + ephemeral rootfs.
        stubborn.alive.set(false);
        StopResult confirmed1 = liveSession.stopRuntime(50L);
        assertTrue(confirmed1 == StopResult.CONFIRMED || confirmed1 == StopResult.ALREADY_STOPPED);
        assertFalse(registry.isReserved(alpine.rootVolume()));
        assertFalse(Files.exists(liveSession.ephemeralRootDir()));
        ExecutionSessionRegistry.unregister(alpine.id());
        InstanceLaunchGuard.end(alpine.id());

        // 2. Post-spawn registration failure + stubborn stop UNCONFIRMED retains reservation until dead.
        Path sub2Root = tmp.newFolder("unconfirmed-retry").toPath();
        File filesDir2 = sub2Root.resolve("files").toFile();
        assertTrue(new File(filesDir2, "instances").mkdirs());
        InstanceLifecycle.FileStore store2 = new InstanceLifecycle.FileStore(filesDir2.toPath().resolve("instances"));
        InstanceLifecycle.Controller controller2 = new InstanceLifecycle.Controller(store2, FIXED_CLOCK);
        InstanceLifecycle.Instance instance2 = qaEntry.ensureEphemeralAlpineInstance(
                store2, controller2, filesDir2.toPath().resolve("qa-uml-roots"));
        cleanupInstanceIds.add(instance2.id());

        UmlRootReservationRegistry registry2 = new UmlRootReservationRegistry();
        CountDownLatch exitGate2 = new CountDownLatch(1);
        FakeUmlProcessHandle stubborn2 = new FakeUmlProcessHandle(4302L, exitGate2, 137);
        stubborn2.ignoreSignals = true;
        UmlInstanceLauncher launcher2 = new UmlInstanceLauncher(
                nativeDir, filesDir2, (spec, cols, rows) -> stubborn2, registry2,
                () -> new ByteArrayInputStream(tarGz), System::nanoTime,
                40L, 40L, 200L);

        InstanceLaunchGuard.begin(instance2.id());
        InstanceLaunchSequence.beforeLaunch(controller2, instance2);
        DummyOwnedSession dummyLive = new DummyOwnedSession();
        ExecutionSessionRegistry.register(instance2.id(), dummyLive);

        InstanceStrategyLauncher.LaunchParameters params = new InstanceStrategyLauncher.LaunchParameters(
                instance2.id(),
                instance2.bridgeToken(),
                "alpine-minirootfs.tar.gz",
                instance2.rootVolume().toString(),
                filesDir2.toPath().resolve("runtime").resolve(instance2.id()).toString(),
                filesDir2.getAbsolutePath(),
                instance2.guestPassword(),
                instance2.hardwareConfig());
        try {
            launcher2.launch(params);
            fail("duplicate registration must fail launch");
        } catch (IOException expected) {
            assertEquals(StopResult.UNCONFIRMED, UmlInstanceLauncher.takeLastCleanupResult(instance2.id()));
        }
        assertTrue("unconfirmed registration failure retains root reservation",
                registry2.isReserved(instance2.rootVolume()));

        // Attempting restart while root is still reserved must fail closed with RootVolumeBusyException.
        try {
            launcher2.launch(params);
            fail("restart on reserved root must throw RootVolumeBusyException");
        } catch (UmlRootReservationRegistry.RootVolumeBusyException busy) {
            assertEquals(instance2.id(), busy.occupyingInstanceId());
            assertEquals(StopResult.UNCONFIRMED, UmlInstanceLauncher.takeLastCleanupResult(instance2.id()));
        }

        // Release stubborn2 and dummyLive for clean test teardown.
        dummyLive.allowStop = true;
        stubborn2.alive.set(false);
        exitGate2.countDown();
    }

    @Test(timeout = 10_000)
    public void staleGenerationAndLateCallbacksAreIgnoredAndDoNotPolluteCurrentGeneration()
            throws Exception {
        Path root = tmp.newFolder("stale-gen").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(filesDir.mkdirs());
        assertTrue(nativeDir.mkdirs());
        Path runtime1 = root.resolve("runtime1");
        Path runtime2 = root.resolve("runtime2");
        Path rootVol = root.resolve("qa-uml.raw");
        Files.createFile(rootVol);
        String id = UUID.randomUUID().toString();
        cleanupInstanceIds.add(id);

        byte[] tarGz = buildMinimalAlpineTarGz();
        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicInteger spawnSeq = new AtomicInteger();
        CountDownLatch gate1 = new CountDownLatch(1);
        CountDownLatch gate2 = new CountDownLatch(1);
        FakeUmlProcessHandle handle1 = new FakeUmlProcessHandle(4401L, gate1, 0);
        FakeUmlProcessHandle handle2 = new FakeUmlProcessHandle(4402L, gate2, 0);
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir, filesDir,
                (spec, cols, rows) -> spawnSeq.getAndIncrement() == 0 ? handle1 : handle2,
                registry, () -> new ByteArrayInputStream(tarGz), System::nanoTime,
                100L, 100L, 100L);

        String gen1 = InstanceLaunchGuard.begin(id);
        InstanceStrategyLauncher.LaunchParameters p1 = new InstanceStrategyLauncher.LaunchParameters(
                id, TOKEN, "alpine-minirootfs.tar.gz", rootVol.toString(),
                runtime1.toString(), root.toString(),
                "orchestellaqa", VmHardwareConfig.defaultConfig());
        UmlInstanceLauncher.Session s1 = (UmlInstanceLauncher.Session) launcher.launch(p1);
        InstanceLaunchGuard.end(id, gen1);
        gate1.countDown();
        handle1.alive.set(false);
        assertEquals(StopResult.ALREADY_STOPPED, s1.stopRuntime(100L));
        ExecutionSessionRegistry.unregister(id);

        // Start generation 2 for the same instance.
        String gen2 = InstanceLaunchGuard.begin(id);
        assertNotNull(gen2);
        InstanceStrategyLauncher.LaunchParameters p2 = new InstanceStrategyLauncher.LaunchParameters(
                id, TOKEN, "alpine-minirootfs.tar.gz", rootVol.toString(),
                runtime2.toString(), root.toString(),
                "orchestellaqa", VmHardwareConfig.defaultConfig());
        UmlInstanceLauncher.Session s2 = (UmlInstanceLauncher.Session) launcher.launch(p2);

        // Late callbacks against s1 (gen1) must be rejected/ignored and must not touch s2.
        s1.launchStageObserver().onGateAuthenticated(ProductionStageRecorder.Stage.AGENT_AUTHENTICATED);
        s1.markShellReady();
        assertFalse("stale generation callback must not mark gen1 bridgeReady",
                s1.readinessTracker().snapshot().bridgeReady());
        assertFalse("stale generation callback must not mark gen1 shellReady",
                s1.readinessTracker().snapshot().shellReady());
        assertEquals(UmlReadinessTracker.RejectionReason.STALE_GENERATION,
                s1.readinessTracker().snapshot().rejectionReason());
        assertEquals(UmlReadinessTracker.Phase.PROCESS_STARTED,
                s2.readinessTracker().snapshot().phase());

        gate2.countDown();
        handle2.alive.set(false);
        s2.stopRuntime(100L);
    }

    @Test(timeout = 10_000)
    public void foregroundBackgroundReattachSingleSubscriberAltScreenPreservedAndEofWithoutExitKeepsOwner()
            throws Exception {
        Path root = tmp.newFolder("pty-reentry").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(filesDir.mkdirs());
        assertTrue(nativeDir.mkdirs());
        Path runtimeDir = root.resolve("runtime");
        Path rootVol = root.resolve("qa-uml.raw");
        Files.createFile(rootVol);
        String id = UUID.randomUUID().toString();
        cleanupInstanceIds.add(id);

        byte[] tarGz = buildMinimalAlpineTarGz();
        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        CountDownLatch exitGate = new CountDownLatch(1);
        FakeUmlProcessHandle handle = new FakeUmlProcessHandle(4501L, exitGate, 0);
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir, filesDir, (spec, cols, rows) -> handle, registry,
                () -> new ByteArrayInputStream(tarGz), System::nanoTime,
                200L, 200L, 200L);

        InstanceStrategyLauncher.LaunchParameters params = new InstanceStrategyLauncher.LaunchParameters(
                id, TOKEN, "alpine-minirootfs.tar.gz", rootVol.toString(),
                runtimeDir.toString(), root.toString(),
                "orchestellaqa", VmHardwareConfig.defaultConfig());
        UmlInstanceLauncher.Session session = (UmlInstanceLauncher.Session) launcher.launch(params);

        PersistentTerminalSessionPool.SessionHolder holder =
                PersistentTerminalSessionPool.getInstance().getHolder(id);
        assertNotNull("session holder must be registered by launcher", holder);
        // The PTY callback can append while the polling thread reads the transcript.
        StringBuffer firstUi = new StringBuffer();
        Consumer<String> listener1 = firstUi::append;
        holder.attach(listener1);
        assertEquals(1, holder.subscriberCount());

        // Enter & leave alt-screen once, then detach UI (Home/background).
        handle.guestPtyOut().write("\u001b[?1049hTOP_VIEW\n\u001b[?1049lMAIN_PROMPT\n"
                .getBytes(StandardCharsets.UTF_8));
        handle.guestPtyOut().flush();
        awaitCondition(() -> firstUi.indexOf("MAIN_PROMPT") >= 0, 3_000,
                "initial terminal output not received");

        holder.detach(listener1);
        assertEquals(0, holder.subscriberCount());

        // While backgrounded, guest enters vim/top alternate screen again.
        handle.guestPtyOut().write("\u001b[?1049hVIM_ALT_SCREEN\n".getBytes(StandardCharsets.UTF_8));
        handle.guestPtyOut().flush();
        awaitCondition(
                () -> holder.getScreenModel().isAlternateScreen()
                        && holder.getScreenModel().snapshot().text().contains("VIM_ALT_SCREEN"),
                3_000, "background alternate screen not updated in canonical model");

        // Foreground re-entry attaches exactly once and preserves alternate screen text.
        List<String> secondUi = Collections.synchronizedList(new ArrayList<>());
        Consumer<String> listener2 = secondUi::add;
        holder.attach(listener2);
        assertEquals(1, holder.subscriberCount());
        assertTrue(holder.getScreenModel().isAlternateScreen());
        assertTrue(holder.getScreenModel().snapshot().text().contains("VIM_ALT_SCREEN"));

        // Close PTY stream (EOF) BEFORE kernel process dies -> supervisor records EOF but keeps owner.
        handle.guestPtyOut().close();
        awaitCondition(() -> session.supervisor().wasEofObserved(), 3_000,
                "EOF was not observed by supervisor");
        assertTrue("live UML process keeps runtime alive despite premature EOF",
                session.isRuntimeAlive());
        assertSame("premature EOF must keep active session owner registered",
                session, ExecutionSessionRegistry.get(id));
        assertTrue("root reservation must stay held while process lives",
                registry.isReserved(rootVol));

        // Now let guest kernel exit cleanly -> retry confirms stop and releases root reservation.
        holder.detach(listener2);
        exitGate.countDown();
        handle.alive.set(false);
        StopResult stopped = session.stopRuntime(200L);
        assertTrue(stopped == StopResult.CONFIRMED || stopped == StopResult.ALREADY_STOPPED);
        assertFalse(registry.isReserved(rootVol));
    }

    @Test
    public void nonQaBuildRefusesUserModeKernelAndPreservesQemuAndFaceLane() throws Exception {
        Path root = tmp.newFolder("non-qa").toPath();
        File filesDir = root.resolve("files").toFile();
        assertTrue(new File(filesDir, "instances").mkdirs());
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(filesDir.toPath().resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, FIXED_CLOCK);

        IsolatedQaExecutionEntry nonQa = new IsolatedQaExecutionEntry(() -> false);
        try {
            nonQa.ensureEphemeralAlpineInstance(store, controller, root.resolve("qa-roots"));
            fail("non-QA entry must refuse ensureEphemeralAlpineInstance");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("QA"));
        }

        // Even with a USER_MODE_KERNEL instance metadata entry on disk, isolatedQaEnabled=false refuses launch.
        Path umlVol = root.resolve("uml.raw");
        Files.createFile(umlVol);
        InstanceLifecycle.Instance umlInstance = new IsolatedQaExecutionEntry(() -> true, () -> 4096)
                .ensureEphemeralAlpineInstance(store, controller, root.resolve("qa-roots"));
        cleanupInstanceIds.add(umlInstance.id());

        AtomicInteger umlCalls = new AtomicInteger();
        RecordingUmlFaceLane faceLane = new RecordingUmlFaceLane();
        RecordingUi ui = new RecordingUi();
        InstanceLaunchCoordinator nonQaCoordinator = coordinator(
                store, filesDir, false,
                params -> {
                    umlCalls.incrementAndGet();
                    throw new AssertionError("standalone UML launcher must not run when isolatedQaEnabled=false");
                },
                faceLane, ui);
        InstanceLaunchCoordinator.LaunchOutcome refused = nonQaCoordinator.launch(umlInstance);
        assertSame(InstanceLaunchCoordinator.LaunchOutcome.Failed.class, refused.getClass());
        assertEquals(0, umlCalls.get());

        // Ordinary default instance still routes to QEMU without touching UmlFaceLane or standalone UML.
        Path qemuVol = root.resolve("qemu.raw");
        Files.write(qemuVol, "ORDINARY_QEMU_VOL".getBytes(StandardCharsets.UTF_8));
        InstanceLifecycle.Instance ordinary = controller.create(
                new InstanceLifecycle.DistroReference("debian", "13"), qemuVol);
        cleanupInstanceIds.add(ordinary.id());
        AtomicInteger qemuCalls = new AtomicInteger();
        CountDownLatch qemuRelease = new CountDownLatch(0);
        InstanceLaunchCoordinator ordinaryCoordinator = new InstanceLaunchCoordinator(
                store, new FakeSettings(), new RecordingForeground(), ui, new StubCopy(),
                new NoOpDiagnostics(), ignored -> null, filesDir, () -> "RAM", () -> false,
                params -> { throw new AssertionError("AVF not preferred"); },
                params -> {
                    qemuCalls.incrementAndGet();
                    ExecutionSession qemu = new DummyQemuSession(qemuRelease);
                    ExecutionSessionRegistry.register(params.instanceId, qemu);
                    return qemu;
                },
                instanceId -> { throw new UnsupportedOperationException(); },
                instanceId -> { throw new UnsupportedOperationException(); },
                unarmedFacts(), Optional::empty, e -> {},
                LaneClock.system(), FIXED_CLOCK, () -> {}, faceLane,
                () -> false, null, d -> {});
        InstanceLaunchCoordinator.LaunchOutcome qemuOutcome = ordinaryCoordinator.launch(ordinary);
        assertTrue(qemuOutcome instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched);
        assertEquals(1, qemuCalls.get());
        assertEquals(0, faceLane.arms.get());
    }

    @Test(timeout = 20_000)
    public void persistentExt4ProvisionOnFirstLaunchThenReusesSameDiskOnRebootAndSupportsExplicitMigration()
            throws Exception {
        Path root = tmp.newFolder("persistent-ext4").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(new File(filesDir, "instances").mkdirs());
        assertTrue(nativeDir.mkdirs());
        Files.createFile(nativeDir.toPath().resolve("libuml_kernel.so"));
        Files.createFile(nativeDir.toPath().resolve("libuml_stub.so"));

        Path storeDir = filesDir.toPath().resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, FIXED_CLOCK);

        IsolatedQaExecutionEntry qaEntry = new IsolatedQaExecutionEntry(() -> true, () -> 4096);
        // Debian 13 & Arch are refused on FAST_UP_ARM64 before touching disk.
        try {
            qaEntry.ensurePersistentAlpineInstance(
                    store, controller, filesDir.toPath().resolve("qa-uml-roots"), null, "debian");
            fail("expected Debian 13 refusal under UML fast-profile");
        } catch (UmlDistroCapabilityCatalog.DistroNotCreatableException expected) {
            assertEquals("debian", expected.verdict().distroId());
        }

        InstanceLifecycle.Instance alpine = qaEntry.ensurePersistentAlpineInstance(
                store, controller, filesDir.toPath().resolve("qa-uml-roots"));
        cleanupInstanceIds.add(alpine.id());
        assertEquals(0L, Files.size(alpine.rootVolume()));

        byte[] tarGz = buildMinimalAlpineTarGz();
        Path seedTar = root.resolve("alpine-seed.tar.gz");
        Files.write(seedTar, tarGz);
        String seedSha = sha256Hex(tarGz);

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicInteger provisionSpawns = new AtomicInteger();
        AtomicInteger bootSpawns = new AtomicInteger();
        List<UmlLaunchSpec> bootSpecs = new ArrayList<>();
        CountDownLatch bootExit1 = new CountDownLatch(0);
        CountDownLatch bootExit2 = new CountDownLatch(0);

        UmlProcessFactory sharedFactory = (spec, cols, rows) -> {
            if (spec.rootMode() == UmlLaunchSpec.RootMode.HOSTFS) {
                provisionSpawns.incrementAndGet();
                var progress = UmlInstanceLauncher.currentProvisionProgress(alpine.id());
                assertNotNull(progress);
                assertEquals(UmlInstanceRootfsProvisioner.ProvisionPhase.STAGING_TOOLS, progress.phase());
                assertNull(UmlInstanceLauncher.currentProvisionProgress("another-instance"));
                Path stageDir = spec.ephemeralRootDir();
                String script = new String(
                        Files.readAllBytes(stageDir.resolve("um-command.sh")),
                        StandardCharsets.UTF_8);
                String okLine = extractSuccessMarker(script);
                // Write synthetic ext4 superblock magic and user-data marker byte into temp .part.
                try (var ch = Files.newByteChannel(
                        spec.ubd0Path(),
                        java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.WRITE)) {
                    ch.position(0x438);
                    ch.write(java.nio.ByteBuffer.wrap(new byte[] {0x53, (byte) 0xEF}));
                    ch.position(4096);
                    ch.write(java.nio.ByteBuffer.wrap("BOOT1_DATA".getBytes(StandardCharsets.UTF_8)));
                    ch.position(StorageContract.MIN_ROOT_VOLUME_BYTES - 1L);
                    ch.write(java.nio.ByteBuffer.wrap(new byte[] {0}));
                }
                return new ImmediateConsoleProcess(0, okLine + "\n");
            }
            // Neither the real boot after publication nor the next boot should show assembly.
            assertNull(UmlInstanceLauncher.currentProvisionProgress(alpine.id()));
            int seq = bootSpawns.getAndIncrement();
            bootSpecs.add(spec);
            return new FakeUmlProcessHandle(4800L + seq, seq == 0 ? bootExit1 : bootExit2, 0);
        };

        UmlInstanceRootfsProvisioner.ToolchainStager stager = stageDir -> {
            Files.createDirectories(stageDir.resolve("sbin"));
            Files.createDirectories(stageDir.resolve("etc"));
            Files.createDirectories(stageDir.resolve("bin"));
            Files.write(stageDir.resolve("sbin/mkfs.ext4"), "mkfs".getBytes(StandardCharsets.UTF_8));
            Files.write(stageDir.resolve("etc/mke2fs.conf"), "[defaults]\n".getBytes(StandardCharsets.UTF_8));
            Files.write(stageDir.resolve("bin/busybox"), "bb".getBytes(StandardCharsets.UTF_8));
        };

        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                sharedFactory,
                registry,
                stager,
                path -> 4L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        AtomicLong mono = new AtomicLong(1_000_000L);
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                sharedFactory,
                registry,
                provisioner,
                (params, distroId) -> new UmlInstanceRootfsProvisioner.SeedInput(
                        "alpine", "3.22.2", seedTar, null, null, seedSha, tarGz.length),
                store.stateMonitor(),
                store,
                FIXED_CLOCK,
                () -> mono.addAndGet(1_000_000L),
                200L,
                200L,
                200L);

        InstanceLaunchCoordinator coordinator = coordinator(
                store, filesDir, true, launcher, new RecordingUmlFaceLane(), new RecordingUi());

        // Boot 1: provisions ext4 disk atomically, boots with EXT4_UBD, records provisioning evidence.
        InstanceLaunchCoordinator.LaunchOutcome boot1 = coordinator.launch(alpine);
        assertTrue(boot1 instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched);
        awaitCondition(() -> isStopped(store, alpine.id()) && !registry.isReserved(alpine.rootVolume()),
                5_000, "boot 1 did not finish cleanly");

        assertEquals(1, provisionSpawns.get());
        assertEquals(1, bootSpawns.get());
        assertEquals(UmlLaunchSpec.RootMode.EXT4_UBD, bootSpecs.get(0).rootMode());
        assertTrue(bootSpecs.get(0).argv().contains("umroot=/dev/ubda"));
        assertTrue(bootSpecs.get(0).argv().contains("umrootfstype=ext4"));
        assertTrue(store.load(alpine.id()).isProvisionedFor(seedSha));
        assertEquals(
                UmlVolumeInspector.VolumeState.EXT4_READY,
                UmlVolumeInspector.inspect(alpine.rootVolume()).state());

        // Boot 2: reuses the SAME ext4 volume without running provisioning again.
        InstanceLaunchCoordinator.LaunchOutcome boot2 = coordinator.launch(store.load(alpine.id()));
        assertTrue(boot2 instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched);
        awaitCondition(() -> isStopped(store, alpine.id()) && !registry.isReserved(alpine.rootVolume()),
                5_000, "boot 2 did not finish cleanly");

        assertEquals("second boot must not re-provision ext4 disk", 1, provisionSpawns.get());
        assertEquals(2, bootSpawns.get());
        // Verify persistent bytes inside the raw volume survived both boots.
        byte[] probe = new byte[10];
        try (var ch = Files.newByteChannel(alpine.rootVolume(), java.nio.file.StandardOpenOption.READ)) {
            ch.position(4096);
            ch.read(java.nio.ByteBuffer.wrap(probe));
        }
        assertEquals("BOOT1_DATA", new String(probe, StandardCharsets.UTF_8));

        // Explicit migration preserves existing disk on failure, then replaces when succeeding.
        UmlInstanceRootfsProvisioner failingProvisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> new ImmediateConsoleProcess(1, "ORCHESTELLA_UML_PROVISION_FAIL step=untar rc=1\n"),
                registry,
                stager,
                path -> 4L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);
        try {
            qaEntry.replaceInstanceRootVolumeExplicitly(
                    store,
                    controller,
                    failingProvisioner,
                    registry,
                    alpine.id(),
                    new UmlInstanceRootfsProvisioner.SeedInput(
                            "alpine", "3.22.2", seedTar, null, null, seedSha, tarGz.length),
                    "test-failed-migration",
                    nativeDir.toPath().resolve("libuml_kernel.so").toString(),
                    nativeDir.toPath().resolve("libuml_stub.so").toString(),
                    filesDir.toPath().resolve("runtime").resolve(alpine.id()));
            fail("expected failed migration to throw");
        } catch (UmlInstanceRootfsProvisioner.ProvisionException expected) {
            assertEquals(UmlInstanceRootfsProvisioner.REASON_GUEST_FAILED, expected.reason());
        }
        // Existing disk bytes untouched after failed migration.
        try (var ch = Files.newByteChannel(alpine.rootVolume(), java.nio.file.StandardOpenOption.READ)) {
            ch.position(4096);
            ch.read(java.nio.ByteBuffer.wrap(probe));
        }
        assertEquals("BOOT1_DATA", new String(probe, StandardCharsets.UTF_8));
    }

    @Test(timeout = 10_000)
    public void persistentLauncherRefusesUnrecognizedNonEmptyVolumeWithoutOverwriting() throws Exception {
        Path root = tmp.newFolder("corrupt-nonempty").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(new File(filesDir, "instances").mkdirs());
        assertTrue(nativeDir.mkdirs());
        Path badVolume = root.resolve("foreign-data.raw");
        byte[] foreignBytes = new byte[4096];
        System.arraycopy("FOREIGN_DATA".getBytes(StandardCharsets.UTF_8), 0, foreignBytes, 0, 12);
        Files.write(badVolume, foreignBytes);

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> { throw new AssertionError("must not provision foreign disk"); },
                registry,
                stageDir -> {},
                path -> 4L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                (spec, cols, rows) -> { throw new AssertionError("must not spawn on foreign disk"); },
                registry,
                provisioner,
                (params, distroId) -> { throw new AssertionError("must not read seed"); },
                new Object(),
                null,
                FIXED_CLOCK,
                System::nanoTime,
                100L, 100L, 100L);

        String id = UUID.randomUUID().toString();
        cleanupInstanceIds.add(id);
        InstanceStrategyLauncher.LaunchParameters params = new InstanceStrategyLauncher.LaunchParameters(
                id, TOKEN, UmlKernelAssets.FastProfile.ROOTFS_TAR, badVolume.toString(),
                root.resolve("rt").toString(), root.toString(),
                "orchestellaqa", VmHardwareConfig.defaultConfig());
        try {
            launcher.launch(params);
            fail("expected unrecognized non-empty volume refusal");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("UNRECOGNIZED_NON_EMPTY"));
        }
        assertFalse(registry.isReserved(badVolume));
        assertTrue(java.util.Arrays.equals(foreignBytes, Files.readAllBytes(badVolume)));
    }

    @Test(timeout = 10_000)
    public void preAuthEchoFilterDropsEarlyTtyHelloEchoWithoutHidingGenuineErrors() throws Exception {
        byte[] echoedPlusReady = ("\r\nORCHESTELLA/HELLO 1 1 " + TOKEN + "\r\n"
                + "DROIDLAYER/HELLO 1 1 " + TOKEN + "\r\n"
                + "ORCHESTELLA/READY 1\n").getBytes(StandardCharsets.US_ASCII);
        try (PipedOutputStream fakeGuestOut = new PipedOutputStream();
             PipedInputStream inbound = new PipedInputStream(fakeGuestOut)) {
            AtomicBoolean guestResponded = new AtomicBoolean(false);
            ByteArrayOutputStream capturedOutbound = new ByteArrayOutputStream() {
                @Override
                public void flush() throws IOException {
                    super.flush();
                    if (size() > 0 && guestResponded.compareAndSet(false, true)) {
                        fakeGuestOut.write(echoedPlusReady);
                        fakeGuestOut.flush();
                    }
                }
            };
            BridgeClient client = new BridgeClient(
                    new UmlInstanceLauncher.PreAuthHelloEchoFilterInputStream(inbound),
                    capturedOutbound);
            client.startResponsePump(line -> "ORCHESTELLA/ERROR unauthenticated\n", 1_000L, 1_000L);
            BridgeClient.Result handshake = client.handshake(TOKEN);
            assertTrue(handshake.accepted());
            assertTrue(client.isReady());
            String sent = new String(capturedOutbound.toByteArray(), StandardCharsets.US_ASCII);
            assertFalse("echoed HELLO must not trigger unauthenticated error reply",
                    sent.contains("ORCHESTELLA/ERROR unauthenticated"));
        }

        // Post-READY passthrough reads verbatim (even a line containing HELLO would pass untouched).
        try (UmlInstanceLauncher.PreAuthHelloEchoFilterInputStream rawCheck =
                new UmlInstanceLauncher.PreAuthHelloEchoFilterInputStream(
                        new ByteArrayInputStream(("ORCHESTELLA/HELLO 1 1 " + TOKEN + "\r\n"
                                + "ORCHESTELLA/READY 1\n"
                                + "ORCHESTELLA/HELLO 1 1 postready\n")
                                .getBytes(StandardCharsets.US_ASCII)))) {
            byte[] all = new byte[512];
            int total = 0;
            int n;
            while ((n = rawCheck.read(all, total, all.length - total)) != -1) {
                total += n;
            }
            assertEquals(
                    "ORCHESTELLA/READY 1\nORCHESTELLA/HELLO 1 1 postready\n",
                    new String(all, 0, total, StandardCharsets.US_ASCII));
        }

        // Genuine ERROR unauthorized before READY must NOT be suppressed.
        byte[] genuineError = ("ORCHESTELLA/HELLO 1 1 " + TOKEN + "\r\n"
                + "ORCHESTELLA/ERROR unauthorized\n").getBytes(StandardCharsets.US_ASCII);
        try (PipedOutputStream errGuestOut = new PipedOutputStream();
             PipedInputStream errInbound = new PipedInputStream(errGuestOut)) {
            AtomicBoolean errResponded = new AtomicBoolean(false);
            ByteArrayOutputStream errOutbound = new ByteArrayOutputStream() {
                @Override
                public void flush() throws IOException {
                    super.flush();
                    if (size() > 0 && errResponded.compareAndSet(false, true)) {
                        errGuestOut.write(genuineError);
                        errGuestOut.flush();
                    }
                }
            };
            BridgeClient failingClient = new BridgeClient(
                    new UmlInstanceLauncher.PreAuthHelloEchoFilterInputStream(errInbound),
                    errOutbound);
            failingClient.startResponsePump(line -> "ORCHESTELLA/ERROR unauthenticated\n", 1_000L, 1_000L);
            BridgeClient.Result failed = failingClient.handshake(TOKEN);
            assertFalse(failed.accepted());
            assertEquals("unauthorized", failed.responseKind());
            assertFalse(failingClient.isReady());
        }
    }

    @Test(timeout = 10_000)
    public void sessionNetworkStartsOnShellReadyProjectsPortForwardingAndGuardsEphemeralQa()
            throws Exception {
        if (!BuildConfig.IS_ISOLATED_QA_BUILD) {
            try {
                UmlInstanceLauncher.forEphemeralQa(null);
                fail("forEphemeralQa must refuse non-QA builds");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage().contains("QA"));
            }
        }

        Path root = tmp.newFolder("uml-net-session").toPath();
        Path runtimeDir = Files.createDirectories(root.resolve("rt"));
        Path netDir = Files.createDirectories(root.resolve("net"));
        AtomicBoolean started = new AtomicBoolean(false);
        CountDownLatch pumpStopped = new CountDownLatch(1);
        UmlPasstNetwork network = new UmlPasstNetwork(
                runtimeDir, netDir, "inst-session-net", TOKEN,
                () -> "/fake/libuml_passt.so",
                0, () -> {},
                (argv, pidFile) -> {
                    started.set(true);
                    return new UmlPasstNetwork.PasstProcess() {
                        @Override public int pid() { return 8888; }
                        @Override public void pump(int guestFd) {
                            try { pumpStopped.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        }
                        @Override public void stopPump() { pumpStopped.countDown(); }
                        @Override public boolean reap(boolean force) { return true; }
                        @Override public void close() { pumpStopped.countDown(); }
                    };
                },
                new UmlPasstNetwork.RouteMonitor() {
                    @Override public UmlPasstNetwork.HostRoute snapshot() {
                        return new UmlPasstNetwork.HostRoute(null, null);
                    }
                    @Override public AutoCloseable observe(Runnable onChange) { return () -> {}; }
                });
        network.restoreBeforePublish();

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        Path dummyRoot = runtimeDir.resolve("ephemeral-net");
        Files.createDirectories(dummyRoot);
        UmlRootReservationRegistry.Reservation reservation =
                registry.acquire(dummyRoot, "inst-session-net", "gen-1");
        ImmediateConsoleProcess proc = new ImmediateConsoleProcess(0, "");
        UmlInstanceLauncher.Session session = new UmlInstanceLauncher.Session(
                "inst-session-net", "gen-1", proc, network, dummyRoot,
                registry, reservation,
                new UmlReadinessTracker("inst-session-net", "gen-1"),
                LaunchTimeline.open(runtimeDir, "inst-session-net", "alpine", 512, 1, System::nanoTime),
                new LaunchStageObserver() {}, System::nanoTime,
                500L, 500L, 500L, 500L);

        assertNotNull(session.portForwardingEngine());
        assertTrue(session.capabilityMatrix().supports(FullLinuxContract.Capability.TERMINAL));
        assertTrue(session.capabilityMatrix().supports(FullLinuxContract.Capability.BRIDGE_HANDSHAKE));
        assertTrue(session.capabilityMatrix().supports(FullLinuxContract.Capability.PORT_FORWARDING));
        assertEquals("uml-network-waiting_for_shell", session.networkDiagnostic());

        // Shell readiness must launch network independently even before Bridge authentication.
        session.markShellReady();
        long deadline = System.currentTimeMillis() + 3_000L;
        while (!started.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }
        assertTrue("network must start when shell reaches prompt even before Bridge auth", started.get());

        assertEquals(StopResult.ALREADY_STOPPED, session.stopRuntime(200L));
        assertNull(session.portForwardingEngine());
        assertEquals(UmlPasstNetwork.Status.STOPPED, session.networkStatus());
    }

    private static String extractSuccessMarker(String script) {
        for (String line : script.split("\n")) {
            int idx = line.indexOf("ORCHESTELLA_UML_PROVISION_OK ");
            if (idx >= 0) {
                return line.substring(idx).replace("\\n'", "").trim();
            }
        }
        throw new AssertionError("missing success marker");
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    private static final class ImmediateConsoleProcess implements UmlProcessHandle {
        private final int exitCode;
        private final byte[] console;

        ImmediateConsoleProcess(int exitCode, String output) {
            this.exitCode = exitCode;
            this.console = output.getBytes(StandardCharsets.UTF_8);
        }

        @Override public long pid() { return 4999L; }
        @Override public boolean isAlive() { return false; }
        @Override public int waitFor() { return exitCode; }
        @Override public boolean waitFor(long timeout, TimeUnit unit) { return true; }
        @Override public void destroy() {}
        @Override public void destroyForcibly() {}
        @Override public OutputStream terminalInput() { return OutputStream.nullOutputStream(); }
        @Override public InputStream terminalOutput() { return new ByteArrayInputStream(console); }
        @Override public OutputStream controlInput() { return OutputStream.nullOutputStream(); }
        @Override public InputStream controlOutput() { return InputStream.nullInputStream(); }
        @Override public boolean resizeTerminal(int columns, int rows) { return true; }
        @Override public void closeChannels() {}
    }

    private static InstanceLaunchCoordinator coordinator(
            InstanceLifecycle.FileStore store,
            File filesDir,
            boolean qaEnabled,
            InstanceStrategyLauncher.UserModeKernelLaunch umlLaunch,
            RecordingUmlFaceLane faceLane,
            RecordingUi ui) {
        return new InstanceLaunchCoordinator(
                store,
                new FakeSettings(),
                new RecordingForeground(),
                ui,
                new StubCopy(),
                new NoOpDiagnostics(),
                UmlInstanceLauncher::takeLastCleanupResult,
                filesDir,
                () -> "64GB RAM",
                () -> false,
                params -> { throw new AssertionError("AVF must not run for USER_MODE_KERNEL"); },
                params -> { throw new AssertionError("QEMU must not run for USER_MODE_KERNEL"); },
                instanceId -> { throw new UnsupportedOperationException(); },
                instanceId -> { throw new UnsupportedOperationException(); },
                unarmedFacts(),
                Optional::empty,
                event -> {},
                LaneClock.system(),
                FIXED_CLOCK,
                () -> {},
                faceLane,
                () -> qaEnabled,
                umlLaunch,
                diagnostic -> {});
    }

    private static ExecutionSession awaitRegisteredSession(String instanceId, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            ExecutionSession session = ExecutionSessionRegistry.get(instanceId);
            if (session != null) {
                return session;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("ExecutionSession was not registered within " + timeoutMs + "ms");
    }

    private static boolean isStopped(InstanceLifecycle.FileStore store, String instanceId) {
        try {
            // awaitGuestExit writes STOPPED before it retires the generation.
            // Do not race the next cold start against the tail of completeExit.
            return store.load(instanceId).state() == InstanceLifecycle.State.STOPPED
                    && !InstanceLaunchGuard.isInFlight(instanceId)
                    && ExecutionSessionRegistry.get(instanceId) == null;
        } catch (IOException failure) {
            return false;
        }
    }

    private static void awaitCondition(
            java.util.function.BooleanSupplier condition, long timeoutMs, String failureMessage)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        fail(failureMessage);
    }

    private static byte[] buildMinimalAlpineTarGz() throws IOException {
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(rawOut)) {
            writeTarDir(gzip, "bin/");
            writeTarFile(gzip, "bin/busybox", "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8), 0755);
            writeTarDir(gzip, "usr/");
            writeTarDir(gzip, "usr/bin/");
            writeTarFile(gzip, "usr/bin/vi", "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8), 0755);
            gzip.write(new byte[1024]);
        }
        return rawOut.toByteArray();
    }

    private static void writeTarDir(OutputStream out, String name) throws IOException {
        byte[] header = new byte[512];
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(nameBytes, 0, header, 0, nameBytes.length);
        writeOctal(header, 100, 8, 0755);
        writeOctal(header, 108, 8, 0);
        writeOctal(header, 116, 8, 0);
        writeOctal(header, 124, 12, 0);
        writeOctal(header, 136, 12, 1_700_000_000L);
        header[156] = '5';
        System.arraycopy("ustar\0".getBytes(StandardCharsets.US_ASCII), 0, header, 257, 6);
        header[263] = '0';
        header[264] = '0';
        finalizeChecksum(header);
        out.write(header);
    }

    private static void writeTarFile(OutputStream out, String name, byte[] data, int mode)
            throws IOException {
        byte[] header = new byte[512];
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(nameBytes, 0, header, 0, nameBytes.length);
        writeOctal(header, 100, 8, mode);
        writeOctal(header, 108, 8, 0);
        writeOctal(header, 116, 8, 0);
        writeOctal(header, 124, 12, data.length);
        writeOctal(header, 136, 12, 1_700_000_000L);
        header[156] = '0';
        System.arraycopy("ustar\0".getBytes(StandardCharsets.US_ASCII), 0, header, 257, 6);
        header[263] = '0';
        header[264] = '0';
        finalizeChecksum(header);
        out.write(header);
        out.write(data);
        int rem = data.length % 512;
        if (rem != 0) {
            out.write(new byte[512 - rem]);
        }
    }

    private static void writeOctal(byte[] header, int offset, int length, long value) {
        String formatted = Long.toOctalString(value);
        int digits = length - 1;
        for (int i = 0; i < digits; i++) {
            int pos = offset + i;
            int srcIdx = formatted.length() - digits + i;
            header[pos] = (byte) (srcIdx < 0 ? '0' : formatted.charAt(srcIdx));
        }
        header[offset + digits] = 0;
    }

    private static void finalizeChecksum(byte[] header) {
        for (int i = 148; i < 156; i++) {
            header[i] = ' ';
        }
        long sum = 0;
        for (byte b : header) {
            sum += (b & 0xFF);
        }
        writeOctal(header, 148, 7, sum);
        header[155] = ' ';
    }

    private static final class FakeUmlProcessHandle implements UmlProcessHandle {
        private final long pid;
        private final CountDownLatch exitGate;
        private final int exitCode;
        final AtomicBoolean alive = new AtomicBoolean(true);
        final AtomicInteger resizeCols = new AtomicInteger();
        final AtomicInteger resizeRows = new AtomicInteger();
        volatile boolean ignoreSignals;

        private final PipedOutputStream hostPtyWrite;
        private final PipedInputStream guestPtyRead;
        private final PipedOutputStream guestPtyWrite;
        private final PipedInputStream hostPtyRead;

        private final PipedOutputStream hostCtrlWrite;
        private final PipedInputStream guestCtrlRead;
        private final PipedOutputStream guestCtrlWrite;
        private final PipedInputStream hostCtrlRead;
        private volatile Runnable onHostControlReadAfterPowerOk;

        FakeUmlProcessHandle(long pid, CountDownLatch exitGate, int exitCode) throws IOException {
            this.pid = pid;
            this.exitGate = exitGate;
            this.exitCode = exitCode;
            this.hostPtyWrite = new PipedOutputStream();
            this.guestPtyRead = new PipedInputStream(hostPtyWrite, 16 * 1024);
            this.guestPtyWrite = new PipedOutputStream();
            this.hostPtyRead = new PipedInputStream(guestPtyWrite, 16 * 1024);

            this.hostCtrlWrite = new PipedOutputStream();
            this.guestCtrlRead = new PipedInputStream(hostCtrlWrite, 16 * 1024);
            this.guestCtrlWrite = new PipedOutputStream();
            this.hostCtrlRead = new PipedInputStream(guestCtrlWrite, 16 * 1024);
        }

        void setOnHostControlReadAfterPowerOk(Runnable callback) {
            this.onHostControlReadAfterPowerOk = callback;
        }

        InputStream guestPtyIn() { return guestPtyRead; }
        OutputStream guestPtyOut() { return guestPtyWrite; }
        InputStream guestControlIn() { return guestCtrlRead; }
        OutputStream guestControlOut() { return guestCtrlWrite; }

        @Override public long pid() { return pid; }
        @Override public boolean isAlive() { return alive.get(); }

        @Override
        public int waitFor() throws InterruptedException {
            exitGate.await();
            return exitCode;
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            return exitGate.await(Math.max(0L, timeout), unit);
        }

        @Override
        public void destroy() {
            if (!ignoreSignals) {
                alive.set(false);
                exitGate.countDown();
            }
        }

        @Override
        public void destroyForcibly() {
            if (!ignoreSignals) {
                alive.set(false);
                exitGate.countDown();
            }
        }

        @Override public OutputStream terminalInput() { return hostPtyWrite; }
        @Override public InputStream terminalOutput() { return hostPtyRead; }
        @Override public OutputStream controlInput() { return hostCtrlWrite; }
        @Override public InputStream controlOutput() {
            if (onHostControlReadAfterPowerOk == null) {
                return hostCtrlRead;
            }
            return new java.io.FilterInputStream(hostCtrlRead) {
                private final StringBuilder seen = new StringBuilder();
                private boolean powerOkDelivered;
                private boolean fired;

                @Override
                public int read() throws IOException {
                    if (powerOkDelivered && !fired) {
                        fired = true;
                        Runnable cb = onHostControlReadAfterPowerOk;
                        if (cb != null) cb.run();
                    }
                    int v = super.read();
                    if (v >= 0 && !powerOkDelivered) {
                        seen.append((char) v);
                        if (seen.length() > 64) {
                            seen.delete(0, seen.length() - 64);
                        }
                        if (seen.indexOf("ORCHESTELLA/OK power\n") >= 0) {
                            powerOkDelivered = true;
                        }
                    }
                    return v;
                }
            };
        }

        @Override
        public boolean resizeTerminal(int columns, int rows) {
            resizeCols.set(columns);
            resizeRows.set(rows);
            return true;
        }

        @Override
        public void closeChannels() {
            closeQuietly(hostPtyWrite);
            closeQuietly(hostPtyRead);
            closeQuietly(guestPtyWrite);
            closeQuietly(guestPtyRead);
            closeQuietly(hostCtrlWrite);
            closeQuietly(hostCtrlRead);
            closeQuietly(guestCtrlWrite);
            closeQuietly(guestCtrlRead);
        }

        private static void closeQuietly(java.io.Closeable closeable) {
            try {
                closeable.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class DummyOwnedSession implements ExecutionSession, RuntimeOwnedSession {
        volatile boolean allowStop;
        @Override public OutputStream terminalInput() { return new ByteArrayOutputStream(); }
        @Override public InputStream terminalOutput() { return new ByteArrayInputStream(new byte[0]); }
        @Override public OutputStream controlInput() { return new ByteArrayOutputStream(); }
        @Override public InputStream controlOutput() { return new ByteArrayInputStream(new byte[0]); }
        @Override public void terminate() {}
        @Override public int waitFor() { return 0; }
        @Override public void close() {}
        @Override public StopResult stopRuntime(long graceMs) {
            return allowStop ? StopResult.CONFIRMED : StopResult.UNCONFIRMED;
        }
        @Override public boolean isRuntimeAlive() { return !allowStop; }
    }

    private static final class DummyQemuSession implements ExecutionSession, RuntimeOwnedSession {
        private final CountDownLatch release;
        DummyQemuSession(CountDownLatch release) { this.release = release; }
        @Override public OutputStream terminalInput() { return new ByteArrayOutputStream(); }
        @Override public InputStream terminalOutput() { return new ByteArrayInputStream(new byte[0]); }
        @Override public OutputStream controlInput() { return new ByteArrayOutputStream(); }
        @Override public InputStream controlOutput() { return new ByteArrayInputStream(new byte[0]); }
        @Override public void terminate() {}
        @Override public int waitFor() throws InterruptedException { release.await(); return 0; }
        @Override public void close() {}
        @Override public FullLinuxContract.CapabilityMatrix capabilityMatrix() {
            return FullLinuxContract.CapabilityMatrix.softwareVirtualizationBaseline();
        }
        @Override public StopResult stopRuntime(long graceMs) { return StopResult.CONFIRMED; }
        @Override public boolean isRuntimeAlive() { return false; }
    }

    private static final class RecordingForeground
            implements InstanceLaunchCoordinator.ForegroundServiceHandle {
        @Override public void start(String id, String title, String badge, BatteryPolicy p, String g) {}
        @Override public void stop(String id, String gen) {}
    }

    private static final class RecordingUi implements InstanceLaunchCoordinator.LaunchUi {
        final List<String> failures = new ArrayList<>();
        final List<InstanceLaunchCoordinator.LaunchNavigation> successes = new ArrayList<>();
        @Override public void runOnUi(Runnable update) { update.run(); }
        @Override public void resetCreateButtons() {}
        @Override public void showStatus(String message) {}
        @Override public void showAttached(InstanceLifecycle.Instance instance) {}
        @Override public void showLaunchBusyStatus() {}
        @Override public synchronized void showLaunchSuccess(
                InstanceLaunchCoordinator.LaunchNavigation navigation) {
            successes.add(navigation);
        }
        @Override public synchronized void surfaceLaunchFailure(String message) {
            failures.add(message);
        }
        @Override public void showInstances() {}
    }

    private static final class FakeSettings implements InstanceLaunchCoordinator.LaunchSettings {
        @Override public void setLastActiveInstanceId(String instanceId) {}
        @Override public BatteryPolicy batteryPolicy() { return BatteryPolicy.BALANCED; }
        @Override public boolean isAcceleratorLaneEnabled() { return false; }
    }

    private static final class StubCopy implements InstanceLaunchCoordinator.LaunchCopy {
        @Override public String detailMessage(Throwable failure) { return failure.getMessage(); }
        @Override public String guestExitedStatus() { return "exited"; }
        @Override public String launchStartedHardwareStatus() { return "hardware"; }
        @Override public String launchDegradedToSoftwareStatus(String reason) { return reason; }
    }

    private static final class NoOpDiagnostics implements InstanceLaunchCoordinator.LaunchDiagnostics {
        @Override public void logAcceleratorSnapshot(String line) {}
        @Override public void logLaunchFailure(String failureType) {}
    }

    private static final class RecordingUmlFaceLane implements InstanceLaunchCoordinator.UmlFaceLane {
        final AtomicInteger arms = new AtomicInteger();
        @Override public UmlFaceLauncher arm(String instanceId, boolean gateEnabled) {
            arms.incrementAndGet();
            return null;
        }
        @Override public void disarm(String instanceId) {}
    }

    @Test(timeout = 20_000)
    public void persistentDebianFullProfileUsesFullKernelUmInitWaitForPoweroffAndRefusesFastFallback()
            throws Exception {
        Path root = tmp.newFolder("debian-full-contract").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(new File(filesDir, "instances").mkdirs());
        assertTrue(nativeDir.mkdirs());
        Files.createFile(nativeDir.toPath().resolve("libuml_kernel.so"));
        Files.createFile(nativeDir.toPath().resolve("libuml_stub.so"));
        Files.createFile(nativeDir.toPath().resolve("libuml_kernel_full.so"));
        Files.createFile(nativeDir.toPath().resolve("libuml_stub_full.so"));

        Path storeDir = filesDir.toPath().resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, FIXED_CLOCK);
        IsolatedQaExecutionEntry qaEntry = new IsolatedQaExecutionEntry(() -> true, () -> 4096);

        InstanceLifecycle.Instance debian = qaEntry.ensurePersistentDebianInstance(
                store, controller, filesDir.toPath().resolve("qa-uml-roots"));
        cleanupInstanceIds.add(debian.id());
        // W02·03: request 2 vCPUs so the launcher wiring is exercised end to end — the
        // requested value must reach the argv as ncpus=2 and the timeline must record the
        // resolved count instead of only the observation-only request. The updated record
        // goes to a fresh effectively-final variable so the lambdas below stay valid.
        InstanceLifecycle.Instance debianTwoCores = controller.updateHardwareConfig(
                debian.id(),
                new VmHardwareConfig(
                        2, 1024, StorageContract.DEFAULT_ROOT_VOLUME_BYTES, false, null));

        byte[] fakeTarXz = "FAKE_DEBIAN_13_TAR_XZ".getBytes(StandardCharsets.UTF_8);
        Path seedTar = Files.createDirectories(filesDir.toPath().resolve("distro-inputs"))
                .resolve("debian-13-rootfs.tar.xz");
        Files.write(seedTar, fakeTarXz);
        String seedSha = sha256Hex(fakeTarXz);

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicInteger provisionSpawns = new AtomicInteger();
        List<UmlLaunchSpec> bootSpecs = new ArrayList<>();
        UmlProcessFactory sharedFactory = (spec, cols, rows) -> {
            if (spec.rootMode() == UmlLaunchSpec.RootMode.HOSTFS) {
                provisionSpawns.incrementAndGet();
                String script = new String(
                        Files.readAllBytes(spec.ephemeralRootDir().resolve("um-command.sh")),
                        StandardCharsets.UTF_8);
                String okLine = extractSuccessMarker(script);
                try (var ch = Files.newByteChannel(
                        spec.ubd0Path(),
                        java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.WRITE)) {
                    ch.position(0x438);
                    ch.write(java.nio.ByteBuffer.wrap(new byte[] {0x53, (byte) 0xEF}));
                    ch.position(StorageContract.MIN_ROOT_VOLUME_BYTES - 1L);
                    ch.write(java.nio.ByteBuffer.wrap(new byte[] {0}));
                }
                return new ImmediateConsoleProcess(0, okLine + "\n");
            }
            bootSpecs.add(spec);
            return new FakeUmlProcessHandle(5900L + bootSpecs.size(), new CountDownLatch(0), 0);
        };

        UmlInstanceRootfsProvisioner.ToolchainStager stager = stageDir -> {
            Files.createDirectories(stageDir.resolve("sbin"));
            Files.createDirectories(stageDir.resolve("etc"));
            Files.createDirectories(stageDir.resolve("bin"));
            Files.createDirectories(stageDir.resolve("opt/droidlayer"));
            Files.write(stageDir.resolve("sbin/mkfs.ext4"), "mkfs".getBytes(StandardCharsets.UTF_8));
            Files.write(stageDir.resolve("etc/mke2fs.conf"), "[defaults]\n".getBytes(StandardCharsets.UTF_8));
            Files.write(stageDir.resolve("bin/busybox"), "bb".getBytes(StandardCharsets.UTF_8));
            Files.write(stageDir.resolve("opt/droidlayer/guest-agent"), "agent".getBytes(StandardCharsets.UTF_8));
        };

        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                sharedFactory,
                registry,
                stager,
                path -> 8L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        AtomicLong mono = new AtomicLong(1_000_000L);
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                sharedFactory,
                registry,
                provisioner,
                (params, distroId) -> new UmlInstanceRootfsProvisioner.SeedInput(
                        "debian", "13", seedTar, null, null, seedSha, fakeTarXz.length),
                store.stateMonitor(),
                store,
                FIXED_CLOCK,
                () -> mono.addAndGet(1_000_000L),
                200L,
                200L,
                200L);

        InstanceLaunchCoordinator coordinator = coordinator(
                store, filesDir, true, launcher, new RecordingUmlFaceLane(), new RecordingUi());
        InstanceLaunchCoordinator.LaunchOutcome boot1 = coordinator.launch(debianTwoCores);
        assertTrue(boot1 instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched);
        awaitCondition(() -> isStopped(store, debian.id()) && !registry.isReserved(debian.rootVolume()),
                5_000, "debian boot 1 did not finish cleanly");

        assertEquals(1, provisionSpawns.get());
        assertEquals(1, bootSpecs.size());
        UmlLaunchSpec firstBoot = bootSpecs.get(0);
        assertTrue(firstBoot.kernelPath().endsWith("libuml_kernel_full.so"));
        assertTrue(firstBoot.stubExePath().endsWith("libuml_stub_full.so"));
        assertEquals(1024, firstBoot.memMb());
        assertTrue(firstBoot.argv().contains("uminit=/sbin/init"));
        assertTrue(firstBoot.argv().contains("umroot=/dev/ubda"));
        // W02·03: the resolved vCPU selection must survive the whole wiring chain.
        assertEquals("the SMP payload resolves the requested 2 cores", 2, firstBoot.vcpus());
        assertTrue("the full-smp payload must be tagged as an SMP kernel", firstBoot.smpKernel());
        assertTrue("the argv must carry the ncpus knob for a 2-vCPU SMP launch",
                firstBoot.argv().contains("ncpus=2"));
        Path timelineFile;
        try (var timelineStream = java.nio.file.Files.walk(filesDir.toPath())) {
            timelineFile = timelineStream
                    .filter(p -> p.getFileName().toString().equals("launch-timeline.jsonl"))
                    .findFirst()
                    .orElse(null);
        }
        assertNotNull("a launch timeline must exist for the boot", timelineFile);
        assertTrue("the timeline must record the resolved vCPU count",
                new String(java.nio.file.Files.readAllBytes(timelineFile),
                        StandardCharsets.UTF_8).contains("\"resolvedVcpuCount\":2"));

        // Launching Debian with FAST_UP_ARM64 on an unpersisted/un-stored launcher fails closed
        // with DistroNotCreatableException without falling back to FULL_SMP_ARM64.
        UmlInstanceLauncher unstoredLauncher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                sharedFactory,
                registry,
                provisioner,
                (params, distroId) -> new UmlInstanceRootfsProvisioner.SeedInput(
                        "debian", "13", seedTar, null, null, seedSha, fakeTarXz.length),
                new Object(),
                null,
                FIXED_CLOCK,
                () -> mono.addAndGet(1_000_000L),
                200L,
                200L,
                200L);
        InstanceStrategyLauncher.LaunchParameters fastDebianParams =
                new InstanceStrategyLauncher.LaunchParameters(
                        java.util.UUID.randomUUID().toString(),
                        debian.bridgeToken(),
                        "debian-13-rootfs.tar.xz",
                        debian.rootVolume().toString(),
                        filesDir.toPath().resolve("runtime").resolve(debian.id()).toString(),
                        filesDir.toPath().resolve("distro-inputs").toString(),
                        null,
                        debian.hardwareConfig(),
                        null, null, null,
                        debian.hostname(),
                        debian.defaultUser(),
                        false,
                        null,
                        "fast-up-arm64");
        try {
            unstoredLauncher.launch(fastDebianParams);
            fail("expected FAST_UP_ARM64 launch of Debian to refuse");
        } catch (UmlDistroCapabilityCatalog.DistroNotCreatableException refused) {
            assertEquals("debian", refused.verdict().distroId());
            assertEquals(UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64, refused.verdict().profile());
        }
    }

    @Test
    public void resolveKernelProfileRejectsExplicitVsPersistedConflictAndAutoMarksSystemdOsc()
            throws Exception {
        File root = tmp.newFolder("profile-conflict-and-osc");
        File nativeDir = new File(root, "lib");
        File filesDir = new File(root, "files");
        Files.createDirectories(nativeDir.toPath());
        Files.createDirectories(filesDir.toPath().resolve("instances"));
        Files.createFile(nativeDir.toPath().resolve("libuml_kernel.so"));
        Files.createFile(nativeDir.toPath().resolve("libuml_stub.so"));
        Files.createFile(nativeDir.toPath().resolve("libuml_kernel_full.so"));
        Files.createFile(nativeDir.toPath().resolve("libuml_stub_full.so"));

        InstanceLifecycle.FileStore store =
                new InstanceLifecycle.FileStore(filesDir.toPath().resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, FIXED_CLOCK);
        InstanceLifecycle.Instance debian = new IsolatedQaExecutionEntry(() -> true, () -> 4096)
                .ensurePersistentDebianInstance(store, controller, filesDir.toPath().resolve("qa-uml-roots"));
        cleanupInstanceIds.add(debian.id());
        Path volume = debian.rootVolume();
        try (var ch = Files.newByteChannel(
                volume, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)) {
            ch.position(0x438);
            ch.write(java.nio.ByteBuffer.wrap(new byte[] {0x53, (byte) 0xEF}));
            ch.position(StorageContract.MIN_ROOT_VOLUME_BYTES - 1L);
            ch.write(java.nio.ByteBuffer.wrap(new byte[] {0}));
        }

        FakeUmlProcessHandle handle = new FakeUmlProcessHandle(6010L, new CountDownLatch(1), 0);
        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicLong mono = new AtomicLong(1_000_000L);
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                (spec, cols, rows) -> handle,
                registry,
                new UmlInstanceRootfsProvisioner(
                        (spec, cols, rows) -> new ImmediateConsoleProcess(0, ""),
                        registry,
                        stageDir -> {},
                        path -> 8L * 1024L * 1024L * 1024L,
                        FIXED_CLOCK),
                (params, distroId) -> {
                    throw new AssertionError("no cold seed needed");
                },
                store.stateMonitor(),
                store,
                FIXED_CLOCK,
                () -> mono.addAndGet(1_000_000L),
                200L,
                200L,
                200L);

        // 1. Conflicting explicit vs persisted kernelProfile fails closed.
        InstanceStrategyLauncher.LaunchParameters conflicting =
                new InstanceStrategyLauncher.LaunchParameters(
                        debian.id(),
                        debian.bridgeToken(),
                        "debian-13-rootfs.tar.xz",
                        volume.toString(),
                        filesDir.toPath().resolve("runtime").resolve(debian.id()).toString(),
                        filesDir.toPath().resolve("distro-inputs").toString(),
                        null,
                        debian.hardwareConfig(),
                        null, null, null,
                        debian.hostname(),
                        debian.defaultUser(),
                        false,
                        null,
                        "fast-up-arm64");
        // Note: debian persisted kernelProfile is "full-smp-arm64"; requesting "fast-up-arm64" conflicts.
        // Wait until first checking auto OSC on matching launch? Test conflict directly right here:
        try {
            launcher.launch(conflicting);
            fail("expected conflicting kernelProfile to throw IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("Conflicting kernelProfile"));
        }

        // 2. Session.terminalOutput() automatically marks SYSTEMD_READY on OSC 133;O;orchestella=systemd-ready.
        InstanceStrategyLauncher.LaunchParameters matching =
                new InstanceStrategyLauncher.LaunchParameters(
                        debian.id(),
                        debian.bridgeToken(),
                        "debian-13-rootfs.tar.xz",
                        volume.toString(),
                        filesDir.toPath().resolve("runtime").resolve(debian.id()).toString(),
                        filesDir.toPath().resolve("distro-inputs").toString(),
                        null,
                        debian.hardwareConfig(),
                        null, null, null,
                        debian.hostname(),
                        debian.defaultUser(),
                        false,
                        null,
                        debian.kernelProfile());
        String launchGen = InstanceLaunchGuard.begin(debian.id());
        assertNotNull("expected launch guard generation", launchGen);
        try {
            ExecutionSession session = launcher.launch(matching);
            assertTrue(session instanceof UmlInstanceLauncher.Session);
            UmlInstanceLauncher.Session umlSession = (UmlInstanceLauncher.Session) session;
            assertEquals(-1L, umlSession.launchTimeline().elapsedMs(LaunchTimeline.Stage.SYSTEMD_READY));
            handle.guestPtyOut().write(
                    ("\u001b]133;B;orchestella=prompt\u0007"
                            + "\u001b]133;O;orchestella=systemd-ready\u0007\n")
                            .getBytes(StandardCharsets.UTF_8));
            handle.guestPtyOut().flush();
            awaitCondition(
                    () -> umlSession.launchTimeline().elapsedMs(LaunchTimeline.Stage.SYSTEMD_READY) >= 0L,
                    5_000,
                    "expected SYSTEMD_READY to be marked automatically");
            ((RuntimeOwnedSession) session).stopRuntime(200L);
        } finally {
            InstanceLaunchGuard.end(debian.id(), launchGen);
        }
    }

    @Test(timeout = 20_000)
    public void assembledDebianFullProfileRebootsWithoutSeedAfterCacheDeletion() throws Exception {
        Path root = tmp.newFolder("debian-reboot-no-seed").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(new File(filesDir, "instances").mkdirs());
        assertTrue(nativeDir.mkdirs());
        Map<String, String> expectedFullPins = writeFullAndFastBinaries(nativeDir.toPath());
        Map<String, String> manifestDigests = new LinkedHashMap<>(expectedFullPins);

        Path storeDir = filesDir.toPath().resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, FIXED_CLOCK);
        InstanceLifecycle.Instance debian = new IsolatedQaExecutionEntry(() -> true, () -> 4096)
                .ensurePersistentDebianInstance(store, controller, filesDir.toPath().resolve("qa-uml-roots"));
        cleanupInstanceIds.add(debian.id());

        byte[] fakeTarXz = "FAKE_DEBIAN_13_TAR_XZ_W0202".getBytes(StandardCharsets.UTF_8);
        Path seedTar = Files.createDirectories(filesDir.toPath().resolve("distro-inputs"))
                .resolve("debian-13-rootfs.tar.xz");
        Files.write(seedTar, fakeTarXz);
        String seedSha = sha256Hex(fakeTarXz);

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicInteger provisionSpawns = new AtomicInteger();
        List<UmlLaunchSpec> bootSpecs = new ArrayList<>();
        UmlProcessFactory sharedFactory = fakePersistentExt4Factory(provisionSpawns, bootSpecs, 6100L);
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                sharedFactory, registry, stubProvisionToolchain(), path -> 8L * 1024L * 1024L * 1024L, FIXED_CLOCK);

        AtomicBoolean allowSeedLookup = new AtomicBoolean(true);
        AtomicLong mono = new AtomicLong(1_000_000L);
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                sharedFactory,
                registry,
                new UmlInstanceBudget(
                        () -> new UmlInstanceBudget.HostMemorySnapshot(65536, 65536, false),
                        () -> 0,
                        UmlInstanceBudget.BudgetPolicy.defaults()),
                new io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry(),
                provisioner,
                (params, distroId) -> {
                    if (!allowSeedLookup.get() || !Files.isRegularFile(seedTar)) {
                        throw new AssertionError("seed supplier must not be invoked when rootfs cache is absent");
                    }
                    return new UmlInstanceRootfsProvisioner.SeedInput(
                            "debian", "13", seedTar, null, null, seedSha, fakeTarXz.length);
                },
                store.stateMonitor(),
                store,
                FIXED_CLOCK,
                () -> mono.addAndGet(1_000_000L),
                200L,
                200L,
                200L,
                () -> true,
                (profile, distroId, requireRootfsSeed) ->
                        StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                                profile,
                                distroId,
                                16384,
                                nativeDir,
                                manifestDigests,
                                expectedFullPins,
                                Files.isRegularFile(seedTar),
                                requireRootfsSeed,
                                true));

        InstanceLaunchCoordinator qaCoordinator = coordinator(
                store, filesDir, true, launcher, new RecordingUmlFaceLane(), new RecordingUi());
        InstanceLaunchCoordinator.LaunchOutcome boot1 = qaCoordinator.launch(debian);
        assertTrue(boot1 instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched);
        awaitCondition(() -> isStopped(store, debian.id()) && !registry.isReserved(debian.rootVolume()),
                5_000, "debian first provision did not complete cleanly");
        assertEquals(1, provisionSpawns.get());
        assertEquals(1, bootSpecs.size());
        assertNotNull(store.load(debian.id()).provisioningEvidence());

        // Delete the rootfs seed tarball and forbid seed lookup on reboot.
        Files.deleteIfExists(seedTar);
        allowSeedLookup.set(false);
        byte[] ext4Header = readHeadBytes(debian.rootVolume(), 2048);

        InstanceLifecycle.Instance reloadedDebian = store.load(debian.id());
        InstanceLaunchCoordinator.LaunchOutcome boot2 = qaCoordinator.launch(reloadedDebian);
        assertTrue("expected assembled Debian reboot without seed to succeed, got " + boot2,
                boot2 instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched);
        awaitCondition(() -> isStopped(store, debian.id()) && !registry.isReserved(debian.rootVolume()),
                5_000, "debian second boot did not complete cleanly");

        assertEquals("must not reprovision assembled ext4 volume", 1, provisionSpawns.get());
        assertEquals(2, bootSpecs.size());
        UmlLaunchSpec secondBoot = bootSpecs.get(1);
        assertTrue(secondBoot.kernelPath().endsWith("libuml_kernel_full.so"));
        assertTrue(secondBoot.stubExePath().endsWith("libuml_stub_full.so"));
        assertTrue(secondBoot.argv().contains("uminit=/sbin/init"));
        assertTrue(secondBoot.argv().contains("umroot=/dev/ubda"));
        assertEquals(
                java.util.Arrays.toString(ext4Header),
                java.util.Arrays.toString(readHeadBytes(debian.rootVolume(), 2048)));

        // Direct launch with blank rootfsFileName ("") also resolves persisted Debian identity.
        String blankRootfsGen = InstanceLaunchGuard.begin(debian.id());
        assertNotNull(blankRootfsGen);
        try {
            ExecutionSession boot3Session = launcher.launch(withOverrides(
                    fullDebianLaunchParams(filesDir, reloadedDebian),
                    "",
                    debian.rootVolume().toString(),
                    null));
            assertEquals(3, bootSpecs.size());
            assertTrue(bootSpecs.get(2).argv().contains("uminit=/sbin/init"));
            ((RuntimeOwnedSession) boot3Session).stopRuntime(200L);
        } finally {
            InstanceLaunchGuard.end(debian.id(), blankRootfsGen);
        }
    }

    @Test(timeout = 20_000)
    public void unassembledFullProfileWithMissingOrTamperedSeedRefusesCreation() throws Exception {
        Path root = tmp.newFolder("debian-missing-tampered-seed").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(new File(filesDir, "instances").mkdirs());
        assertTrue(nativeDir.mkdirs());
        Map<String, String> expectedFullPins = writeFullAndFastBinaries(nativeDir.toPath());
        Map<String, String> manifestDigests = new LinkedHashMap<>(expectedFullPins);

        Path storeDir = filesDir.toPath().resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, FIXED_CLOCK);
        InstanceLifecycle.Instance debian = new IsolatedQaExecutionEntry(() -> true, () -> 4096)
                .ensurePersistentDebianInstance(store, controller, filesDir.toPath().resolve("qa-uml-roots"));
        cleanupInstanceIds.add(debian.id());

        Path seedTar = filesDir.toPath().resolve("distro-inputs").resolve("debian-13-rootfs.tar.xz");
        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicInteger provisionSpawns = new AtomicInteger();
        List<UmlLaunchSpec> bootSpecs = new ArrayList<>();
        UmlProcessFactory sharedFactory = fakePersistentExt4Factory(provisionSpawns, bootSpecs, 6200L);
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                sharedFactory, registry, stubProvisionToolchain(), path -> 8L * 1024L * 1024L * 1024L, FIXED_CLOCK);

        AtomicLong mono = new AtomicLong(1_000_000L);
        String expectedSeedSha = sha256Hex("EXPECTED_DEBIAN_13".getBytes(StandardCharsets.UTF_8));
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                sharedFactory,
                registry,
                new UmlInstanceBudget(
                        () -> new UmlInstanceBudget.HostMemorySnapshot(65536, 65536, false),
                        () -> 0,
                        UmlInstanceBudget.BudgetPolicy.defaults()),
                new io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry(),
                provisioner,
                (params, distroId) -> new UmlInstanceRootfsProvisioner.SeedInput(
                        "debian", "13", seedTar, null, null,
                        expectedSeedSha, 18L),
                store.stateMonitor(),
                store,
                FIXED_CLOCK,
                () -> mono.addAndGet(1_000_000L),
                200L,
                200L,
                200L,
                () -> true,
                (profile, distroId, requireRootfsSeed) ->
                        StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                                profile,
                                distroId,
                                16384,
                                nativeDir,
                                manifestDigests,
                                expectedFullPins,
                                Files.isRegularFile(seedTar),
                                requireRootfsSeed,
                                true));

        InstanceLaunchCoordinator qaCoordinator = coordinator(
                store, filesDir, true, launcher, new RecordingUmlFaceLane(), new RecordingUi());
        InstanceLaunchCoordinator.LaunchOutcome missingOutcome = qaCoordinator.launch(debian);
        assertTrue(missingOutcome instanceof InstanceLaunchCoordinator.LaunchOutcome.Failed);
        Throwable missingFailure = ((InstanceLaunchCoordinator.LaunchOutcome.Failed) missingOutcome).getFailure();
        assertTrue(missingFailure instanceof UmlInstanceLauncher.UmlPayloadVerificationException);
        assertTrue(missingFailure.getMessage(),
                missingFailure.getMessage().contains(UmlKernelPayloadContract.FailureCode.MISSING_PAYLOAD.name()));
        assertEquals(0, provisionSpawns.get());
        assertEquals(0, bootSpecs.size());

        // Present a tampered seed tarball -> provisioner rejects checksum/size mismatch cleanly.
        Files.createDirectories(seedTar.getParent());
        Files.write(seedTar, "TAMPERED_DEBIAN_13".getBytes(StandardCharsets.UTF_8));
        InstanceLaunchCoordinator.LaunchOutcome tamperedOutcome = qaCoordinator.launch(store.load(debian.id()));
        assertTrue(tamperedOutcome instanceof InstanceLaunchCoordinator.LaunchOutcome.Failed);
        Throwable tamperedFailure = ((InstanceLaunchCoordinator.LaunchOutcome.Failed) tamperedOutcome).getFailure();
        assertTrue(tamperedFailure instanceof UmlInstanceRootfsProvisioner.ProvisionException);
        assertEquals(0, provisionSpawns.get());
        assertEquals(0, bootSpecs.size());
    }

    @Test(timeout = 20_000)
    public void missingOrEmptiedAssembledVolumeRefusesSilentReprovisionAndPreservesMetadata()
            throws Exception {
        Path root = tmp.newFolder("missing-assembled-vol").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(new File(filesDir, "instances").mkdirs());
        assertTrue(nativeDir.mkdirs());
        Map<String, String> expectedFullPins = writeFullAndFastBinaries(nativeDir.toPath());
        Map<String, String> manifestDigests = new LinkedHashMap<>(expectedFullPins);

        Path storeDir = filesDir.toPath().resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, FIXED_CLOCK);
        InstanceLifecycle.Instance debian = new IsolatedQaExecutionEntry(() -> true, () -> 4096)
                .ensurePersistentDebianInstance(store, controller, filesDir.toPath().resolve("qa-uml-roots"));
        cleanupInstanceIds.add(debian.id());
        writeMinimalExt4Header(debian.rootVolume());
        controller.recordProvisioning(
                debian.id(),
                new InstanceLifecycle.ProvisioningEvidence(
                        InstanceLifecycle.PROVISIONING_MARKER_VERSION, "a".repeat(64), 1_789_000_000_000L));
        InstanceLifecycle.Instance provisioned = store.load(debian.id());

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicLong mono = new AtomicLong(1_000_000L);
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                (spec, cols, rows) -> new FakeUmlProcessHandle(6300L, new CountDownLatch(0), 0),
                registry,
                new UmlInstanceBudget(
                        () -> new UmlInstanceBudget.HostMemorySnapshot(65536, 65536, false),
                        () -> 0,
                        UmlInstanceBudget.BudgetPolicy.defaults()),
                new io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry(),
                new UmlInstanceRootfsProvisioner(
                        (spec, cols, rows) -> {
                            throw new AssertionError("must not reprovision lost assembled volume");
                        },
                        registry,
                        stubProvisionToolchain(),
                        path -> 8L * 1024L * 1024L * 1024L,
                        FIXED_CLOCK),
                (params, distroId) -> {
                    throw new AssertionError("must not consult seed when assembled volume vanished");
                },
                store.stateMonitor(),
                store,
                FIXED_CLOCK,
                () -> mono.addAndGet(1_000_000L),
                200L,
                200L,
                200L,
                () -> true,
                (profile, distroId, requireRootfsSeed) ->
                        StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                                profile, distroId, 16384, nativeDir, manifestDigests, expectedFullPins,
                                false, requireRootfsSeed, true));

        InstanceStrategyLauncher.LaunchParameters params = fullDebianLaunchParams(filesDir, provisioned);

        // 1. Deleted root volume -> recovery-required exception, metadata kept, no 0-byte stub created.
        Files.deleteIfExists(provisioned.rootVolume());
        try {
            launcher.launch(params);
            fail("expected UmlVolumeRecoveryException when assembled volume was deleted");
        } catch (UmlInstanceLauncher.UmlVolumeRecoveryException expected) {
            assertEquals(UmlBootPlan.RefusalCode.MISSING_ASSEMBLED_ROOT_VOLUME, expected.bootPlan().refusalCode());
        }
        assertFalse(Files.exists(provisioned.rootVolume()));
        assertNotNull(store.load(debian.id()).provisioningEvidence());

        // 2. Truncated/0-byte volume with provisioningEvidence -> same recovery refusal.
        Files.createFile(provisioned.rootVolume());
        try {
            launcher.launch(params);
            fail("expected UmlVolumeRecoveryException when assembled volume is empty");
        } catch (UmlInstanceLauncher.UmlVolumeRecoveryException expected) {
            assertEquals(UmlBootPlan.RefusalCode.MISSING_ASSEMBLED_ROOT_VOLUME, expected.bootPlan().refusalCode());
        }
        assertEquals(0L, Files.size(provisioned.rootVolume()));
        assertNotNull(store.load(debian.id()).provisioningEvidence());
    }

    @Test(timeout = 20_000)
    public void refusesBusyReservationCorruptVolumeAndConfigMismatchesPreservingDiskAndMetadata()
            throws Exception {
        Path root = tmp.newFolder("refusal-matrix").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(new File(filesDir, "instances").mkdirs());
        assertTrue(nativeDir.mkdirs());
        writeFullAndFastBinaries(nativeDir.toPath());

        Path storeDir = filesDir.toPath().resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, FIXED_CLOCK);
        InstanceLifecycle.Instance debian = new IsolatedQaExecutionEntry(() -> true, () -> 4096)
                .ensurePersistentDebianInstance(store, controller, filesDir.toPath().resolve("qa-uml-roots"));
        cleanupInstanceIds.add(debian.id());

        byte[] corruptSentinel = "CORRUPT_HEADER_DO_NOT_WIPE".getBytes(StandardCharsets.UTF_8);
        Files.write(debian.rootVolume(), corruptSentinel);
        controller.recordProvisioning(
                debian.id(),
                new InstanceLifecycle.ProvisioningEvidence(
                        InstanceLifecycle.PROVISIONING_MARKER_VERSION, "b".repeat(64), 1_789_000_000_000L));

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicLong mono = new AtomicLong(1_000_000L);
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                (spec, cols, rows) -> {
                    throw new AssertionError("refused launches must never spawn UML");
                },
                registry,
                new UmlInstanceRootfsProvisioner(
                        (spec, cols, rows) -> new ImmediateConsoleProcess(0, ""),
                        registry,
                        stageDir -> {},
                        path -> 8L * 1024L * 1024L * 1024L,
                        FIXED_CLOCK),
                (params, distroId) -> {
                    throw new AssertionError("refused launches must never load seed");
                },
                store.stateMonitor(),
                store,
                FIXED_CLOCK,
                () -> mono.addAndGet(1_000_000L),
                200L,
                200L,
                200L);

        // 1. Busy root reservation.
        UmlRootReservationRegistry.Reservation busyHold =
                registry.acquire(debian.rootVolume(), "other-owner", "gen-busy");
        try {
            try {
                launcher.launch(fullDebianLaunchParams(filesDir, debian));
                fail("expected RootVolumeBusyException");
            } catch (UmlRootReservationRegistry.RootVolumeBusyException ignored) {
                // Expected.
            }
        } finally {
            registry.release(busyHold);
        }

        // 2. Corrupt root volume header -> UmlVolumeRecoveryException(INVALID_ROOT_VOLUME), bytes kept.
        try {
            launcher.launch(fullDebianLaunchParams(filesDir, debian));
            fail("expected UmlVolumeRecoveryException for corrupt header");
        } catch (UmlInstanceLauncher.UmlVolumeRecoveryException expected) {
            assertEquals(UmlBootPlan.RefusalCode.INVALID_ROOT_VOLUME, expected.bootPlan().refusalCode());
        }
        assertEquals("CORRUPT_HEADER_DO_NOT_WIPE",
                new String(Files.readAllBytes(debian.rootVolume()), StandardCharsets.UTF_8));
        assertNotNull(store.load(debian.id()).provisioningEvidence());

        // Restore valid ext4 header for remaining config mismatch assertions.
        writeMinimalExt4Header(debian.rootVolume());

        // 3. Distro mismatch.
        try {
            launcher.launch(withOverrides(fullDebianLaunchParams(filesDir, debian),
                    "alpine-minirootfs-3.24.1-aarch64.tar.gz", debian.rootVolume().toString(), debian.kernelProfile()));
            fail("expected distro mismatch refusal");
        } catch (UmlInstanceLauncher.UmlLaunchAdmissionException expected) {
            assertEquals(UmlBootPlan.RefusalCode.CONFIG_MISMATCH, expected.bootPlan().refusalCode());
        }

        // 4. Root volume path mismatch.
        Path wrongVolume = filesDir.toPath().resolve("qa-uml-roots").resolve("other.raw");
        try {
            launcher.launch(withOverrides(fullDebianLaunchParams(filesDir, debian),
                    "debian-13-rootfs.tar.xz", wrongVolume.toString(), debian.kernelProfile()));
            fail("expected rootVolume path mismatch refusal");
        } catch (UmlInstanceLauncher.UmlLaunchAdmissionException expected) {
            assertEquals(UmlBootPlan.RefusalCode.CONFIG_MISMATCH, expected.bootPlan().refusalCode());
        }

        // 5. Unknown kernelProfile on an unpersisted instance.
        InstanceStrategyLauncher.LaunchParameters unknownProfileParams =
                new InstanceStrategyLauncher.LaunchParameters(
                        UUID.randomUUID().toString(),
                        debian.bridgeToken(),
                        "debian-13-rootfs.tar.xz",
                        debian.rootVolume().toString(),
                        filesDir.toPath().resolve("runtime").resolve("unknown-prof").toString(),
                        filesDir.toPath().resolve("distro-inputs").toString(),
                        null,
                        debian.hardwareConfig(),
                        null, null, null,
                        debian.hostname(),
                        debian.defaultUser(),
                        false,
                        null,
                        "ultra-v99-arm64");
        try {
            launcher.launch(unknownProfileParams);
            fail("expected unknown kernelProfile refusal");
        } catch (UmlInstanceLauncher.UmlLaunchAdmissionException expected) {
            assertEquals(UmlBootPlan.RefusalCode.UNKNOWN_KERNEL_PROFILE, expected.bootPlan().refusalCode());
        }

        // 6. Persisted non-UML strategy cannot be launched through UmlInstanceLauncher.
        Path swVol = filesDir.toPath().resolve("sw-vol.raw");
        writeMinimalExt4Header(swVol);
        InstanceLifecycle.Instance swInstance = new IsolatedQaExecutionEntry(() -> true, () -> 4096).createInstance(
                controller,
                new InstanceLifecycle.DistroReference("alpine", "3.24.1"),
                swVol,
                VmHardwareConfig.defaultConfig(),
                new InstanceUserConfig(
                        InstanceUserConfig.DEFAULT_ROOT_USER,
                        "orchestellaqa",
                        false,
                        "sw-test"),
                FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
                StorageContract.RootVolumeFormat.RAW_SPARSE,
                UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
        cleanupInstanceIds.add(swInstance.id());
        try {
            launcher.launch(new InstanceStrategyLauncher.LaunchParameters(
                    swInstance.id(),
                    swInstance.bridgeToken(),
                    "alpine-minirootfs-3.24.1-aarch64.tar.gz",
                    swVol.toString(),
                    filesDir.toPath().resolve("runtime").resolve(swInstance.id()).toString(),
                    filesDir.toPath().resolve("distro-inputs").toString(),
                    null,
                    swInstance.hardwareConfig(),
                    null, null, null,
                    swInstance.hostname(),
                    swInstance.defaultUser(),
                    false,
                    null,
                    null));
            fail("expected non-UML strategy refusal");
        } catch (UmlInstanceLauncher.UmlLaunchAdmissionException expected) {
            assertEquals(UmlBootPlan.RefusalCode.CONFIG_MISMATCH, expected.bootPlan().refusalCode());
        }
    }

    @Test(timeout = 20_000)
    public void nonQaChannelRefusesFullProfileLaunchViaCoordinatorAndDirectLauncherWithoutFallbackOrMutation()
            throws Exception {
        Path root = tmp.newFolder("non-qa-refusal").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(new File(filesDir, "instances").mkdirs());
        assertTrue(nativeDir.mkdirs());
        Map<String, String> expectedFullPins = writeFullAndFastBinaries(nativeDir.toPath());
        Map<String, String> manifestDigests = new LinkedHashMap<>(expectedFullPins);

        Path storeDir = filesDir.toPath().resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, FIXED_CLOCK);
        InstanceLifecycle.Instance debian = new IsolatedQaExecutionEntry(() -> true, () -> 4096)
                .ensurePersistentDebianInstance(store, controller, filesDir.toPath().resolve("qa-uml-roots"));
        cleanupInstanceIds.add(debian.id());
        writeMinimalExt4Header(debian.rootVolume());
        controller.recordProvisioning(
                debian.id(),
                new InstanceLifecycle.ProvisioningEvidence(
                        InstanceLifecycle.PROVISIONING_MARKER_VERSION, "c".repeat(64), 1_789_000_000_000L));
        InstanceLifecycle.Instance provisioned = store.load(debian.id());
        byte[] diskSentinelBefore = readHeadBytes(provisioned.rootVolume(), 2048);
        long diskSizeBefore = Files.size(provisioned.rootVolume());

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicLong mono = new AtomicLong(1_000_000L);
        UmlInstanceLauncher nonQaLauncher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                (spec, cols, rows) -> {
                    throw new AssertionError("non-QA full-profile launch must not spawn UML");
                },
                registry,
                new UmlInstanceBudget(
                        () -> new UmlInstanceBudget.HostMemorySnapshot(65536, 65536, false),
                        () -> 0,
                        UmlInstanceBudget.BudgetPolicy.defaults()),
                new io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry(),
                new UmlInstanceRootfsProvisioner(
                        (spec, cols, rows) -> new ImmediateConsoleProcess(0, ""),
                        registry,
                        stageDir -> {},
                        path -> 8L * 1024L * 1024L * 1024L,
                        FIXED_CLOCK),
                (params, distroId) -> {
                    throw new AssertionError("seed supplier must not run");
                },
                store.stateMonitor(),
                store,
                FIXED_CLOCK,
                () -> mono.addAndGet(1_000_000L),
                200L,
                200L,
                200L,
                () -> false,
                (profile, distroId, requireRootfsSeed) ->
                        StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                                profile, distroId, 16384, nativeDir, manifestDigests, expectedFullPins,
                                false, requireRootfsSeed, false));

        // 1. Coordinator with isolatedQaEnabled=false, explicitUmlLaunchAllowed=true, umlAtomicFallbackEnabled=true.
        List<ExecutionPolicyContract.LaunchDiagnostic> diagnostics = new ArrayList<>();
        AtomicBoolean qemuCalled = new AtomicBoolean(false);
        InstanceLaunchCoordinator nonQaCoordinator = new InstanceLaunchCoordinator(
                store,
                new FakeSettings(),
                new RecordingForeground(),
                new RecordingUi(),
                new StubCopy(),
                new NoOpDiagnostics(),
                UmlInstanceLauncher::takeLastCleanupResult,
                filesDir,
                () -> "64GB RAM",
                () -> false,
                params -> {
                    throw new AssertionError("AVF must not run");
                },
                params -> {
                    qemuCalled.set(true);
                    throw new AssertionError("QEMU atomic fallback must not run for channel refusal");
                },
                instanceId -> {
                    throw new UnsupportedOperationException();
                },
                instanceId -> {
                    throw new UnsupportedOperationException();
                },
                unarmedFacts(),
                Optional::empty,
                event -> {},
                LaneClock.system(),
                FIXED_CLOCK,
                () -> {},
                new RecordingUmlFaceLane(),
                () -> false,
                nonQaLauncher,
                diagnostics::add,
                () -> true,
                () -> true);

        // 16 KB non-QA host refuses via coordinator without QEMU fallback or disk mutation.
        InstanceLaunchCoordinator.LaunchOutcome coordinatorOutcome = nonQaCoordinator.launch(provisioned);
        assertTrue(coordinatorOutcome instanceof InstanceLaunchCoordinator.LaunchOutcome.Failed);
        Throwable failure = ((InstanceLaunchCoordinator.LaunchOutcome.Failed) coordinatorOutcome).getFailure();
        assertTrue("expected UmlLaunchAdmissionException, got " + failure,
                failure instanceof UmlInstanceLauncher.UmlLaunchAdmissionException);
        UmlInstanceLauncher.UmlLaunchAdmissionException refusal =
                (UmlInstanceLauncher.UmlLaunchAdmissionException) failure;
        assertEquals(UmlBootPlan.RefusalCode.CHANNEL_NOT_ALLOWED, refusal.bootPlan().refusalCode());
        assertFalse(qemuCalled.get());

        // 1b. QA_CANDIDATE distro (e.g. arch) is refused at coordinator gate with PROMOTION_GATE_LOCKED even on 4 KB.
        Path archVol = filesDir.toPath().resolve("qa-uml-roots").resolve("arch-qa-candidate.raw");
        writeMinimalExt4Header(archVol);
        InstanceLifecycle.Instance archCandidate = controller.create(
                new InstanceLifecycle.DistroReference("arch", "rolling"),
                archVol,
                provisioned.hardwareConfig(),
                new InstanceUserConfig(InstanceUserConfig.DEFAULT_ROOT_USER, "orchestellaqa", false, "qa-uml-arch"),
                ExecutionPolicyContract.InstanceExecutionIdentity.explicit(
                        FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                        StorageContract.RootVolumeFormat.RAW_SPARSE),
                "full-smp-arm64");
        cleanupInstanceIds.add(archCandidate.id());
        InstanceLaunchCoordinator.LaunchOutcome archOutcome = nonQaCoordinator.launch(archCandidate);
        assertTrue(archOutcome instanceof InstanceLaunchCoordinator.LaunchOutcome.Failed);
        Throwable archFailure = ((InstanceLaunchCoordinator.LaunchOutcome.Failed) archOutcome).getFailure();
        assertTrue("expected ExecutionPolicyRefusalException for QA candidate, got " + archFailure,
                archFailure instanceof ExecutionPolicyContract.ExecutionPolicyRefusalException);
        assertEquals(
                ExecutionPolicyContract.PreflightCode.PROMOTION_GATE_LOCKED,
                ((ExecutionPolicyContract.ExecutionPolicyRefusalException) archFailure).verdict().code());
        assertFalse(qemuCalled.get());
        assertTrue(diagnostics.stream().anyMatch(d -> d.preflightVerdict().isRefused()));

        // 2. Direct launcher invocation also refuses with CHANNEL_NOT_ALLOWED.
        try {
            nonQaLauncher.launch(fullDebianLaunchParams(filesDir, provisioned));
            fail("expected UmlLaunchAdmissionException on non-QA direct launch");
        } catch (UmlInstanceLauncher.UmlLaunchAdmissionException expected) {
            assertEquals(UmlBootPlan.RefusalCode.CHANNEL_NOT_ALLOWED, expected.bootPlan().refusalCode());
        }

        // Disk and metadata must remain completely preserved.
        assertEquals(diskSizeBefore, Files.size(provisioned.rootVolume()));
        assertEquals(
                java.util.Arrays.toString(diskSentinelBefore),
                java.util.Arrays.toString(readHeadBytes(provisioned.rootVolume(), 2048)));
        InstanceLifecycle.Instance after = store.load(debian.id());
        assertEquals(provisioned.provisioningEvidence(), after.provisioningEvidence());
        assertEquals("full-smp-arm64", after.kernelProfile());
    }

    @Test(timeout = 20_000)
    public void missingOrTamperedFullBinaryOnAssembledVolumeRefusesExplicitlyWithoutFallback()
            throws Exception {
        Path root = tmp.newFolder("missing-tampered-bin").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(new File(filesDir, "instances").mkdirs());
        assertTrue(nativeDir.mkdirs());
        Map<String, String> expectedFullPins = writeFullAndFastBinaries(nativeDir.toPath());
        Map<String, String> manifestDigests = new LinkedHashMap<>(expectedFullPins);

        Path storeDir = filesDir.toPath().resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, FIXED_CLOCK);
        InstanceLifecycle.Instance debian = new IsolatedQaExecutionEntry(() -> true, () -> 4096)
                .ensurePersistentDebianInstance(store, controller, filesDir.toPath().resolve("qa-uml-roots"));
        cleanupInstanceIds.add(debian.id());
        writeMinimalExt4Header(debian.rootVolume());
        controller.recordProvisioning(
                debian.id(),
                new InstanceLifecycle.ProvisioningEvidence(
                        InstanceLifecycle.PROVISIONING_MARKER_VERSION, "d".repeat(64), 1_789_000_000_000L));
        InstanceLifecycle.Instance provisioned = store.load(debian.id());

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicBoolean umlSpawned = new AtomicBoolean(false);
        AtomicBoolean qemuSpawned = new AtomicBoolean(false);
        AtomicInteger pageSize = new AtomicInteger(-1);
        AtomicLong mono = new AtomicLong(1_000_000L);
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                (spec, cols, rows) -> {
                    umlSpawned.set(true);
                    throw new AssertionError("must not spawn UML with missing/tampered full binary");
                },
                registry,
                new UmlInstanceBudget(
                        () -> new UmlInstanceBudget.HostMemorySnapshot(65536, 65536, false),
                        () -> 0,
                        UmlInstanceBudget.BudgetPolicy.defaults()),
                new io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry(),
                new UmlInstanceRootfsProvisioner(
                        (spec, cols, rows) -> new ImmediateConsoleProcess(0, ""),
                        registry,
                        stageDir -> {},
                        path -> 8L * 1024L * 1024L * 1024L,
                        FIXED_CLOCK),
                (params, distroId) -> {
                    throw new AssertionError("seed must not be requested");
                },
                store.stateMonitor(),
                store,
                FIXED_CLOCK,
                () -> mono.addAndGet(1_000_000L),
                200L,
                200L,
                200L,
                () -> true,
                (profile, distroId, requireRootfsSeed) ->
                        StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                                profile, distroId, pageSize.get(), nativeDir, manifestDigests, expectedFullPins,
                                false, requireRootfsSeed, true));

        InstanceLaunchCoordinator coordinatorWithFallback = new InstanceLaunchCoordinator(
                store,
                new FakeSettings(),
                new RecordingForeground(),
                new RecordingUi(),
                new StubCopy(),
                new NoOpDiagnostics(),
                UmlInstanceLauncher::takeLastCleanupResult,
                filesDir,
                () -> "64GB RAM",
                () -> false,
                params -> {
                    throw new AssertionError("AVF must not run");
                },
                params -> {
                    qemuSpawned.set(true);
                    throw new AssertionError("QEMU must not run");
                },
                instanceId -> {
                    throw new UnsupportedOperationException();
                },
                instanceId -> {
                    throw new UnsupportedOperationException();
                },
                unarmedFacts(),
                Optional::empty,
                event -> {},
                LaneClock.system(),
                FIXED_CLOCK,
                () -> {},
                new RecordingUmlFaceLane(),
                () -> true,
                launcher,
                diagnostic -> {},
                () -> true,
                () -> true);

        // Missing sysconf evidence must stay retryable without triggering an engine switch.
        var unknownPage = coordinatorWithFallback.launch(provisioned);
        assertTrue(unknownPage instanceof InstanceLaunchCoordinator.LaunchOutcome.Failed);
        var pageFailure = ((InstanceLaunchCoordinator.LaunchOutcome.Failed) unknownPage).getFailure();
        assertTrue("unexpected failure: " + pageFailure,
                pageFailure instanceof UmlInstanceLauncher.UmlLaunchAdmissionException);
        assertTrue(pageFailure.getMessage().contains("重试"));
        assertFalse(umlSpawned.get() || qemuSpawned.get());
        pageSize.set(16384);

        // 1. Delete libuml_kernel_full.so -> UmlPayloadVerificationException(MISSING_PAYLOAD/PROFILE_MISMATCH).
        Path fullKernelPath = nativeDir.toPath().resolve("libuml_kernel_full.so");
        byte[] savedKernel = Files.readAllBytes(fullKernelPath);
        Files.delete(fullKernelPath);
        InstanceLaunchCoordinator.LaunchOutcome missingKernel = coordinatorWithFallback.launch(store.load(debian.id()));
        assertTrue(missingKernel instanceof InstanceLaunchCoordinator.LaunchOutcome.Failed);
        Throwable missingKernelFailure = ((InstanceLaunchCoordinator.LaunchOutcome.Failed) missingKernel).getFailure();
        assertTrue(missingKernelFailure instanceof UmlInstanceLauncher.UmlPayloadVerificationException);
        String missingMsg = missingKernelFailure.getMessage();
        assertTrue(missingMsg, missingMsg.contains(UmlKernelPayloadContract.FailureCode.PROFILE_MISMATCH.name())
                || missingMsg.contains(UmlKernelPayloadContract.FailureCode.MISSING_PAYLOAD.name()));
        assertFalse(umlSpawned.get());

        // 2. Replace libuml_kernel_full.so with tampered bytes -> UmlPayloadVerificationException(SHA256_MISMATCH).
        writeExecutablePayload(fullKernelPath, "TAMPERED_FULL_KERNEL");
        InstanceLaunchCoordinator.LaunchOutcome tamperedKernel = coordinatorWithFallback.launch(store.load(debian.id()));
        assertTrue(tamperedKernel instanceof InstanceLaunchCoordinator.LaunchOutcome.Failed);
        Throwable tamperedFailure = ((InstanceLaunchCoordinator.LaunchOutcome.Failed) tamperedKernel).getFailure();
        assertTrue(tamperedFailure instanceof UmlInstanceLauncher.UmlPayloadVerificationException);
        String tamperedMsg = tamperedFailure.getMessage();
        assertTrue(tamperedMsg, tamperedMsg.contains(UmlKernelPayloadContract.FailureCode.SHA256_MISMATCH.name()));
        assertFalse(umlSpawned.get());
        Files.write(fullKernelPath, savedKernel);

        // 3. Delete libuml_stub_full.so -> UmlPayloadVerificationException(MISSING_STUB).
        Path fullStubPath = nativeDir.toPath().resolve("libuml_stub_full.so");
        Files.delete(fullStubPath);
        InstanceLaunchCoordinator.LaunchOutcome missingStub = coordinatorWithFallback.launch(store.load(debian.id()));
        assertTrue(missingStub instanceof InstanceLaunchCoordinator.LaunchOutcome.Failed);
        Throwable missingStubFailure = ((InstanceLaunchCoordinator.LaunchOutcome.Failed) missingStub).getFailure();
        assertTrue(missingStubFailure instanceof UmlInstanceLauncher.UmlPayloadVerificationException);
        String missingStubMsg = missingStubFailure.getMessage();
        assertTrue(missingStubMsg, missingStubMsg.contains(UmlKernelPayloadContract.FailureCode.MISSING_STUB.name()));
        assertFalse(umlSpawned.get());
        assertFalse("missing/tampered full payload must not silently drop into QEMU", qemuSpawned.get());
    }

    @Test(timeout = 20_000)
    public void isolatedQaReusableSelectionAndSafRoundTripBootWithoutSeedAndRefuseNonQa()
            throws Exception {
        Path root = tmp.newFolder("saf-roundtrip-full-uml").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(new File(filesDir, "instances").mkdirs());
        assertTrue(nativeDir.mkdirs());
        Map<String, String> expectedFullPins = writeFullAndFastBinaries(nativeDir.toPath());
        Map<String, String> manifestDigests = new LinkedHashMap<>(expectedFullPins);

        Path storeDir1 = filesDir.toPath().resolve("instances");
        InstanceLifecycle.FileStore store1 = new InstanceLifecycle.FileStore(storeDir1);
        InstanceLifecycle.Controller controller1 = new InstanceLifecycle.Controller(store1, FIXED_CLOCK);
        IsolatedQaExecutionEntry qaEntry = new IsolatedQaExecutionEntry(() -> true, () -> 4096);

        InstanceLifecycle.Instance created = qaEntry.ensurePersistentDebianInstance(
                store1, controller1, filesDir.toPath().resolve("qa-uml-roots"));
        cleanupInstanceIds.add(created.id());
        // Calling ensurePersistentDebianInstance again while stopped/unlaunched reuses same id + volume.
        InstanceLifecycle.Instance reused1 = qaEntry.ensurePersistentDebianInstance(
                store1, controller1, filesDir.toPath().resolve("qa-uml-roots"));
        assertEquals(created.id(), reused1.id());
        assertEquals(created.rootVolume(), reused1.rootVolume());

        byte[] fakeTarXz = "FAKE_DEBIAN_13_SAF_TAR_XZ".getBytes(StandardCharsets.UTF_8);
        Path seedTar = Files.createDirectories(filesDir.toPath().resolve("distro-inputs"))
                .resolve("debian-13-rootfs.tar.xz");
        Files.write(seedTar, fakeTarXz);
        String seedSha = sha256Hex(fakeTarXz);

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicInteger provisionSpawns = new AtomicInteger();
        List<UmlLaunchSpec> bootSpecs = new ArrayList<>();
        UmlProcessFactory sharedFactory = fakePersistentExt4Factory(provisionSpawns, bootSpecs, 6400L);
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                sharedFactory, registry, stubProvisionToolchain(), path -> 8L * 1024L * 1024L * 1024L, FIXED_CLOCK);

        AtomicLong mono = new AtomicLong(1_000_000L);
        UmlInstanceLauncher launcher1 = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                sharedFactory,
                registry,
                new UmlInstanceBudget(
                        () -> new UmlInstanceBudget.HostMemorySnapshot(65536, 65536, false),
                        () -> 0,
                        UmlInstanceBudget.BudgetPolicy.defaults()),
                new io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry(),
                provisioner,
                (params, distroId) -> new UmlInstanceRootfsProvisioner.SeedInput(
                        "debian", "13", seedTar, null, null, seedSha, fakeTarXz.length),
                store1.stateMonitor(),
                store1,
                FIXED_CLOCK,
                () -> mono.addAndGet(1_000_000L),
                200L,
                200L,
                200L,
                () -> true,
                (profile, distroId, requireRootfsSeed) ->
                        StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                                profile, distroId, 16384, nativeDir, manifestDigests, expectedFullPins,
                                Files.isRegularFile(seedTar), requireRootfsSeed, true));

        InstanceLaunchCoordinator coord1 = coordinator(
                store1, filesDir, true, launcher1, new RecordingUmlFaceLane(), new RecordingUi());
        assertTrue(coord1.launch(created) instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched);
        awaitCondition(() -> isStopped(store1, created.id()) && !registry.isReserved(created.rootVolume()),
                5_000, "first boot before export did not finish");

        // ensurePersistentDebianInstance on already provisioned/stopped instance also reuses it.
        InstanceLifecycle.Instance reusedAfterProvision = qaEntry.ensurePersistentDebianInstance(
                store1, controller1, filesDir.toPath().resolve("qa-uml-roots"));
        assertEquals(created.id(), reusedAfterProvision.id());

        // Export via SAF (using a compact 1 MiB ext4 volume so pure-JVM test avoids 4 GiB disk I/O)
        // and import into a second store (simulating fresh install / restore without seed cache).
        Path safSourceVolume = filesDir.toPath().resolve("qa-uml-roots").resolve("saf-debian-src.raw");
        writeMinimalExt4Header(safSourceVolume, 1024L * 1024L);
        InstanceLifecycle.Instance safSource = qaEntry.createInstance(
                controller1,
                new InstanceLifecycle.DistroReference("debian", "13"),
                safSourceVolume,
                reusedAfterProvision.hardwareConfig(),
                new InstanceUserConfig(
                        InstanceUserConfig.DEFAULT_ROOT_USER,
                        "orchestellaqa",
                        false,
                        "qa-uml-debian"),
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                StorageContract.RootVolumeFormat.RAW_SPARSE,
                UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        cleanupInstanceIds.add(safSource.id());
        controller1.beginProvisioning(safSource.id());
        controller1.completeProvisioning(safSource.id());
        controller1.recordProvisioning(
                safSource.id(),
                new InstanceLifecycle.ProvisioningEvidence(
                        InstanceLifecycle.PROVISIONING_MARKER_VERSION, seedSha, 1_789_000_000_000L));
        ByteArrayOutputStream exportedZip = new ByteArrayOutputStream();
        AndroidSafExportAdapter exportAdapter = new AndroidSafExportAdapter(uri -> exportedZip, FIXED_CLOCK);
        exportAdapter.exportToDocumentUri(
                store1.load(safSource.id()),
                android.net.TestUri.create("content://saf/export-debian.zip"));

        File filesDir2 = root.resolve("files2").toFile();
        Path storeDir2 = filesDir2.toPath().resolve("instances");
        Files.createDirectories(storeDir2);
        InstanceLifecycle.FileStore store2 = new InstanceLifecycle.FileStore(storeDir2);
        InstanceLifecycle.Controller controller2 = new InstanceLifecycle.Controller(store2, FIXED_CLOCK);
        Path restoredVolume = filesDir2.toPath().resolve("qa-uml-roots").resolve("restored-debian.raw");
        AndroidSafImportAdapter importAdapter = new AndroidSafImportAdapter(
                uri -> new ByteArrayInputStream(exportedZip.toByteArray()), FIXED_CLOCK);
        InstanceLifecycle.Instance imported = importAdapter.importFromDocumentUri(
                android.net.TestUri.create("content://saf/export-debian.zip"), restoredVolume, controller2);
        cleanupInstanceIds.add(imported.id());

        assertNotNull(imported.provisioningEvidence());
        assertEquals("full-smp-arm64", imported.kernelProfile());
        assertEquals(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                imported.executionIdentity().strategy().strategy());

        Files.deleteIfExists(seedTar);
        UmlInstanceLauncher qaImportedLauncher = new UmlInstanceLauncher(
                nativeDir,
                filesDir2,
                sharedFactory,
                registry,
                new UmlInstanceBudget(
                        () -> new UmlInstanceBudget.HostMemorySnapshot(65536, 65536, false),
                        () -> 0,
                        UmlInstanceBudget.BudgetPolicy.defaults()),
                new io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry(),
                new UmlInstanceRootfsProvisioner(
                        (spec, cols, rows) -> {
                            if (spec.rootMode() == UmlLaunchSpec.RootMode.HOSTFS
                                    && Files.isRegularFile(spec.ephemeralRootDir()
                                            .resolve("guest-assets/shell-refresh/refresh.sh"))) {
                                String script = new String(
                                        Files.readAllBytes(spec.ephemeralRootDir().resolve("um-command.sh")),
                                        StandardCharsets.UTF_8);
                                assertFalse(script.contains("mkfs"));
                                var marker = java.util.regex.Pattern.compile(
                                        "ORCHESTELLA_UML_SHELL_REFRESH_OK [0-9a-f-]{36} ").matcher(script);
                                assertTrue(marker.find());
                                return new ImmediateConsoleProcess(0, marker.group() + "CURRENT\n");
                            }
                            throw new AssertionError("SAF imported volume must not re-provision");
                        },
                        registry,
                        stubProvisionToolchain(),
                        path -> 8L * 1024L * 1024L * 1024L,
                        FIXED_CLOCK),
                (params, distroId) -> {
                    throw new AssertionError("SAF imported volume must not request seed");
                },
                store2.stateMonitor(),
                store2,
                FIXED_CLOCK,
                () -> mono.addAndGet(1_000_000L),
                200L,
                200L,
                200L,
                () -> true,
                (profile, distroId, requireRootfsSeed) ->
                        StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                                profile, distroId, 16384, nativeDir, manifestDigests, expectedFullPins,
                                false, requireRootfsSeed, true));

        InstanceLaunchCoordinator qaCoord2 = coordinator(
                store2, filesDir2, true, qaImportedLauncher, new RecordingUmlFaceLane(), new RecordingUi());
        InstanceLaunchCoordinator.LaunchOutcome importedBoot = qaCoord2.launch(imported);
        assertTrue("imported Debian full-profile instance must reboot without seed",
                importedBoot instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched);
        awaitCondition(() -> isStopped(store2, imported.id()) && !registry.isReserved(imported.rootVolume()),
                5_000, "imported Debian boot did not finish");
        assertEquals(2, bootSpecs.size());
        assertTrue(bootSpecs.get(1).kernelPath().endsWith("libuml_kernel_full.so"));
        assertTrue(bootSpecs.get(1).argv().contains("uminit=/sbin/init"));

        // Same SAF-imported instance is refused by non-QA channel coordinator without fallback.
        UmlInstanceLauncher nonQaImportedLauncher = new UmlInstanceLauncher(
                nativeDir, filesDir2,
                (spec, cols, rows) -> {
                    throw new AssertionError("non-QA channel must not spawn imported full-profile UML");
                },
                registry,
                new UmlInstanceBudget(
                        () -> new UmlInstanceBudget.HostMemorySnapshot(65536, 65536, false),
                        () -> 0,
                        UmlInstanceBudget.BudgetPolicy.defaults()),
                new io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry(),
                provisioner,
                (params, distroId) -> {
                    throw new AssertionError("seed must not run");
                },
                store2.stateMonitor(),
                store2,
                FIXED_CLOCK,
                () -> mono.addAndGet(1_000_000L),
                200L,
                200L,
                200L,
                () -> false,
                (profile, distroId, requireRootfsSeed) ->
                        StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                                profile, distroId, 16384, nativeDir, manifestDigests, expectedFullPins,
                                false, requireRootfsSeed, false));
        InstanceLaunchCoordinator nonQaCoord = new InstanceLaunchCoordinator(
                store2,
                new FakeSettings(),
                new RecordingForeground(),
                new RecordingUi(),
                new StubCopy(),
                new NoOpDiagnostics(),
                UmlInstanceLauncher::takeLastCleanupResult,
                filesDir2,
                () -> "64GB RAM",
                () -> false,
                params -> { throw new AssertionError("AVF must not run"); },
                params -> { throw new AssertionError("QEMU must not run"); },
                id -> { throw new UnsupportedOperationException(); },
                id -> { throw new UnsupportedOperationException(); },
                unarmedFacts(),
                Optional::empty,
                event -> {},
                LaneClock.system(),
                FIXED_CLOCK,
                () -> {},
                new RecordingUmlFaceLane(),
                () -> false,
                nonQaImportedLauncher,
                diagnostic -> {},
                () -> true,
                () -> true);
        InstanceLaunchCoordinator.LaunchOutcome nonQaOutcome = nonQaCoord.launch(store2.load(imported.id()));
        assertTrue(nonQaOutcome instanceof InstanceLaunchCoordinator.LaunchOutcome.Failed);
        Throwable nonQaFailure = ((InstanceLaunchCoordinator.LaunchOutcome.Failed) nonQaOutcome).getFailure();
        assertTrue("expected UmlLaunchAdmissionException on 16 KB non-QA host, got " + nonQaFailure,
                nonQaFailure instanceof UmlInstanceLauncher.UmlLaunchAdmissionException);
        assertEquals(
                UmlBootPlan.RefusalCode.CHANNEL_NOT_ALLOWED,
                ((UmlInstanceLauncher.UmlLaunchAdmissionException) nonQaFailure).bootPlan().refusalCode());
    }

    private static void writeExecutablePayload(Path path, String contents) throws IOException {
        File payload = Files.write(path, contents.getBytes(StandardCharsets.UTF_8)).toFile();
        if (!payload.canExecute()) {
            assertTrue("Could not mark fixture executable: " + path.getFileName(),
                    payload.setExecutable(true));
        }
    }

    private static Map<String, String> writeFullAndFastBinaries(Path nativeDir) throws IOException {
        writeExecutablePayload(nativeDir.resolve("libuml_kernel.so"), "fast-k");
        writeExecutablePayload(nativeDir.resolve("libuml_stub.so"), "fast-s");
        Path fullKernel = nativeDir.resolve("libuml_kernel_full.so");
        Path fullStub = nativeDir.resolve("libuml_stub_full.so");
        writeExecutablePayload(fullKernel, "full-k-w0202");
        writeExecutablePayload(fullStub, "full-s-w0202");
        Map<String, String> pins = new LinkedHashMap<>();
        pins.put("libuml_kernel_full.so", UmlKernelAssets.sha256Hex(fullKernel.toFile()));
        pins.put("libuml_stub_full.so", UmlKernelAssets.sha256Hex(fullStub.toFile()));
        return pins;
    }

    private static UmlProcessFactory fakePersistentExt4Factory(
            AtomicInteger provisionSpawns, List<UmlLaunchSpec> bootSpecs, long basePid) {
        return fakePersistentExt4Factory(
                provisionSpawns, bootSpecs, basePid, StorageContract.MIN_ROOT_VOLUME_BYTES);
    }

    private static UmlProcessFactory fakePersistentExt4Factory(
            AtomicInteger provisionSpawns,
            List<UmlLaunchSpec> bootSpecs,
            long basePid,
            long volumeBytes) {
        return (spec, cols, rows) -> {
            if (spec.rootMode() == UmlLaunchSpec.RootMode.HOSTFS) {
                provisionSpawns.incrementAndGet();
                String script = new String(
                        Files.readAllBytes(spec.ephemeralRootDir().resolve("um-command.sh")),
                        StandardCharsets.UTF_8);
                String okLine = extractSuccessMarker(script);
                writeMinimalExt4Header(spec.ubd0Path(), volumeBytes);
                return new ImmediateConsoleProcess(0, okLine + "\n");
            }
            bootSpecs.add(spec);
            return new FakeUmlProcessHandle(basePid + bootSpecs.size(), new CountDownLatch(0), 0);
        };
    }

    private static UmlInstanceRootfsProvisioner.ToolchainStager stubProvisionToolchain() {
        return stageDir -> {
            Files.createDirectories(stageDir.resolve("sbin"));
            Files.createDirectories(stageDir.resolve("etc"));
            Files.createDirectories(stageDir.resolve("bin"));
            Files.createDirectories(stageDir.resolve("opt/droidlayer"));
            Files.write(stageDir.resolve("sbin/mkfs.ext4"), "mkfs".getBytes(StandardCharsets.UTF_8));
            Files.write(stageDir.resolve("etc/mke2fs.conf"), "[defaults]\n".getBytes(StandardCharsets.UTF_8));
            Files.write(stageDir.resolve("bin/busybox"), "bb".getBytes(StandardCharsets.UTF_8));
            Files.write(stageDir.resolve("opt/droidlayer/guest-agent"), "agent".getBytes(StandardCharsets.UTF_8));
        };
    }

    private static void writeMinimalExt4Header(Path volume) throws IOException {
        writeMinimalExt4Header(volume, StorageContract.MIN_ROOT_VOLUME_BYTES);
    }

    private static void writeMinimalExt4Header(Path volume, long volumeBytes) throws IOException {
        if (volume.getParent() != null) {
            Files.createDirectories(volume.getParent());
        }
        try (var ch = Files.newByteChannel(
                volume,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE)) {
            ch.position(0x438);
            ch.write(java.nio.ByteBuffer.wrap(new byte[] {0x53, (byte) 0xEF}));
            ch.position(volumeBytes - 1L);
            ch.write(java.nio.ByteBuffer.wrap(new byte[] {0}));
        }
    }

    private static byte[] readHeadBytes(Path volume, int length) throws IOException {
        byte[] buf = new byte[length];
        try (RandomAccessFile raf = new RandomAccessFile(volume.toFile(), "r")) {
            raf.readFully(buf);
        }
        return buf;
    }

    private static InstanceStrategyLauncher.LaunchParameters fullDebianLaunchParams(
            File filesDir, InstanceLifecycle.Instance debian) {
        return withOverrides(
                new InstanceStrategyLauncher.LaunchParameters(
                        debian.id(),
                        debian.bridgeToken(),
                        "debian-13-rootfs.tar.xz",
                        debian.rootVolume().toString(),
                        filesDir.toPath().resolve("runtime").resolve(debian.id()).toString(),
                        filesDir.toPath().resolve("distro-inputs").toString(),
                        null,
                        debian.hardwareConfig(),
                        null, null, null,
                        debian.hostname(),
                        debian.defaultUser(),
                        false,
                        null,
                        debian.kernelProfile()),
                "debian-13-rootfs.tar.xz",
                debian.rootVolume().toString(),
                debian.kernelProfile());
    }

    private static InstanceStrategyLauncher.LaunchParameters withOverrides(
            InstanceStrategyLauncher.LaunchParameters base,
            String rootfsFileName,
            String rootVolume,
            String kernelProfile) {
        return new InstanceStrategyLauncher.LaunchParameters(
                base.instanceId,
                base.bridgeToken,
                rootfsFileName,
                rootVolume,
                base.runtimeDirectory,
                base.distroInputsDirectory,
                base.guestPassword,
                base.hardwareConfig,
                base.mirrorConfigFileName,
                base.mirrorConfigFileContent,
                base.firstBootScript,
                base.hostname,
                base.guestUser,
                base.hasSudo,
                base.sharedDirectory,
                kernelProfile);
    }

    @Test(timeout = 60_000)
    public void ubuntuFullProfileProvisionBootRebootWithoutSeedAndSafRoundTripContract() throws Exception {
        assertEquals("ubuntu", UmlInstanceLauncher.resolveDistroIdOrNull("ubuntu"));
        assertEquals(
                "ubuntu",
                UmlInstanceLauncher.resolveDistroIdOrNull("ubuntu-24.04.5-uml-arm64-rootfs.tar.gz"));

        Path root = tmp.newFolder("ubuntu-full-contract").toPath();
        File filesDir = root.resolve("files").toFile();
        File nativeDir = root.resolve("native").toFile();
        assertTrue(new File(filesDir, "instances").mkdirs());
        assertTrue(nativeDir.mkdirs());
        Map<String, String> expectedFullPins = writeFullAndFastBinaries(nativeDir.toPath());
        Map<String, String> manifestDigests = new LinkedHashMap<>(expectedFullPins);

        Path storeDir = filesDir.toPath().resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, FIXED_CLOCK);
        IsolatedQaExecutionEntry qaEntry = new IsolatedQaExecutionEntry(() -> true, () -> 4096);
        InstanceLifecycle.Instance ubuntu = qaEntry.ensurePersistentUbuntuInstance(
                store, controller, filesDir.toPath().resolve("qa-uml-roots"));
        cleanupInstanceIds.add(ubuntu.id());
        assertEquals("ubuntu", ubuntu.distro().id());
        assertEquals("24.04", ubuntu.distro().version());
        assertEquals("full-smp-arm64", ubuntu.kernelProfile());

        byte[] fakeTarGz = "FAKE_UBUNTU_2404_TAR_GZ_W0205".getBytes(StandardCharsets.UTF_8);
        Path seedTar = Files.createDirectories(filesDir.toPath().resolve("distro-inputs"))
                .resolve("ubuntu-24.04.5-uml-arm64-rootfs.tar.gz");
        Files.write(seedTar, fakeTarGz);
        String seedSha = sha256Hex(fakeTarGz);

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicInteger provisionSpawns = new AtomicInteger();
        AtomicInteger shellRefreshSpawns = new AtomicInteger();
        AtomicReference<Path> importedVolume = new AtomicReference<>();
        List<UmlLaunchSpec> bootSpecs = new ArrayList<>();
        UmlProcessFactory normalFactory = fakePersistentExt4Factory(provisionSpawns, bootSpecs, 6200L);
        UmlProcessFactory sharedFactory = (spec, cols, rows) -> {
            if (spec.rootMode() == UmlLaunchSpec.RootMode.HOSTFS
                    && Files.isRegularFile(spec.ephemeralRootDir().resolve("guest-assets/shell-refresh/refresh.sh"))) {
                assertEquals(importedVolume.get(), spec.ubd0Path());
                assertTrue(registry.isReserved(spec.ubd0Path()));
                assertNull(spec.credsHostfsDir());
                String script = new String(
                        Files.readAllBytes(spec.ephemeralRootDir().resolve("um-command.sh")),
                        StandardCharsets.UTF_8);
                assertFalse(script.contains("mkfs"));
                var marker = java.util.regex.Pattern.compile(
                        "ORCHESTELLA_UML_SHELL_REFRESH_OK [0-9a-f-]{36} ").matcher(script);
                assertTrue(marker.find());
                shellRefreshSpawns.incrementAndGet();
                return new ImmediateConsoleProcess(0, marker.group() + "UPDATED\n");
            }
            return normalFactory.spawn(spec, cols, rows);
        };
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                sharedFactory, registry, stubProvisionToolchain(), path -> 8L * 1024L * 1024L * 1024L, FIXED_CLOCK);

        AtomicBoolean allowSeedLookup = new AtomicBoolean(true);
        AtomicLong mono = new AtomicLong(1_000_000L);
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                sharedFactory,
                registry,
                new UmlInstanceBudget(
                        () -> new UmlInstanceBudget.HostMemorySnapshot(65536, 65536, false),
                        () -> 0,
                        UmlInstanceBudget.BudgetPolicy.defaults()),
                new io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry(),
                provisioner,
                (params, distroId) -> {
                    if (!allowSeedLookup.get() || !Files.isRegularFile(seedTar)) {
                        throw new AssertionError("seed supplier must not be invoked after assembly");
                    }
                    return new UmlInstanceRootfsProvisioner.SeedInput(
                            "ubuntu", "24.04", seedTar, null, null, seedSha, fakeTarGz.length);
                },
                store.stateMonitor(),
                store,
                FIXED_CLOCK,
                () -> mono.addAndGet(1_000_000L),
                200L,
                200L,
                200L,
                () -> true,
                (profile, distroId, requireRootfsSeed) ->
                        StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                                profile,
                                distroId,
                                16384,
                                nativeDir,
                                manifestDigests,
                                expectedFullPins,
                                Files.isRegularFile(seedTar),
                                requireRootfsSeed,
                                true));

        InstanceLaunchCoordinator qaCoordinator = coordinator(
                store, filesDir, true, launcher, new RecordingUmlFaceLane(), new RecordingUi());
        InstanceLaunchCoordinator.LaunchOutcome boot1 = qaCoordinator.launch(ubuntu);
        assertTrue(boot1 instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched);
        awaitCondition(() -> isStopped(store, ubuntu.id()) && !registry.isReserved(ubuntu.rootVolume()),
                5_000, "ubuntu first provision did not complete cleanly");
        assertEquals(1, provisionSpawns.get());
        assertEquals(1, bootSpecs.size());
        assertNotNull(store.load(ubuntu.id()).provisioningEvidence());

        // Delete cached rootfs seed and reboot assembled Ubuntu volume directly.
        Files.deleteIfExists(seedTar);
        allowSeedLookup.set(false);
        InstanceLifecycle.Instance reloadedUbuntu = store.load(ubuntu.id());
        InstanceLaunchCoordinator.LaunchOutcome boot2 = qaCoordinator.launch(reloadedUbuntu);
        assertTrue("expected assembled Ubuntu reboot without seed to succeed, got " + boot2,
                boot2 instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched);
        awaitCondition(() -> isStopped(store, ubuntu.id()) && !registry.isReserved(ubuntu.rootVolume()),
                5_000, "ubuntu seedless reboot did not complete cleanly");
        assertEquals(1, provisionSpawns.get());
        assertEquals(2, bootSpecs.size());

        // SAF archive export & restore preserves Ubuntu distro, execution identity, and kernelProfile.
        Path archive = root.resolve("ubuntu-saf-backup.zip");
        try (java.io.OutputStream archiveOut = new java.io.BufferedOutputStream(Files.newOutputStream(archive))) {
            controller.exportToArchive(ubuntu.id(), archiveOut);
        }
        Path restoredVol = Files.createDirectories(root.resolve("restored-volumes")).resolve("restored.raw");
        InstanceLifecycle.Instance restored;
        try (java.io.InputStream archiveIn = new java.io.BufferedInputStream(Files.newInputStream(archive))) {
            restored = controller.importFromArchive(archiveIn, restoredVol, null);
        }
        cleanupInstanceIds.add(restored.id());
        assertEquals("ubuntu", restored.distro().id());
        assertEquals("24.04", restored.distro().version());
        assertEquals("full-smp-arm64", restored.kernelProfile());
        assertEquals(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                restored.executionIdentity().strategy().strategy());
        assertEquals(
                StorageContract.RootVolumeFormat.RAW_SPARSE,
                restored.executionIdentity().volumeFormat().format());
        assertEquals(
                UmlVolumeInspector.VolumeState.EXT4_READY,
                UmlVolumeInspector.inspect(restored.rootVolume()).state());

        // Restored roots have no local receipt. Refresh the managed shell on the existing
        // image before booting it, even with the distribution seed absent.
        importedVolume.set(restored.rootVolume().toAbsolutePath().normalize());
        byte[] restoredHeader = readHeadBytes(restored.rootVolume(), 2048);
        assertTrue(qaCoordinator.launch(restored) instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched);
        awaitCondition(() -> isStopped(store, restored.id()) && !registry.isReserved(restored.rootVolume()),
                5_000, "restored Ubuntu did not stop");
        assertEquals(1, shellRefreshSpawns.get());
        assertEquals(1, provisionSpawns.get());
        assertEquals(importedVolume.get(), bootSpecs.get(2).ubd0Path());
        org.junit.Assert.assertArrayEquals(restoredHeader, readHeadBytes(restored.rootVolume(), 2048));

        assertTrue(qaCoordinator.launch(store.load(restored.id()))
                instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched);
        awaitCondition(() -> isStopped(store, restored.id()) && !registry.isReserved(restored.rootVolume()),
                5_000, "restored Ubuntu did not stop after its second boot");
        assertEquals(1, shellRefreshSpawns.get());
        assertEquals(importedVolume.get(), bootSpecs.get(3).ubd0Path());
    }

    @Test
    public void shellRefreshNonFatalFailureDegradesAndDisabledCachesReceiptWithoutReSpawning()
            throws Exception {
        File root = tmp.newFolder("uml-shell-refresh-resilience");
        File nativeDir = new File(root, "native");
        File filesDir = new File(root, "files");
        assertTrue(nativeDir.mkdirs());
        assertTrue(filesDir.mkdirs());
        Map<String, String> expectedFullPins = writeFullAndFastBinaries(nativeDir.toPath());
        Map<String, String> manifestDigests = new LinkedHashMap<>(expectedFullPins);

        Path storeDir = filesDir.toPath().resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, FIXED_CLOCK);
        IsolatedQaExecutionEntry qaEntry = new IsolatedQaExecutionEntry(() -> true, () -> 4096);
        InstanceLifecycle.Instance ubuntu = qaEntry.ensurePersistentUbuntuInstance(
                store, controller, filesDir.toPath().resolve("qa-uml-roots"));
        cleanupInstanceIds.add(ubuntu.id());
        // Pre-write an assembled ext4 image with no local shell receipt so every first boot tries refresh.
        Files.createDirectories(ubuntu.rootVolume().getParent());
        writeMinimalExt4Header(ubuntu.rootVolume(), 1024L * 1024L);

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicInteger provisionSpawns = new AtomicInteger();
        AtomicInteger refreshAttempts = new AtomicInteger();
        AtomicReference<String> refreshReply = new AtomicReference<>("FAIL");
        List<UmlLaunchSpec> bootSpecs = new ArrayList<>();
        UmlProcessFactory normalFactory = fakePersistentExt4Factory(provisionSpawns, bootSpecs, 6400L);
        UmlProcessFactory sharedFactory = (spec, cols, rows) -> {
            if (spec.rootMode() == UmlLaunchSpec.RootMode.HOSTFS
                    && Files.isRegularFile(spec.ephemeralRootDir().resolve("guest-assets/shell-refresh/refresh.sh"))) {
                refreshAttempts.incrementAndGet();
                String script = new String(
                        Files.readAllBytes(spec.ephemeralRootDir().resolve("um-command.sh")),
                        StandardCharsets.UTF_8);
                var marker = java.util.regex.Pattern.compile(
                        "ORCHESTELLA_UML_SHELL_REFRESH_OK [0-9a-f-]{36} ").matcher(script);
                assertTrue(marker.find());
                String mode = refreshReply.get();
                if ("FAIL".equals(mode)) {
                    return new ImmediateConsoleProcess(1, "simulated guest refresh failure\n");
                }
                return new ImmediateConsoleProcess(0, marker.group() + mode + "\n");
            }
            return normalFactory.spawn(spec, cols, rows);
        };
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                sharedFactory, registry, stubProvisionToolchain(), path -> 8L * 1024L * 1024L * 1024L, FIXED_CLOCK);
        AtomicLong mono = new AtomicLong(1_000_000L);
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                sharedFactory,
                registry,
                new UmlInstanceBudget(
                        () -> new UmlInstanceBudget.HostMemorySnapshot(65536, 65536, false),
                        () -> 0,
                        UmlInstanceBudget.BudgetPolicy.defaults()),
                new io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry(),
                provisioner,
                (params, distroId) -> {
                    throw new AssertionError("existing ext4 image must not request a seed");
                },
                store.stateMonitor(),
                store,
                FIXED_CLOCK,
                () -> mono.addAndGet(1_000_000L),
                200L,
                200L,
                200L,
                () -> true,
                (profile, distroId, requireRootfsSeed) ->
                        StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                                profile, distroId, 16384, nativeDir, manifestDigests,
                                expectedFullPins, false, requireRootfsSeed, true));
        InstanceLaunchCoordinator qaCoordinator = coordinator(
                store, filesDir, true, launcher, new RecordingUmlFaceLane(), new RecordingUi());

        // 1. Non-fatal shell-refresh failure degrades gracefully and still boots the VM.
        assertTrue(qaCoordinator.launch(ubuntu) instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched);
        awaitCondition(() -> isStopped(store, ubuntu.id()) && !registry.isReserved(ubuntu.rootVolume()),
                5_000, "degraded boot did not stop cleanly");
        assertEquals(1, refreshAttempts.get());
        assertEquals(1, bootSpecs.size());

        // 2. DISABLED outcome records the host receipt so subsequent boots do NOT respawn a helper VM.
        refreshReply.set("DISABLED");
        assertTrue(qaCoordinator.launch(store.load(ubuntu.id()))
                instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched);
        awaitCondition(() -> isStopped(store, ubuntu.id()) && !registry.isReserved(ubuntu.rootVolume()),
                5_000, "disabled-refresh boot did not stop cleanly");
        assertEquals(2, refreshAttempts.get());
        assertEquals(2, bootSpecs.size());

        assertTrue(qaCoordinator.launch(store.load(ubuntu.id()))
                instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched);
        awaitCondition(() -> isStopped(store, ubuntu.id()) && !registry.isReserved(ubuntu.rootVolume()),
                5_000, "cached-receipt boot did not stop cleanly");
        assertEquals("DISABLED receipt must prevent redundant helper VM spawns", 2, refreshAttempts.get());
        assertEquals(3, bootSpecs.size());
    }

    @Test
    public void shellRefreshUnconfirmedStopRetainsReservationAndCleansUnusedBootCreds()
            throws Exception {
        File root = tmp.newFolder("uml-shell-refresh-unconfirmed");
        File nativeDir = new File(root, "native");
        File filesDir = new File(root, "files");
        assertTrue(nativeDir.mkdirs());
        assertTrue(filesDir.mkdirs());
        Map<String, String> expectedFullPins = writeFullAndFastBinaries(nativeDir.toPath());
        Map<String, String> manifestDigests = new LinkedHashMap<>(expectedFullPins);

        Path storeDir = filesDir.toPath().resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, FIXED_CLOCK);
        IsolatedQaExecutionEntry qaEntry = new IsolatedQaExecutionEntry(() -> true, () -> 4096);
        InstanceLifecycle.Instance ubuntu = qaEntry.ensurePersistentUbuntuInstance(
                store, controller, filesDir.toPath().resolve("qa-uml-roots"));
        cleanupInstanceIds.add(ubuntu.id());
        Files.createDirectories(ubuntu.rootVolume().getParent());
        writeMinimalExt4Header(ubuntu.rootVolume(), 1024L * 1024L);

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicInteger mainBootSpawns = new AtomicInteger();
        UmlProcessFactory unkillableRefreshFactory = (spec, cols, rows) -> {
            if (spec.rootMode() == UmlLaunchSpec.RootMode.HOSTFS
                    && Files.isRegularFile(spec.ephemeralRootDir().resolve("guest-assets/shell-refresh/refresh.sh"))) {
                FakeUmlProcessHandle stuck = new FakeUmlProcessHandle(6501L, new CountDownLatch(1), 0);
                stuck.ignoreSignals = true;
                Thread.currentThread().interrupt();
                return stuck;
            }
            mainBootSpawns.incrementAndGet();
            throw new AssertionError("main VM must not spawn after unconfirmed shell refresh stop");
        };
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                unkillableRefreshFactory, registry, stubProvisionToolchain(),
                path -> 8L * 1024L * 1024L * 1024L, FIXED_CLOCK);
        AtomicLong mono = new AtomicLong(1_000_000L);
        UmlInstanceLauncher launcher = new UmlInstanceLauncher(
                nativeDir,
                filesDir,
                unkillableRefreshFactory,
                registry,
                new UmlInstanceBudget(
                        () -> new UmlInstanceBudget.HostMemorySnapshot(65536, 65536, false),
                        () -> 0,
                        UmlInstanceBudget.BudgetPolicy.defaults()),
                new io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry(),
                provisioner,
                (params, distroId) -> {
                    throw new AssertionError("existing ext4 image must not request a seed");
                },
                store.stateMonitor(),
                store,
                FIXED_CLOCK,
                () -> mono.addAndGet(1_000_000L),
                20L,
                20L,
                20L,
                () -> true,
                (profile, distroId, requireRootfsSeed) ->
                        StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                                profile, distroId, 16384, nativeDir, manifestDigests,
                                expectedFullPins, false, requireRootfsSeed, true));

        // unkillableRefreshFactory interrupts right after spawning the helper VM so runStagedGuest hits UNCONFIRMED.
        Path runtimeDir = filesDir.toPath().resolve("uml-runtime").resolve(ubuntu.id());
        try {
            launcher.launch(new InstanceStrategyLauncher.LaunchParameters(
                    ubuntu.id(),
                    ubuntu.bridgeToken(),
                    "ubuntu-24.04.5-uml-arm64-rootfs.tar.gz",
                    ubuntu.rootVolume().toString(),
                    runtimeDir.toString(),
                    filesDir.toPath().resolve("distro-inputs").toString(),
                    null,
                    ubuntu.hardwareConfig(),
                    null, null, null,
                    ubuntu.hostname(),
                    ubuntu.defaultUser(),
                    false,
                    null,
                    ubuntu.kernelProfile()));
            fail("expected unconfirmed shell refresh stop to abort launch");
        } catch (UmlInstanceRootfsProvisioner.ProvisionException expected) {
            assertEquals(UmlInstanceRootfsProvisioner.REASON_GUEST_STOP_UNCONFIRMED, expected.reason());
        } finally {
            Thread.interrupted();
        }
        assertEquals(0, mainBootSpawns.get());
        assertTrue("root reservation must stay held while helper VM stop is unconfirmed",
                registry.isReserved(ubuntu.rootVolume()));
        assertEquals(
                RuntimeProcessSupervisor.StopResult.UNCONFIRMED,
                UmlInstanceLauncher.takeLastCleanupResult(ubuntu.id()));
        if (Files.isDirectory(runtimeDir)) {
            try (var entries = Files.list(runtimeDir)) {
                assertTrue("unused boot-creds dir must be cleaned on unconfirmed refresh stop",
                        entries.noneMatch(p -> p.getFileName().toString().startsWith("boot-creds-")));
            }
        }
    }

    private static InstanceLaunchCoordinator.FactsSource unarmedFacts() {
        return () -> () -> AcceleratorFacts.builder()
                .avfPresent(false)
                .nonProtectedSupported(false)
                .acceleratorImagePresent(false)
                .vsockSupported(false)
                .compilerTriple("")
                .thermalState(ThermalState.NOMINAL)
                .batteryState(BatteryState.OK)
                .build();
    }
}
