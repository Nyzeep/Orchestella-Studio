package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.SharedPreferences;
import android.os.Build;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import io.github.nyzeep.orchestella.runtime.contract.Protocol;
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle;
import io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig;
import io.github.nyzeep.orchestella.runtime.network.SocketPortForwarder;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.Delayed;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

/**
 * Pure-JVM verification for M2a core server components:
 * {@link ServerLeaseRegistry}, {@link OrchestellaForegroundService.PowerCoordinator},
 * {@link NetworkLimitPolicy}, {@link BootAutoStartCoordinator},
 * {@link InstanceCrashWatchdog}, and {@link SocketPortForwarder} UDP/NAT limits.
 */
public final class ServerBaseComponentsTest {

    @Test
    public void leaseRegistryTracksTypesNetworkServingSummaryAndListeners() {
        ServerLeaseRegistry registry = new ServerLeaseRegistry();
        AtomicInteger listenerCalls = new AtomicInteger();
        Runnable listener = listenerCalls::incrementAndGet;
        registry.addListener(listener);

        assertFalse(registry.hasAnyActiveLease());
        assertFalse(registry.hasNetworkServingLease());
        assertEquals(0, registry.activeLeaseCount());

        registry.registerVmInstance("inst-1", "gen-a", BatteryPolicy.BALANCED);
        assertTrue(registry.hasAnyActiveLease());
        assertFalse(registry.hasNetworkServingLease());
        assertEquals(1, registry.activeLeaseCount());

        registry.registerLanSsh("inst-1", 2);
        assertTrue(registry.hasNetworkServingLease());
        assertEquals(2, registry.activeLeaseCount());
        assertTrue(registry.activeLeaseSummary().contains("VM"));
        assertTrue(registry.activeLeaseSummary().contains("SSH"));

        Object owner = new Object();
        registry.registerLanForwarding("rule-lan-8080", "inst-1", owner);
        assertEquals(3, registry.activeLeaseCount());

        // Stale generation unregister must be ignored.
        registry.unregisterVmInstance("inst-1", "stale-gen");
        registry.unregisterVmInstance("inst-1", null);
        assertEquals(3, registry.activeLeaseCount());

        registry.unregisterLanForwarding("rule-lan-8080", "inst-1", owner);
        assertEquals(2, registry.activeLeaseCount());

        registry.unregisterVmInstance("inst-1", "gen-a");
        assertEquals(1, registry.activeLeaseCount());
        assertTrue(registry.hasNetworkServingLease());

        registry.unregisterLanSsh("inst-1");
        assertFalse(registry.hasAnyActiveLease());
        assertFalse(registry.hasNetworkServingLease());
        assertEquals(0, registry.activeLeaseCount());
        assertTrue(listenerCalls.get() >= 5);

        registry.removeListener(listener);
    }

    @Test
    public void forwardingLeaseSurvivesOtherInstancesAndLateRevocationFromReplacedGrant() {
        var registry = new ServerLeaseRegistry();
        var old = new Object();
        var current = new Object();
        registry.registerLanForwarding("web", "one", old);
        registry.registerLanForwarding("web", "two", current);
        registry.registerLanForwarding("web", "one", current);
        registry.unregisterLanForwarding("web", "one", old);
        assertEquals(2, registry.lanForwardingLeaseCount());
        registry.unregisterLanForwarding("web", "two", current);
        assertTrue(registry.hasNetworkServingLease());
        registry.unregisterLanForwarding("web", "one", current);
        assertFalse(registry.hasAnyActiveLease());
    }

    @Test
    public void powerCoordinatorSchedules15MinRenewalRenewsBelow1HourAndDropsLocksAtZeroLeases() {
        ServerLeaseRegistry registry = new ServerLeaseRegistry();
        AtomicLong clockMs = new AtomicLong(1_000_000L);
        RecordingWakeLock wakeLock = new RecordingWakeLock();
        RecordingWifiLock wifiLock = new RecordingWifiLock();
        RecordingScheduler scheduler = new RecordingScheduler();

        OrchestellaForegroundService.PowerCoordinator coordinator =
                new OrchestellaForegroundService.PowerCoordinator(
                        registry,
                        clockMs::get,
                        wakeLock,
                        wifiLock,
                        scheduler,
                        false,
                        () -> false,
                        registry::effectiveBatteryPolicy,
                        Build.VERSION_CODES.UPSIDE_DOWN_CAKE);

        coordinator.start();
        assertEquals(1, scheduler.fixedDelayTasks.size());
        assertEquals(
                WakeLockPolicy.WAKE_LOCK_CHECK_INTERVAL_MS,
                scheduler.fixedDelayTasks.get(0).delayMs);
        assertFalse(coordinator.isWakeLockHeld());
        assertFalse(coordinator.isWifiLockHeld());

        // Register VM lease -> WakeLock acquired, WifiLock not held yet.
        registry.registerVmInstance("inst-1", "gen-1", BatteryPolicy.BALANCED);
        assertTrue(coordinator.isWakeLockHeld());
        assertFalse(coordinator.isWifiLockHeld());
        assertEquals(1, wakeLock.acquireCount);
        assertEquals(WakeLockPolicy.WAKE_LOCK_TIMEOUT_MS, wakeLock.lastTimeoutMs);

        // +30 minutes (remaining = 90m >= 60m threshold) -> no renewal yet.
        clockMs.addAndGet(30L * 60_000L);
        scheduler.fixedDelayTasks.get(0).command.run();
        assertEquals(1, wakeLock.acquireCount);

        // +65 minutes more (total 95m elapsed; remaining = 25m < 60m threshold) -> renewed.
        clockMs.addAndGet(65L * 60_000L);
        scheduler.fixedDelayTasks.get(0).command.run();
        assertEquals(2, wakeLock.acquireCount);

        // Network serving lease -> WifiLock acquired with Q+ low-latency mode.
        registry.registerLanSsh("inst-1", 1);
        assertTrue(coordinator.isWifiLockHeld());
        assertEquals(
                WakeLockPolicy.chooseWifiLockMode(Build.VERSION_CODES.UPSIDE_DOWN_CAKE, true),
                wifiLock.lastMode);

        // Above critical threshold (10%) keeps locks while network-serving lease is active;
        // critically low battery (< 10%) while unplugged under BALANCED drops both locks.
        coordinator.updateBatteryState(10, false, false);
        assertTrue(coordinator.isWakeLockHeld());
        assertTrue(coordinator.isWifiLockHeld());

        coordinator.updateBatteryState(8, false, false);
        assertFalse(coordinator.isWakeLockHeld());
        assertFalse(coordinator.isWifiLockHeld());

        // Power-save mode change must preserve the previously known 8% battery level
        // rather than overwriting it with 100%.
        coordinator.updatePowerSaveMode(true);
        assertFalse(coordinator.isWakeLockHeld());
        assertFalse(coordinator.isWifiLockHeld());

        // Plugged in restores both locks.
        coordinator.updateBatteryState(10, true, false);
        assertTrue(coordinator.isWakeLockHeld());
        assertTrue(coordinator.isWifiLockHeld());

        // 0 active leases immediately releases WakeLock and WifiLock.
        registry.unregisterLanSsh("inst-1");
        registry.unregisterVmInstance("inst-1", "gen-1");
        assertFalse(coordinator.isWakeLockHeld());
        assertFalse(coordinator.isWifiLockHeld());

        // Power-save mode suspends WakeLock for unplugged BALANCED VM-only lease,
        // restores when power-save turns off, and still holds locks during active LAN serving.
        coordinator.updateBatteryState(50, false, false);
        registry.registerVmInstance("inst-ps", "gen-ps", BatteryPolicy.BALANCED);
        assertTrue(coordinator.isWakeLockHeld());
        coordinator.updatePowerSaveMode(true);
        assertFalse(coordinator.isWakeLockHeld());
        registry.registerLanSsh("inst-ps", 1);
        assertTrue(coordinator.isWakeLockHeld());
        assertTrue(coordinator.isWifiLockHeld());
        registry.unregisterLanSsh("inst-ps");
        assertFalse(coordinator.isWakeLockHeld());
        coordinator.updatePowerSaveMode(false);
        assertTrue(coordinator.isWakeLockHeld());
        registry.unregisterVmInstance("inst-ps", "gen-ps");
        assertFalse(coordinator.isWakeLockHeld());

        coordinator.stop();
        assertTrue(scheduler.fixedDelayTasks.get(0).cancelled);
    }

    @Test
    public void networkLimitPolicyClampsAndPersistsViaSettingsManager() {
        NetworkLimitPolicy defaults = NetworkLimitPolicy.defaults();
        assertEquals(32, defaults.umlMaxConnections());
        assertEquals(300_000, defaults.umlTcpIdleTimeoutMs());
        assertEquals(8, defaults.lanSshMaxClients());
        assertEquals(600_000, defaults.lanSshIdleTimeoutMs());

        try {
            NetworkLimitPolicy.of(11, 300_000, 8, 600_000);
            fail("Expected out-of-range umlMaxConnections to reject");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("umlMaxConnections"));
        }

        NetworkLimitPolicy clamped = NetworkLimitPolicy.clamped(500, 5_000, 0, 9_999_999);
        assertEquals(NetworkLimitPolicy.MAX_UML_MAX_CONNECTIONS, clamped.umlMaxConnections());
        assertEquals(NetworkLimitPolicy.MIN_UML_TCP_IDLE_TIMEOUT_MS, clamped.umlTcpIdleTimeoutMs());
        assertEquals(NetworkLimitPolicy.MIN_LAN_SSH_MAX_CLIENTS, clamped.lanSshMaxClients());
        assertEquals(NetworkLimitPolicy.MAX_LAN_SSH_IDLE_TIMEOUT_MS, clamped.lanSshIdleTimeoutMs());

        SettingsManager settings = new SettingsManager(new InMemorySharedPreferences());
        assertEquals(defaults, settings.getNetworkLimitPolicy());

        NetworkLimitPolicy custom = NetworkLimitPolicy.of(64, 480_000, 12, 900_000);
        settings.setNetworkLimitPolicy(custom);
        assertEquals(custom, settings.getNetworkLimitPolicy());
    }

    @Test
    public void bootAutoStartCoordinatorHandlesDisabledEmptyAndSequentialStaggeredLaunches()
            throws Exception {
        Path instancesDir = Files.createTempDirectory("boot-autostart-test");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(instancesDir);
        Clock clock = Clock.fixed(Instant.ofEpochMilli(1_790_000_000_000L), ZoneOffset.UTC);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, clock);

        InstanceLifecycle.Instance first = controller.create(
                new InstanceLifecycle.DistroReference("alpine", "3.24.1"),
                instancesDir.resolve("root-1"),
                new VmHardwareConfig(2, 1024, 4_294_967_296L, false, "", false),
                new InstanceUserConfig("user", "pass-1234", true, "host-1"));
        InstanceLifecycle.Instance second = controller.create(
                new InstanceLifecycle.DistroReference("alpine", "3.24.1"),
                instancesDir.resolve("root-2"),
                new VmHardwareConfig(2, 1024, 4_294_967_296L, false, "", false),
                new InstanceUserConfig("user", "pass-1234", true, "host-2"));
        InstanceLifecycle.Instance thirdDisabled = controller.create(
                new InstanceLifecycle.DistroReference("alpine", "3.24.1"),
                instancesDir.resolve("root-3"),
                new VmHardwareConfig(2, 1024, 4_294_967_296L, false, "", false),
                new InstanceUserConfig("user", "pass-1234", true, "host-3"));

        AtomicInteger reconcileCalls = new AtomicInteger();
        List<String> launchOrder = new ArrayList<>();
        List<Long> sleepDurations = new ArrayList<>();
        ServerLeaseRegistry leases = new ServerLeaseRegistry();

        // 1. Disabled globally -> immediate DISABLED, no orphan reconcile, no launches.
        BootAutoStartCoordinator disabledCoord = new BootAutoStartCoordinator(
                store,
                () -> false,
                reconcileCalls::incrementAndGet,
                inst -> {
                    launchOrder.add(inst.id());
                    return true;
                },
                leases,
                BatteryPolicy.BALANCED,
                BootAutoStartCoordinator.DEFAULT_STAGGER_MS,
                sleepDurations::add);
        BootAutoStartCoordinator.Outcome disabledOutcome = disabledCoord.run();
        assertEquals(BootAutoStartCoordinator.Status.DISABLED, disabledOutcome.status());
        assertEquals(0, reconcileCalls.get());
        assertTrue(launchOrder.isEmpty());

        // 2. Enabled globally but 0 instances opted in -> NONE_CONFIGURED.
        BootAutoStartCoordinator emptyCoord = new BootAutoStartCoordinator(
                store,
                () -> true,
                reconcileCalls::incrementAndGet,
                inst -> {
                    launchOrder.add(inst.id());
                    return true;
                },
                leases,
                BatteryPolicy.BALANCED,
                BootAutoStartCoordinator.DEFAULT_STAGGER_MS,
                sleepDurations::add);
        BootAutoStartCoordinator.Outcome emptyOutcome = emptyCoord.run();
        assertEquals(BootAutoStartCoordinator.Status.NONE_CONFIGURED, emptyOutcome.status());
        assertEquals(1, reconcileCalls.get());
        assertTrue(BootAutoStartCoordinator.lastStatusMessage().contains("no auto-start"));

        // 3. Opt in two instances (leave thirdDisabled as false).
        controller.setBootAutoStart(first.id(), true);
        controller.setBootAutoStart(second.id(), true);
        assertFalse(store.load(thirdDisabled.id()).bootAutoStart());

        BootAutoStartCoordinator.Outcome launchedOutcome = emptyCoord.run();
        assertEquals(BootAutoStartCoordinator.Status.LAUNCHED, launchedOutcome.status());
        assertEquals(2, launchedOutcome.eligibleCount());
        assertEquals(2, launchedOutcome.launchedCount());
        assertEquals(0, launchedOutcome.failedCount());
        assertEquals(2, launchOrder.size());
        assertTrue(launchOrder.contains(first.id()));
        assertTrue(launchOrder.contains(second.id()));
        assertFalse(launchOrder.contains(thirdDisabled.id()));
        assertEquals(List.of(BootAutoStartCoordinator.DEFAULT_STAGGER_MS), sleepDurations);
        // Without a registered ExecutionSession + non-null generation, no zombie VmLease is leaked.
        assertEquals(0, leases.activeLeaseCount());

        // 4. All eligible instances failing must report Status.FAILED (never NONE_CONFIGURED).
        BootAutoStartCoordinator allFailCoord = new BootAutoStartCoordinator(
                store,
                () -> true,
                reconcileCalls::incrementAndGet,
                inst -> false,
                leases,
                BatteryPolicy.BALANCED,
                0L,
                sleepDurations::add);
        BootAutoStartCoordinator.Outcome allFailOutcome = allFailCoord.run();
        assertEquals(BootAutoStartCoordinator.Status.FAILED, allFailOutcome.status());
        assertEquals(2, allFailOutcome.eligibleCount());
        assertEquals(0, allFailOutcome.launchedCount());
        assertEquals(2, allFailOutcome.failedCount());

        // 5. Partial failure reports Status.PARTIAL_FAILURE.
        AtomicInteger startAttempt = new AtomicInteger();
        BootAutoStartCoordinator partialCoord = new BootAutoStartCoordinator(
                store,
                () -> true,
                reconcileCalls::incrementAndGet,
                inst -> startAttempt.incrementAndGet() == 1,
                leases,
                BatteryPolicy.BALANCED,
                0L,
                sleepDurations::add);
        BootAutoStartCoordinator.Outcome partialOutcome = partialCoord.run();
        assertEquals(BootAutoStartCoordinator.Status.PARTIAL_FAILURE, partialOutcome.status());
        assertEquals(1, partialOutcome.launchedCount());
        assertEquals(1, partialOutcome.failedCount());

        // 6. Store list() IOException must report Status.FAILED (never NONE_CONFIGURED).
        InstanceLifecycle.Store failingStore = new InstanceLifecycle.Store() {
            @Override public void save(InstanceLifecycle.Instance instance) throws IOException {
                throw new IOException("disk error");
            }
            @Override public InstanceLifecycle.Instance load(String id) throws IOException {
                throw new IOException("disk error");
            }
            @Override public List<InstanceLifecycle.Instance> list() throws IOException {
                throw new IOException("metadata scan failed");
            }
            @Override public void delete(String id) throws IOException {
                throw new IOException("disk error");
            }
        };
        BootAutoStartCoordinator scanFailCoord = new BootAutoStartCoordinator(
                failingStore,
                () -> true,
                reconcileCalls::incrementAndGet,
                inst -> true,
                leases,
                BatteryPolicy.BALANCED,
                0L,
                sleepDurations::add);
        BootAutoStartCoordinator.Outcome scanFailOutcome = scanFailCoord.run();
        assertEquals(BootAutoStartCoordinator.Status.FAILED, scanFailOutcome.status());
        assertEquals(0, scanFailOutcome.eligibleCount());
    }

    @Test
    public void powerCoordinatorDistinguishesBackgroundVmFromInteractiveUiUnderBalancedPolicy() {
        ServerLeaseRegistry registry = new ServerLeaseRegistry();
        AtomicLong clockMs = new AtomicLong(1_000_000L);
        RecordingWakeLock wakeLock = new RecordingWakeLock();
        RecordingWifiLock wifiLock = new RecordingWifiLock();
        RecordingScheduler scheduler = new RecordingScheduler();

        OrchestellaForegroundService.PowerCoordinator coordinator =
                new OrchestellaForegroundService.PowerCoordinator(
                        registry,
                        clockMs::get,
                        wakeLock,
                        wifiLock,
                        scheduler,
                        false,
                        registry::isInteractiveUiActive,
                        registry::effectiveBatteryPolicy,
                        Build.VERSION_CODES.UPSIDE_DOWN_CAKE);
        coordinator.start();

        // Background VM running under BALANCED (no interactive UI, no LAN serving).
        registry.registerVmInstance("bg-vm", "gen-bg", BatteryPolicy.BALANCED);
        coordinator.updateBatteryState(50, false, false);
        assertTrue(coordinator.isWakeLockHeld());
        assertFalse(coordinator.isWifiLockHeld());

        // Power-save mode drops WakeLock for background VM.
        coordinator.updatePowerSaveMode(true);
        assertFalse("background VM must drop WakeLock under BALANCED + powerSaveMode",
                coordinator.isWakeLockHeld());

        // Foreground TerminalActivity enters interactive UI -> automatically ticks & reacquires WakeLock.
        registry.enterInteractiveUi("terminal:1");
        assertTrue(registry.isInteractiveUiActive());
        assertTrue(coordinator.isWakeLockHeld());

        // Switching Terminal -> Desktop overlaps onStart/onStop without dropping interactive state.
        registry.enterInteractiveUi("desktop:2");
        registry.exitInteractiveUi("terminal:1");
        assertTrue(registry.isInteractiveUiActive());
        assertTrue(coordinator.isWakeLockHeld());

        // Leaving DesktopActivity returns to background -> drops WakeLock under powerSaveMode.
        registry.exitInteractiveUi("desktop:2");
        assertFalse(registry.isInteractiveUiActive());
        assertFalse(coordinator.isWakeLockHeld());

        // Below 15% battery unplugged (powerSaveMode=false) drops WakeLock for background VM,
        // while interactive UI (above 10% critical), LAN serving, charging, or PERFORMANCE keep it.
        coordinator.updateBatteryState(14, false, false);
        assertFalse("background VM must drop WakeLock at <15% under BALANCED",
                coordinator.isWakeLockHeld());

        registry.enterInteractiveUi("terminal:3");
        assertTrue(coordinator.isWakeLockHeld());
        coordinator.updateBatteryState(8, false, false);
        assertFalse("even interactive UI drops WakeLock below 10% critical unplugged",
                coordinator.isWakeLockHeld());
        coordinator.updateBatteryState(8, true, false);
        assertTrue("charging restores WakeLock", coordinator.isWakeLockHeld());
        registry.exitInteractiveUi("terminal:3");

        // LAN serving lease holds WakeLock + WifiLock at 14% unplugged + powerSaveMode.
        coordinator.updateBatteryState(14, false, true);
        assertFalse(coordinator.isWakeLockHeld());
        registry.registerLanSsh("bg-vm", 1);
        assertTrue(coordinator.isWakeLockHeld());
        assertTrue(coordinator.isWifiLockHeld());
        registry.unregisterLanSsh("bg-vm");
        assertFalse(coordinator.isWakeLockHeld());
        assertFalse(coordinator.isWifiLockHeld());

        // PERFORMANCE policy holds WakeLock even unplugged at 8% + powerSaveMode in background.
        coordinator.updateBatteryState(8, false, true);
        registry.registerVmInstance("bg-vm", "gen-bg", BatteryPolicy.PERFORMANCE);
        assertTrue(coordinator.isWakeLockHeld());

        // ForegroundSessionBinding.effectiveBatteryPolicy() prioritizes PERFORMANCE over BALANCED
        // even when a BALANCED lease was inserted first.
        ForegroundSessionBinding binding = new ForegroundSessionBinding();
        binding.start("vm-balanced", "g1", "Debian", "UML", BatteryPolicy.BALANCED);
        assertEquals(BatteryPolicy.BALANCED, binding.effectiveBatteryPolicy());
        binding.start("vm-perf", "g2", "Ubuntu", "UML", BatteryPolicy.PERFORMANCE);
        assertEquals(BatteryPolicy.PERFORMANCE, binding.effectiveBatteryPolicy());
        binding.stopLease("vm-perf", "g2");
        assertEquals(BatteryPolicy.BALANCED, binding.effectiveBatteryPolicy());

        coordinator.stop();
    }

    @Test
    public void concurrentInteractiveUiEnterExitNeverDropsFinalWakeLockNotification() throws Exception {
        ServerLeaseRegistry registry = new ServerLeaseRegistry();
        AtomicLong clockMs = new AtomicLong(1_000_000L);
        RecordingWakeLock wakeLock = new RecordingWakeLock();
        RecordingWifiLock wifiLock = new RecordingWifiLock();
        RecordingScheduler scheduler = new RecordingScheduler();

        OrchestellaForegroundService.PowerCoordinator coordinator =
                new OrchestellaForegroundService.PowerCoordinator(
                        registry,
                        clockMs::get,
                        wakeLock,
                        wifiLock,
                        scheduler,
                        false,
                        registry::isInteractiveUiActive,
                        registry::effectiveBatteryPolicy,
                        Build.VERSION_CODES.UPSIDE_DOWN_CAKE);
        coordinator.start();
        registry.registerVmInstance("bg-vm", "gen-1", BatteryPolicy.BALANCED);
        coordinator.updateBatteryState(50, false, true);
        assertFalse(coordinator.isWakeLockHeld());

        for (int iter = 0; iter < 50; iter++) {
            String tokA = "terminal:" + iter;
            String tokB = "desktop:" + iter;
            registry.enterInteractiveUi(tokA);
            assertTrue(coordinator.isWakeLockHeld());
            java.util.concurrent.CountDownLatch startLatch = new java.util.concurrent.CountDownLatch(1);
            Thread tExit = new Thread(() -> {
                try {
                    startLatch.await();
                } catch (InterruptedException ignored) {
                }
                registry.exitInteractiveUi(tokA);
            });
            Thread tEnter = new Thread(() -> {
                try {
                    startLatch.await();
                } catch (InterruptedException ignored) {
                }
                registry.enterInteractiveUi(tokB);
            });
            tExit.start();
            tEnter.start();
            startLatch.countDown();
            tExit.join(2000L);
            tEnter.join(2000L);
            assertTrue("tokB remains active so WakeLock must stay held", registry.isInteractiveUiActive());
            assertTrue("PowerCoordinator must not miss enter transition at iter " + iter,
                    coordinator.isWakeLockHeld());
            registry.exitInteractiveUi(tokB);
            assertFalse(coordinator.isWakeLockHeld());
        }
        coordinator.stop();
    }

    @Test
    public void crashWatchdogAppliesExponentialBackoffExhaustionStabilityResetAndCallbacks() {
        AtomicLong clockMs = new AtomicLong(10_000L);
        RecordingScheduler scheduler = new RecordingScheduler();
        AtomicBoolean nextRestartSucceeds = new AtomicBoolean(false);
        List<String> reappliedInstances = new ArrayList<>();
        List<String> lanSshRecovered = new ArrayList<>();
        List<String> exhaustedIds = new ArrayList<>();

        InstanceCrashWatchdog watchdog = new InstanceCrashWatchdog(
                clockMs::get,
                scheduler,
                InstanceCrashWatchdog.Config.defaults(),
                id -> nextRestartSucceeds.get(),
                reappliedInstances::add,
                (id, status) -> exhaustedIds.add(id));
        watchdog.registerLanSshRecoveryCallback(lanSshRecovered::add);

        // Intentional stops never schedule restarts.
        watchdog.onSessionExited(
                "inst-a", PersistentTerminalSessionPool.StopIntent.GRACEFUL, true, 0, null);
        watchdog.onSessionExited(
                "inst-a", PersistentTerminalSessionPool.StopIntent.FORCE, true, 137, "killed");
        assertEquals(0, scheduler.oneShotTasks.size());
        assertEquals(InstanceCrashWatchdog.State.IDLE.name(), watchdog.status("inst-a", true).state());

        // Unexpected exit with watchdogEnabled=false never restarts.
        watchdog.onSessionExited(
                "inst-a", PersistentTerminalSessionPool.StopIntent.NONE, false, 1, "boom");
        assertEquals(0, scheduler.oneShotTasks.size());

        // 3 consecutive failing crashes -> 2s, 4s, 8s; 4th -> EXHAUSTED.
        watchdog.onSessionExited(
                "inst-a", PersistentTerminalSessionPool.StopIntent.NONE, true, 1, "crash-1");
        assertEquals(1, scheduler.oneShotTasks.size());
        assertEquals(2_000L, scheduler.oneShotTasks.get(0).delayMs);
        assertEquals(InstanceCrashWatchdog.State.BACKOFF_WAIT.name(), watchdog.status("inst-a", true).state());

        clockMs.addAndGet(2_000L);
        scheduler.oneShotTasks.get(0).command.run(); // fails -> schedules attempt 2 (4s)
        assertEquals(2, scheduler.oneShotTasks.size());
        assertEquals(4_000L, scheduler.oneShotTasks.get(1).delayMs);

        clockMs.addAndGet(4_000L);
        scheduler.oneShotTasks.get(1).command.run(); // fails -> schedules attempt 3 (8s)
        assertEquals(3, scheduler.oneShotTasks.size());
        assertEquals(8_000L, scheduler.oneShotTasks.get(2).delayMs);

        clockMs.addAndGet(8_000L);
        scheduler.oneShotTasks.get(2).command.run(); // fails -> 3 attempts exhausted in 10m window
        assertEquals(InstanceCrashWatchdog.State.EXHAUSTED.name(), watchdog.status("inst-a", true).state());
        scheduler.drainImmediateExecutes();
        assertEquals(List.of("inst-a"), exhaustedIds);

        // Verify 32s cap on higher retry ceiling watchdog.
        InstanceCrashWatchdog highCeiling = new InstanceCrashWatchdog(
                clockMs::get,
                scheduler,
                new InstanceCrashWatchdog.Config(2_000L, 2, 32_000L, 10, 600_000L, 30_000L),
                id -> {
                    if (nextRestartSucceeds.get()) {
                        return true;
                    }
                    return false;
                },
                reappliedInstances::add,
                (id, status) -> {});
        highCeiling.registerLanSshRecoveryCallback(lanSshRecovered::add);

        int baseIndex = scheduler.oneShotTasks.size();
        highCeiling.onSessionExited(
                "inst-cap", PersistentTerminalSessionPool.StopIntent.NONE, true, 1, "c0");
        long[] expectedDelays = {2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 32_000L};
        for (int i = 0; i < expectedDelays.length; i++) {
            RecordingScheduler.ScheduledTask task = scheduler.oneShotTasks.get(baseIndex + i);
            assertEquals("Attempt " + i + " delay", expectedDelays[i], task.delayMs);
            clockMs.addAndGet(task.delayMs);
            if (i == expectedDelays.length - 1) {
                nextRestartSucceeds.set(true);
            }
            task.command.run();
        }

        // Successful restart triggered forwarding reapply, LAN SSH callback, and 30s stability check.
        assertEquals(List.of("inst-cap"), reappliedInstances);
        assertEquals(List.of("inst-cap"), lanSshRecovered);
        RecordingScheduler.ScheduledTask stabilityTask =
                scheduler.oneShotTasks.get(scheduler.oneShotTasks.size() - 1);
        assertEquals(30_000L, stabilityTask.delayMs);
        stabilityTask.command.run();
        assertEquals(InstanceCrashWatchdog.State.IDLE.name(), highCeiling.status("inst-cap", true).state());
        assertEquals(0, highCeiling.status("inst-cap", true).attemptCount());

        // Explicit stop racing with an in-flight restart suppresses post-restart callbacks.
        List<String> staleReapplied = new ArrayList<>();
        List<String> staleSsh = new ArrayList<>();
        InstanceCrashWatchdog[] raceRef = new InstanceCrashWatchdog[1];
        raceRef[0] = new InstanceCrashWatchdog(
                clockMs::get,
                scheduler,
                InstanceCrashWatchdog.Config.defaults(),
                id -> {
                    raceRef[0].onExplicitStop(id);
                    return true;
                },
                staleReapplied::add,
                (id, status) -> {});
        raceRef[0].registerLanSshRecoveryCallback(staleSsh::add);
        int raceIdx = scheduler.oneShotTasks.size();
        raceRef[0].onSessionExited(
                "inst-race", PersistentTerminalSessionPool.StopIntent.NONE, true, 1, "boom");
        clockMs.addAndGet(2_000L);
        scheduler.oneShotTasks.get(raceIdx).command.run();
        assertTrue(staleReapplied.isEmpty());
        assertTrue(staleSsh.isEmpty());
        assertEquals(InstanceCrashWatchdog.State.IDLE.name(), raceRef[0].status("inst-race", true).state());
    }

    @Test
    public void crashWatchdogRunsCallbacksWhenLaunchCallsOnRuntimeReadyAndRetriesForwardingReadiness() {
        AtomicLong clockMs = new AtomicLong(50_000L);
        RecordingScheduler scheduler = new RecordingScheduler();
        List<String> sshRecovered = new ArrayList<>();
        AtomicInteger reapplyAttempts = new AtomicInteger();

        // Simulate real Android InstanceLaunchCoordinator.launch(): invokes onRuntimeReady()
        // BEFORE returning true, and forwarding engine takes 2 readiness polls before succeeding.
        InstanceCrashWatchdog[] wdRef = new InstanceCrashWatchdog[1];
        wdRef[0] = InstanceCrashWatchdog.withReadinessReapplier(
                clockMs::get,
                scheduler,
                new InstanceCrashWatchdog.Config(2_000L, 2, 32_000L, 3, 600_000L, 30_000L, 250L, 5),
                id -> {
                    wdRef[0].onRuntimeReady(id);
                    return true;
                },
                id -> reapplyAttempts.incrementAndGet() >= 3,
                (id, status) -> {});
        wdRef[0].registerLanSshRecoveryCallback(sshRecovered::add);

        wdRef[0].onSessionExited(
                "inst-prod", PersistentTerminalSessionPool.StopIntent.NONE, true, 137, "oom");
        assertEquals(1, scheduler.oneShotTasks.size());

        // Execute scheduled restart: restartHandler calls onRuntimeReady(), yet post-restart
        // forwarding reapply AND LanSshRecoveryCallback MUST still execute!
        clockMs.addAndGet(2_000L);
        scheduler.oneShotTasks.get(0).command.run();
        assertEquals("LanSshRecoveryCallback must run despite onRuntimeReady during restart",
                List.of("inst-prod"), sshRecovered);
        assertEquals("Initial forwarding reapply attempt must run", 1, reapplyAttempts.get());

        // Pending readiness retry tasks are scheduled with 250ms delay until tryReapply returns true.
        RecordingScheduler.ScheduledTask retry1 = scheduler.oneShotTasks.stream()
                .filter(t -> t.delayMs == 250L && !t.cancelled)
                .findFirst()
                .orElseThrow(AssertionError::new);
        retry1.command.run();
        assertEquals(2, reapplyAttempts.get());

        List<RecordingScheduler.ScheduledTask> allRetries = scheduler.oneShotTasks.stream()
                .filter(t -> t.delayMs == 250L && !t.cancelled)
                .toList();
        assertEquals(2, allRetries.size());
        allRetries.get(1).command.run();
        assertEquals(3, reapplyAttempts.get());

        // No further retry scheduled once tryReapply returned true.
        long remainingRetries = scheduler.oneShotTasks.stream()
                .filter(t -> t.delayMs == 250L && !t.cancelled)
                .count();
        assertEquals(2L, remainingRetries);

        // Latest stability hold timer (30s) still resets watchdog back to IDLE / 0 attempts.
        RecordingScheduler.ScheduledTask latestStability = scheduler.oneShotTasks.stream()
                .filter(t -> t.delayMs == 30_000L && !t.cancelled)
                .reduce((first, second) -> second)
                .orElseThrow(AssertionError::new);
        latestStability.command.run();
        assertEquals(InstanceCrashWatchdog.State.IDLE.name(), wdRef[0].status("inst-prod", true).state());
        assertEquals(0, wdRef[0].status("inst-prod", true).attemptCount());

        // Explicit stop cancels pending forwarding readiness retries cleanly.
        AtomicInteger cancelledAttempts = new AtomicInteger();
        InstanceCrashWatchdog[] cancelRef = new InstanceCrashWatchdog[1];
        cancelRef[0] = InstanceCrashWatchdog.withReadinessReapplier(
                clockMs::get,
                scheduler,
                new InstanceCrashWatchdog.Config(2_000L, 2, 32_000L, 3, 600_000L, 30_000L, 250L, 5),
                id -> true,
                id -> {
                    cancelledAttempts.incrementAndGet();
                    return false;
                },
                (id, status) -> {});
        int idxStart = scheduler.oneShotTasks.size();
        cancelRef[0].onSessionExited(
                "inst-cancel", PersistentTerminalSessionPool.StopIntent.NONE, true, 1, "boom");
        clockMs.addAndGet(2_000L);
        scheduler.oneShotTasks.get(idxStart).command.run();
        assertEquals(1, cancelledAttempts.get());
        RecordingScheduler.ScheduledTask pendingRetry = scheduler.oneShotTasks.get(idxStart + 1);
        assertEquals(250L, pendingRetry.delayMs);
        cancelRef[0].onExplicitStop("inst-cancel");
        assertTrue(pendingRetry.cancelled);
        pendingRetry.command.run();
        assertEquals(1, cancelledAttempts.get());
    }

    @Test
    public void socketPortForwarderEnforcesUdpNatCapIdleExpiryAndTcpUdpCoexistence()
            throws Exception {
        int probePort;
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            probePort = ss.getLocalPort();
        }

        ServerSocket guestEchoServer = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        Thread tcpEchoThread = new Thread(() -> {
            while (!guestEchoServer.isClosed()) {
                try (Socket s = guestEchoServer.accept()) {
                    byte[] buf = new byte[256];
                    int n = s.getInputStream().read(buf);
                    if (n > 0) {
                        s.getOutputStream().write(buf, 0, n);
                        s.getOutputStream().flush();
                    }
                } catch (IOException ignored) {
                }
            }
        }, "test-tcp-echo-server");
        tcpEchoThread.setDaemon(true);
        tcpEchoThread.start();

        SocketPortForwarder.GuestConnector tcpConnector =
                rule -> new Socket("127.0.0.1", guestEchoServer.getLocalPort());

        SocketPortForwarder.UdpGuestConnector udpConnector = rule -> new SocketPortForwarder.UdpRelaySession() {
            private final LinkedBlockingQueue<byte[]> replies = new LinkedBlockingQueue<>();
            private final AtomicBoolean closed = new AtomicBoolean(false);
            private final byte[] eofSentinel = new byte[0];

            @Override
            public void sendDatagram(byte[] data, int offset, int length) throws IOException {
                if (closed.get()) {
                    throw new IOException("closed");
                }
                replies.offer(Arrays.copyOfRange(data, offset, offset + length));
            }

            @Override
            public byte[] receiveDatagram() throws IOException {
                try {
                    byte[] next = replies.take();
                    return next == eofSentinel ? null : next;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }

            @Override
            public void close() {
                if (closed.compareAndSet(false, true)) {
                    replies.offer(eofSentinel);
                }
            }
        };

        // Short 250ms UDP idle timeout so we can deterministically verify both NAT cap and idle expiry.
        SocketPortForwarder forwarder = new SocketPortForwarder(
                tcpConnector,
                udpConnector,
                32,
                300_000,
                250L,
                null);

        PortForwardingRule tcpRule = PortForwardingRule.defaultRule(
                "tcp-coexist", Protocol.TCP, probePort, 2222);
        PortForwardingRule udpRule = PortForwardingRule.defaultRule(
                "udp-coexist", Protocol.UDP, probePort, 2222);

        try {
            forwarder.addRule(tcpRule);
            forwarder.addRule(udpRule);
            assertTrue(forwarder.isApplied(tcpRule));
            assertTrue(forwarder.isApplied(udpRule));

            // Verify TCP works on probePort.
            try (Socket client = new Socket("127.0.0.1", probePort)) {
                client.setSoTimeout(2_000);
                client.getOutputStream().write("hello-tcp".getBytes(StandardCharsets.UTF_8));
                client.getOutputStream().flush();
                byte[] echo = new byte[9];
                new DataInputStream(client.getInputStream()).readFully(echo);
                assertEquals("hello-tcp", new String(echo, StandardCharsets.UTF_8));
            }

            // Send packets from 66 distinct UDP client sockets -> capped at MAX_UDP_SESSIONS_PER_RULE (64).
            InetAddress lo = InetAddress.getByName("127.0.0.1");
            List<DatagramSocket> sockets = new ArrayList<>();
            try {
                for (int i = 0; i < SocketPortForwarder.MAX_UDP_SESSIONS_PER_RULE + 2; i++) {
                    DatagramSocket ds = new DatagramSocket(0, lo);
                    ds.setSoTimeout(2_000);
                    sockets.add(ds);
                    byte[] payload = ("pkt-" + i).getBytes(StandardCharsets.UTF_8);
                    ds.send(new DatagramPacket(payload, payload.length, lo, probePort));
                }
                byte[] recvBuf = new byte[64];
                DatagramPacket recv = new DatagramPacket(recvBuf, recvBuf.length);
                sockets.get(0).receive(recv);
                assertEquals("pkt-0", new String(recv.getData(), 0, recv.getLength(), StandardCharsets.UTF_8));
                assertTrue(
                        "NAT sessions must remain capped at <= 64",
                        forwarder.activeUdpSessionCount("udp-coexist")
                                <= SocketPortForwarder.MAX_UDP_SESSIONS_PER_RULE);
                assertTrue(forwarder.activeUdpSessionCount("udp-coexist") > 0);
            } finally {
                for (DatagramSocket ds : sockets) {
                    ds.close();
                }
            }

            // Wait past 250ms idle timeout (+ sweep margin) -> idle sessions reaped to 0.
            long deadline = System.currentTimeMillis() + 5_000L;
            while (forwarder.activeUdpSessionCount("udp-coexist") > 0
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(50L);
            }
            assertEquals(0, forwarder.activeUdpSessionCount("udp-coexist"));
        } finally {
            forwarder.close();
            guestEchoServer.close();
        }
    }

    @Test
    public void watchdogHoldsRecoveryLeaseAcrossBackoffAndReleasesOnReadyExhaustOrStop() {
        ServerLeaseRegistry registry = new ServerLeaseRegistry();
        AtomicLong clockMs = new AtomicLong(1_000L);
        RecordingScheduler scheduler = new RecordingScheduler();
        AtomicBoolean nextSucceeds = new AtomicBoolean(false);
        RecordingWakeLock wakeLock = new RecordingWakeLock();
        RecordingWifiLock wifiLock = new RecordingWifiLock();
        OrchestellaForegroundService.PowerCoordinator power =
                new OrchestellaForegroundService.PowerCoordinator(
                        registry,
                        clockMs::get,
                        wakeLock,
                        wifiLock,
                        scheduler,
                        false,
                        () -> false,
                        registry::effectiveBatteryPolicy,
                        Build.VERSION_CODES.UPSIDE_DOWN_CAKE);
        power.start();

        InstanceCrashWatchdog[] wdRef = new InstanceCrashWatchdog[1];
        wdRef[0] = InstanceCrashWatchdog.withReadinessReapplier(
                clockMs::get,
                scheduler,
                new InstanceCrashWatchdog.Config(2_000L, 2, 32_000L, 2, 600_000L, 30_000L),
                id -> {
                    if (nextSucceeds.get()) {
                        registry.registerVmInstance(id, "gen-2", BatteryPolicy.BALANCED);
                        wdRef[0].onRuntimeReady(id);
                        return true;
                    }
                    return false;
                },
                id -> true,
                (id, status) -> {},
                registry);

        // Simulate VM running then crashing: watchdog arms recovery lease BEFORE VM lease is released.
        registry.registerVmInstance("inst-rec", "gen-1", BatteryPolicy.BALANCED);
        assertTrue(power.isWakeLockHeld());
        wdRef[0].onSessionExited(
                "inst-rec", PersistentTerminalSessionPool.StopIntent.NONE, true, 137, "oom");
        assertTrue(registry.hasWatchdogRecoveryLease());
        assertEquals(1, registry.watchdogRecoveryLeaseCount());
        assertTrue(registry.activeLeaseSummary().contains("恢复中"));

        // Dropping the crashed VM lease must NOT drop hasAnyActiveLease or WakeLock during backoff!
        registry.unregisterVmInstance("inst-rec", "gen-1");
        assertTrue(registry.hasAnyActiveLease());
        assertTrue("WakeLock must remain held across crash-watchdog backoff", power.isWakeLockHeld());

        // Attempt 1 fails -> backoff continues, recovery lease still held.
        clockMs.addAndGet(2_000L);
        scheduler.oneShotTasks.get(0).command.run();
        assertTrue(registry.hasWatchdogRecoveryLease());
        assertTrue(power.isWakeLockHeld());

        // Attempt 2 succeeds -> new VM lease registered, onRuntimeReady releases recovery lease.
        nextSucceeds.set(true);
        clockMs.addAndGet(4_000L);
        scheduler.oneShotTasks.get(1).command.run();
        assertFalse(registry.hasWatchdogRecoveryLease());
        assertEquals(1, registry.vmLeaseCount());
        assertTrue(power.isWakeLockHeld());

        // Exhaustion releases recovery lease and drops WakeLock cleanly when no VM lease remains.
        nextSucceeds.set(false);
        wdRef[0].reset("inst-rec");
        registry.unregisterVmInstance("inst-rec", "gen-2");
        assertFalse(power.isWakeLockHeld());

        wdRef[0].onSessionExited(
                "inst-exh", PersistentTerminalSessionPool.StopIntent.NONE, true, 1, "boom");
        assertTrue(registry.hasWatchdogRecoveryLease());
        assertTrue(power.isWakeLockHeld());
        int startIdx = scheduler.oneShotTasks.size() - 1;
        clockMs.addAndGet(2_000L);
        scheduler.oneShotTasks.get(startIdx).command.run();
        clockMs.addAndGet(4_000L);
        scheduler.oneShotTasks.get(startIdx + 1).command.run();
        assertEquals(InstanceCrashWatchdog.State.EXHAUSTED.name(), wdRef[0].status("inst-exh", true).state());
        assertFalse(registry.hasWatchdogRecoveryLease());
        assertFalse(registry.hasAnyActiveLease());
        assertFalse(power.isWakeLockHeld());

        // Explicit disable during BACKOFF_WAIT also releases recovery lease immediately.
        wdRef[0].onSessionExited(
                "inst-dis", PersistentTerminalSessionPool.StopIntent.NONE, true, 1, "boom");
        assertTrue(registry.hasWatchdogRecoveryLease());
        wdRef[0].setEnabled("inst-dis", false);
        assertFalse(registry.hasWatchdogRecoveryLease());
        assertFalse(registry.hasAnyActiveLease());

        power.stop();
    }

    @Test
    public void bootAutoStartCoordinatorSkipsNullGenerationAndRegistersValidSessionLease() throws Exception {
        Path instancesDir = Files.createTempDirectory("boot-autostart-gen-test");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(instancesDir);
        Clock clock = Clock.fixed(Instant.ofEpochMilli(1_790_000_000_000L), ZoneOffset.UTC);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, clock);

        InstanceLifecycle.Instance noSession = controller.create(
                new InstanceLifecycle.DistroReference("alpine", "3.24.1"),
                instancesDir.resolve("root-no-session"),
                new VmHardwareConfig(2, 1024, 4_294_967_296L, false, "", false),
                new InstanceUserConfig("user", "pass-1234", true, "host-a"));
        InstanceLifecycle.Instance withSession = controller.create(
                new InstanceLifecycle.DistroReference("alpine", "3.24.1"),
                instancesDir.resolve("root-with-session"),
                new VmHardwareConfig(2, 1024, 4_294_967_296L, false, "", false),
                new InstanceUserConfig("user", "pass-1234", true, "host-b"));
        controller.setBootAutoStart(noSession.id(), true);
        controller.setBootAutoStart(withSession.id(), true);

        ServerLeaseRegistry leases = new ServerLeaseRegistry();
        ExecutionSession dummySession = new ExecutionSession() {
            @Override public int waitFor() { return 0; }
            @Override public java.io.OutputStream terminalInput() { return new java.io.ByteArrayOutputStream(); }
            @Override public java.io.InputStream terminalOutput() { return new java.io.ByteArrayInputStream(new byte[0]); }
            @Override public java.io.OutputStream controlInput() { return new java.io.ByteArrayOutputStream(); }
            @Override public java.io.InputStream controlOutput() { return new java.io.ByteArrayInputStream(new byte[0]); }
            @Override public void close() {}
        };
        try {
            BootAutoStartCoordinator coord = new BootAutoStartCoordinator(
                    store,
                    () -> true,
                    () -> {},
                    inst -> {
                        if (inst.id().equals(withSession.id())) {
                            try {
                                ExecutionSessionRegistry.register(inst.id(), dummySession);
                            } catch (IOException e) {
                                throw new RuntimeException(e);
                            }
                        }
                        return true;
                    },
                    leases,
                    BatteryPolicy.BALANCED,
                    0L,
                    ms -> {});
            BootAutoStartCoordinator.Outcome outcome = coord.run();
            assertEquals(BootAutoStartCoordinator.Status.LAUNCHED, outcome.status());
            assertEquals(2, outcome.launchedCount());
            assertEquals("Only instance with real session+generation should hold a VmLease",
                    1, leases.vmLeaseCount());
            assertEquals(List.of(withSession.id()), leases.activeVmInstanceIds());

            String gen = ExecutionSessionRegistry.generation(withSession.id(), dummySession);
            assertNotNull(gen);
            leases.unregisterVmInstance(withSession.id(), gen);
            assertEquals(0, leases.vmLeaseCount());
        } finally {
            ExecutionSessionRegistry.unregister(withSession.id(), dummySession);
        }
    }

    @Test
    public void crashWatchdogOffloadsRestartPreventsOverlapAndStopsCallbacksOnDisableOrStop()
            throws Exception {
        AtomicLong clockMs = new AtomicLong(1_000L);
        RecordingScheduler scheduler = new RecordingScheduler();
        java.util.concurrent.ExecutorService restartPool = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CountDownLatch aEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch aRelease = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch bDone = new java.util.concurrent.CountDownLatch(1);
        AtomicInteger aCalls = new AtomicInteger();
        AtomicInteger aConcurrent = new AtomicInteger();
        AtomicInteger aMaxConcurrent = new AtomicInteger();

        try {
            InstanceCrashWatchdog watchdog = InstanceCrashWatchdog.withReadinessReapplier(
                    clockMs::get,
                    scheduler,
                    new InstanceCrashWatchdog.Config(2_000L, 2, 32_000L, 3, 600_000L, 30_000L, 50L, 3),
                    id -> {
                        if ("inst-a".equals(id)) {
                            int cur = aConcurrent.incrementAndGet();
                            aMaxConcurrent.accumulateAndGet(cur, Math::max);
                            aCalls.incrementAndGet();
                            aEntered.countDown();
                            try {
                                aRelease.await(3, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            } finally {
                                aConcurrent.decrementAndGet();
                            }
                            return true;
                        }
                        bDone.countDown();
                        return true;
                    },
                    id -> true,
                    (id, status) -> {},
                    new ServerLeaseRegistry(),
                    restartPool);

            watchdog.onSessionExited(
                    "inst-a", PersistentTerminalSessionPool.StopIntent.NONE, true, 1, "boom-a");
            watchdog.onSessionExited(
                    "inst-b", PersistentTerminalSessionPool.StopIntent.NONE, true, 1, "boom-b");
            RecordingScheduler.ScheduledTask taskA = scheduler.oneShotTasks.get(0);
            RecordingScheduler.ScheduledTask taskB = scheduler.oneShotTasks.get(1);

            // Firing A returns immediately without blocking the scheduler thread; B runs right after.
            taskA.command.run();
            assertTrue("inst-a worker must enter restartHandler", aEntered.await(2, TimeUnit.SECONDS));
            taskB.command.run();
            assertTrue("inst-b must restart while inst-a is still blocked", bDone.await(2, TimeUnit.SECONDS));

            // Stop + immediate re-crash on A while old worker is still blocked must NOT overlap restarts.
            watchdog.onExplicitStop("inst-a");
            watchdog.onSessionExited(
                    "inst-a", PersistentTerminalSessionPool.StopIntent.NONE, true, 1, "recrash-a");
            RecordingScheduler.ScheduledTask taskA2 =
                    scheduler.oneShotTasks.get(scheduler.oneShotTasks.size() - 1);
            taskA2.command.run();
            assertEquals("second restart must defer while first is in flight", 1, aCalls.get());
            assertEquals(1, aMaxConcurrent.get());
            RecordingScheduler.ScheduledTask deferredA2 =
                    scheduler.oneShotTasks.get(scheduler.oneShotTasks.size() - 1);
            assertEquals(50L, deferredA2.delayMs);

            aRelease.countDown();
            long deadline = System.currentTimeMillis() + 2_000L;
            while (aCalls.get() == 1 && System.currentTimeMillis() < deadline) {
                deferredA2.command.run();
                Thread.sleep(15L);
            }
            assertEquals(1, aMaxConcurrent.get());
            assertTrue("deferred restart runs once prior worker exits", aCalls.get() >= 2);
        } finally {
            aRelease.countDown();
            restartPool.shutdownNow();
        }

        // Disable or explicit stop during attemptForwardingReapply suppresses callbacks & onRuntimeReady.
        for (boolean disableMode : new boolean[] {true, false}) {
            RecordingScheduler raceScheduler = new RecordingScheduler();
            List<String> sshCalls = new ArrayList<>();
            InstanceCrashWatchdog[] wdRef = new InstanceCrashWatchdog[1];
            wdRef[0] = InstanceCrashWatchdog.withReadinessReapplier(
                    clockMs::get,
                    raceScheduler,
                    new InstanceCrashWatchdog.Config(2_000L, 2, 32_000L, 3, 600_000L, 30_000L, 100L, 3),
                    id -> true,
                    id -> {
                        if (disableMode) {
                            wdRef[0].setEnabled(id, false);
                        } else {
                            wdRef[0].onExplicitStop(id);
                        }
                        return true;
                    },
                    (id, status) -> {},
                    new ServerLeaseRegistry(),
                    Runnable::run);
            wdRef[0].registerLanSshRecoveryCallback(sshCalls::add);
            wdRef[0].onSessionExited(
                    "inst-stop", PersistentTerminalSessionPool.StopIntent.NONE, true, 1, "boom");
            raceScheduler.oneShotTasks.get(0).command.run();
            assertTrue("lanSshCallbacks must not fire after disable/stop", sshCalls.isEmpty());
            long stabilityTasks = raceScheduler.oneShotTasks.stream()
                    .filter(t -> t.delayMs == 30_000L && !t.cancelled)
                    .count();
            assertEquals("onRuntimeReady stability check must not be scheduled", 0L, stabilityTasks);
            assertEquals(InstanceCrashWatchdog.State.IDLE.name(), wdRef[0].status("inst-stop").state());
        }

        // Calling onRuntimeReady() on a disabled stopped entry never schedules a stability check.
        RecordingScheduler disabledSched = new RecordingScheduler();
        InstanceCrashWatchdog disabledWd = new InstanceCrashWatchdog(
                clockMs::get, disabledSched, InstanceCrashWatchdog.Config.defaults(),
                id -> true, id -> {}, (id, status) -> {});
        disabledWd.setEnabled("inst-off", false);
        disabledWd.onRuntimeReady("inst-off");
        assertEquals(0, disabledSched.oneShotTasks.size());
    }

    @Test
    public void crashWatchdogDefaultExecutorRunsTwoRestartsConcurrentlyAndBoundsRejectionRetries()
            throws Exception {
        AtomicLong clockMs = new AtomicLong(1_000L);
        RecordingScheduler scheduler = new RecordingScheduler();
        java.util.concurrent.ExecutorService defaultPool = InstanceCrashWatchdog.defaultRestartExecutor();
        java.util.concurrent.CountDownLatch bothEntered = new java.util.concurrent.CountDownLatch(2);
        AtomicBoolean bothSimultaneous = new AtomicBoolean(false);
        try {
            InstanceCrashWatchdog watchdog = InstanceCrashWatchdog.withReadinessReapplier(
                    clockMs::get,
                    scheduler,
                    new InstanceCrashWatchdog.Config(2_000L, 2, 32_000L, 3, 600_000L, 30_000L, 50L, 2),
                    id -> {
                        bothEntered.countDown();
                        try {
                            boolean ok = bothEntered.await(2, TimeUnit.SECONDS);
                            if (ok) {
                                bothSimultaneous.set(true);
                            }
                            return ok;
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return false;
                        }
                    },
                    id -> true,
                    (id, status) -> {},
                    new ServerLeaseRegistry(),
                    defaultPool);
            watchdog.onSessionExited(
                    "inst-par-1", PersistentTerminalSessionPool.StopIntent.NONE, true, 1, "boom");
            watchdog.onSessionExited(
                    "inst-par-2", PersistentTerminalSessionPool.StopIntent.NONE, true, 1, "boom");
            scheduler.oneShotTasks.get(0).command.run();
            scheduler.oneShotTasks.get(1).command.run();
            assertTrue("defaultRestartExecutor must run 2 restarts concurrently",
                    bothEntered.await(2, TimeUnit.SECONDS));
            long deadline = System.currentTimeMillis() + 2_000L;
            while (!bothSimultaneous.get() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            assertTrue(bothSimultaneous.get());
        } finally {
            defaultPool.shutdownNow();
        }

        // Persistent RejectedExecutionException during forwarding reapply must terminate after maxAttempts.
        RecordingScheduler rejScheduler = new RecordingScheduler();
        AtomicInteger execCalls = new AtomicInteger();
        java.util.concurrent.Executor rejectAfterFirst = command -> {
            if (execCalls.incrementAndGet() == 1) {
                command.run();
            } else {
                throw new java.util.concurrent.RejectedExecutionException("saturated");
            }
        };
        InstanceCrashWatchdog rejWatchdog = InstanceCrashWatchdog.withReadinessReapplier(
                clockMs::get,
                rejScheduler,
                new InstanceCrashWatchdog.Config(2_000L, 2, 32_000L, 3, 600_000L, 30_000L, 50L, 2),
                id -> true,
                id -> false,
                (id, status) -> {},
                new ServerLeaseRegistry(),
                rejectAfterFirst);
        rejWatchdog.onSessionExited(
                "inst-rej", PersistentTerminalSessionPool.StopIntent.NONE, true, 1, "boom");
        rejScheduler.oneShotTasks.get(0).command.run();
        int idx = 1;
        while (idx < rejScheduler.oneShotTasks.size() && idx <= 10) {
            RecordingScheduler.ScheduledTask t = rejScheduler.oneShotTasks.get(idx++);
            if (t.delayMs == 50L) {
                t.command.run();
            }
        }
        long retryTasks = rejScheduler.oneShotTasks.stream()
                .filter(t -> t.delayMs == 50L)
                .count();
        assertEquals("forwarding reapply retries must stop at recoveryMaxAttempts=2",
                2L, retryTasks);
    }

    @Test
    public void powerCoordinatorKeepsWakeLockForRecoveryAndRenewsWithoutDroppingOrAdvancingOnFailure() {
        ServerLeaseRegistry registry = new ServerLeaseRegistry();
        AtomicLong clockMs = new AtomicLong(10_000L);
        RecordingWakeLock wakeLock = new RecordingWakeLock();
        RecordingWifiLock wifiLock = new RecordingWifiLock();
        RecordingScheduler scheduler = new RecordingScheduler();
        OrchestellaForegroundService.PowerCoordinator coordinator =
                new OrchestellaForegroundService.PowerCoordinator(
                        registry,
                        clockMs::get,
                        wakeLock,
                        wifiLock,
                        scheduler,
                        false,
                        () -> false,
                        registry::effectiveBatteryPolicy,
                        Build.VERSION_CODES.UPSIDE_DOWN_CAKE);
        coordinator.start();

        // Watchdog recovery keeps WakeLock (not WifiLock) under BALANCED + power-save + 12% battery.
        coordinator.updateBatteryState(12, false, true);
        registry.registerVmInstance("inst-1", "gen-1", BatteryPolicy.BALANCED);
        assertFalse(coordinator.isWakeLockHeld());
        registry.registerWatchdogRecovery("inst-1");
        assertTrue(coordinator.isWakeLockHeld());
        assertFalse(coordinator.isWifiLockHeld());
        coordinator.updateBatteryState(9, false, true);
        assertFalse("critical <10% unplugged still releases WakeLock", coordinator.isWakeLockHeld());
        coordinator.updateBatteryState(12, false, true);
        assertTrue(coordinator.isWakeLockHeld());
        registry.unregisterWatchdogRecovery("inst-1");
        assertFalse(coordinator.isWakeLockHeld());

        // Renewing a held non-reference-counted WakeLock must NOT release before re-acquire.
        wakeLock.releaseCount = 0;
        wakeLock.acquireCount = 0;
        coordinator.updateBatteryState(80, false, false);
        assertTrue(coordinator.isWakeLockHeld());
        assertEquals(1, wakeLock.acquireCount);
        assertEquals(0, wakeLock.releaseCount);
        clockMs.addAndGet(95L * 60_000L);
        scheduler.fixedDelayTasks.get(0).command.run();
        assertEquals(2, wakeLock.acquireCount);
        assertEquals("renew must extend in place without releasing first", 0, wakeLock.releaseCount);

        // Failed acquire on an unheld lock must not record wakeLockAcquiredAtMs (retries immediately).
        registry.unregisterVmInstance("inst-1", "gen-1");
        wakeLock.failNextAcquire = true;
        wakeLock.acquireCount = 0;
        registry.registerVmInstance("inst-2", "gen-2", BatteryPolicy.BALANCED);
        assertFalse(coordinator.isWakeLockHeld());
        assertEquals(1, wakeLock.acquireCount);
        clockMs.addAndGet(1L);
        scheduler.fixedDelayTasks.get(0).command.run();
        assertTrue(coordinator.isWakeLockHeld());
        assertEquals(2, wakeLock.acquireCount);

        coordinator.stop();
    }

    private static final class RecordingWakeLock implements OrchestellaForegroundService.WakeLockHandle {
        boolean held;
        boolean failNextAcquire;
        int acquireCount;
        int releaseCount;
        long lastTimeoutMs;

        @Override public boolean isHeld() { return held; }
        @Override public void acquire(long timeoutMs) {
            acquireCount++;
            lastTimeoutMs = timeoutMs;
            if (failNextAcquire) {
                failNextAcquire = false;
                return;
            }
            held = true;
        }
        @Override public void release() {
            held = false;
            releaseCount++;
        }
    }

    private static final class RecordingWifiLock implements OrchestellaForegroundService.WifiLockHandle {
        boolean held;
        int lastMode = -1;

        @Override public boolean isHeld() { return held; }
        @Override public void acquire(int lockMode) {
            held = true;
            lastMode = lockMode;
        }
        @Override public void release() { held = false; }
    }

    private static final class RecordingScheduler extends AbstractExecutorService
            implements ScheduledExecutorService {
        static final class ScheduledTask implements ScheduledFuture<Object> {
            final Runnable command;
            final long delayMs;
            boolean cancelled;

            ScheduledTask(Runnable command, long delayMs) {
                this.command = command;
                this.delayMs = delayMs;
            }

            @Override public long getDelay(TimeUnit unit) {
                return unit.convert(delayMs, TimeUnit.MILLISECONDS);
            }
            @Override public int compareTo(Delayed o) { return 0; }
            @Override public boolean cancel(boolean mayInterruptIfRunning) {
                cancelled = true;
                return true;
            }
            @Override public boolean isCancelled() { return cancelled; }
            @Override public boolean isDone() { return cancelled; }
            @Override public Object get() { return null; }
            @Override public Object get(long timeout, TimeUnit unit) { return null; }
        }

        final List<ScheduledTask> oneShotTasks = new ArrayList<>();
        final List<ScheduledTask> fixedDelayTasks = new ArrayList<>();
        final List<Runnable> immediateQueue = new ArrayList<>();
        private boolean shutdown;

        void drainImmediateExecutes() {
            while (!immediateQueue.isEmpty()) {
                immediateQueue.remove(0).run();
            }
        }

        @Override public void execute(Runnable command) {
            immediateQueue.add(command);
        }

        @Override public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            ScheduledTask task = new ScheduledTask(command, unit.toMillis(delay));
            oneShotTasks.add(task);
            return task;
        }

        @Override public ScheduledFuture<?> scheduleWithFixedDelay(
                Runnable command, long initialDelay, long delay, TimeUnit unit) {
            ScheduledTask task = new ScheduledTask(command, unit.toMillis(delay));
            fixedDelayTasks.add(task);
            return task;
        }

        @Override public ScheduledFuture<?> scheduleAtFixedRate(
                Runnable command, long initialDelay, long period, TimeUnit unit) {
            return scheduleWithFixedDelay(command, initialDelay, period, unit);
        }

        @Override public <V> ScheduledFuture<V> schedule(
                Callable<V> callable, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }
        @Override public void shutdown() { shutdown = true; }
        @Override public List<Runnable> shutdownNow() { shutdown = true; return List.of(); }
        @Override public boolean isShutdown() { return shutdown; }
        @Override public boolean isTerminated() { return shutdown; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
    }

    private static final class InMemorySharedPreferences implements SharedPreferences {
        private final Map<String, Object> values = new HashMap<>();

        @Override public Map<String, ?> getAll() { return new HashMap<>(values); }
        @Override public String getString(String key, String defValue) {
            Object v = values.get(key);
            return v instanceof String ? (String) v : defValue;
        }
        @Override @SuppressWarnings("unchecked") public Set<String> getStringSet(
                String key, Set<String> defValues) {
            Object v = values.get(key);
            return v instanceof Set<?> ? (Set<String>) v : defValues;
        }
        @Override public int getInt(String key, int defValue) {
            Object v = values.get(key);
            return v instanceof Integer ? (Integer) v : defValue;
        }
        @Override public long getLong(String key, long defValue) {
            Object v = values.get(key);
            return v instanceof Long ? (Long) v : defValue;
        }
        @Override public float getFloat(String key, float defValue) {
            Object v = values.get(key);
            return v instanceof Float ? (Float) v : defValue;
        }
        @Override public boolean getBoolean(String key, boolean defValue) {
            Object v = values.get(key);
            return v instanceof Boolean ? (Boolean) v : defValue;
        }
        @Override public boolean contains(String key) { return values.containsKey(key); }
        @Override public Editor edit() { return new EditorImpl(); }
        @Override public void registerOnSharedPreferenceChangeListener(
                OnSharedPreferenceChangeListener listener) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(
                OnSharedPreferenceChangeListener listener) {}

        private final class EditorImpl implements Editor {
            private final Map<String, Object> pending = new HashMap<>();
            private final Set<String> removals = new HashSet<>();
            private boolean clear;

            @Override public Editor putString(String key, String value) {
                pending.put(key, value); return this;
            }
            @Override public Editor putStringSet(String key, Set<String> values) {
                pending.put(key, new HashSet<>(values)); return this;
            }
            @Override public Editor putInt(String key, int value) {
                pending.put(key, value); return this;
            }
            @Override public Editor putLong(String key, long value) {
                pending.put(key, value); return this;
            }
            @Override public Editor putFloat(String key, float value) {
                pending.put(key, value); return this;
            }
            @Override public Editor putBoolean(String key, boolean value) {
                pending.put(key, value); return this;
            }
            @Override public Editor remove(String key) {
                removals.add(key); return this;
            }
            @Override public Editor clear() {
                clear = true; return this;
            }
            @Override public boolean commit() { apply(); return true; }
            @Override public void apply() {
                if (clear) {
                    values.clear();
                }
                for (String key : removals) {
                    values.remove(key);
                }
                values.putAll(pending);
            }
        }
    }
}
