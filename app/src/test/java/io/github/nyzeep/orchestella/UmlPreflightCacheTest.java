package io.github.nyzeep.orchestella;

import static io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.UmlPreflightCache.Boot;
import io.github.nyzeep.orchestella.UmlPreflightCache.Environment;
import io.github.nyzeep.orchestella.UmlPreflightCache.Gpu;
import io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus;
import io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuPreflightResult;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuQuotaPolicy;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuTier;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlReadinessTracker;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public final class UmlPreflightCacheTest {
    private static final Map<String, String> PINS = Map.of("kernel", "first", "stub", "stub");
    private static final Environment HOST =
            new Environment("qa", 1, "apk", "build", "host", 4096, FULL_SMP_ARM64, PINS);
    private static final Boot BOOT = new Boot(HOST, "debian", "13");
    private static final Gpu GPU = new Gpu(HOST, "backend", "pin");
    private static final StandaloneUmlPreflight READY =
            new StandaloneUmlPreflight(StandalonePreflightStatus.READY, 4096, 10, "verified");
    private final UmlPreflightCache cache = new UmlPreflightCache();

    @Test
    public void interruptedOrUnauthenticatedBootCannotSupplyEvidence() {
        var tracker = new UmlReadinessTracker("fixture", "old");
        tracker.markProcessStarted("old", 1, 1);
        tracker.markShellReady("old", 2);
        cache.observe(BOOT, tracker.snapshot());
        assertSame(READY, cache.describe(BOOT, READY));
        tracker.cancel("old", 3);
        tracker.markBridgeReady("old", 4);
        cache.observe(BOOT, tracker.snapshot());
        assertSame(READY, cache.describe(BOOT, READY));
        tracker.invalidateAndAdvanceGeneration("new");
        tracker.markProcessStarted("new", 2, 5);
        tracker.markBridgeReady("new", 6);
        tracker.markShellReady("old", 7);
        cache.observe(BOOT, tracker.snapshot());
        assertSame(READY, cache.describe(BOOT, READY));
        tracker.markShellReady("new", 8);
        cache.observe(BOOT, tracker.snapshot());
        assertTrue(cache.describe(BOOT, READY).detail().contains("曾进入终端"));
    }

    @Test
    public void offlineShellIsIndependentOfLiveRouteAndCannotOverrideNewChecks() {
        var tracker = new UmlReadinessTracker("fixture", "current");
        tracker.markProcessStarted("current", 1, 1);
        tracker.markBridgeReady("current", 2);
        tracker.markShellReady("current", 3);
        var offline = new UmlPasstNetwork.HostRoute(null, null).status();
        assertFalse(UmlInstanceLauncher.Session.liveNetworkHint(offline, false).contains("本地终端已就绪"));
        cache.observe(BOOT, tracker.snapshot());
        assertTrue(cache.describe(BOOT, READY).detail().contains("联网状态由当前会话单独检测"));
        String hint = UmlInstanceLauncher.Session.liveNetworkHint(offline, tracker.snapshot().shellReady());
        assertTrue(hint.contains("本地终端已就绪") && hint.contains("离线"));
        var noDns = new UmlPasstNetwork.HostRoute("wifi", null).status();
        assertTrue(UmlInstanceLauncher.Session.liveNetworkHint(noDns, true).contains("本地终端已就绪"));
        var restored = new UmlPasstNetwork.HostRoute("wifi", "192.0.2.1").status();
        assertEquals(UmlPasstNetwork.userStatusHint(UmlPasstNetwork.Status.READY),
                UmlInstanceLauncher.Session.liveNetworkHint(restored, true));
        for (var status : StandalonePreflightStatus.values()) {
            if (status == StandalonePreflightStatus.READY) continue;
            var failed = new StandaloneUmlPreflight(status, 4096, 5, "blocked");
            assertSame(failed, cache.describe(BOOT, failed));
        }
        assertSame(READY, cache.describe(new Boot(HOST, "debian", "12"), READY));
        assertSame(READY, cache.describe(new Boot(HOST, "ubuntu", "13"), READY));
        assertTrue(cache.describe(BOOT, READY).detail().contains("曾进入终端"));
    }

    @Test
    public void runtimeChangesInvalidateBootAndBackendEvenAtTheSamePath() {
        var tracker = new UmlReadinessTracker("fixture", "current");
        tracker.markProcessStarted("current", 1, 1);
        tracker.markShellReady("current", 2);
        tracker.markBridgeReady("current", 3);
        cache.observe(BOOT, tracker.snapshot());
        var passed = cache.probe(GPU, () -> UmlGpuQuotaPolicy.ofVramMb(128), UmlPreflightCacheTest::ok);
        assertSame(passed, cache.peek(GPU));
        for (var other : List.of(
                new Environment("prod", 1, "apk", "build", "host", 4096, FULL_SMP_ARM64, PINS),
                new Environment("qa", 2, "apk", "build", "host", 4096, FULL_SMP_ARM64, PINS),
                new Environment("qa", 1, "next", "build", "host", 4096, FULL_SMP_ARM64, PINS),
                new Environment("qa", 1, "apk", "update", "host", 4096, FULL_SMP_ARM64, PINS),
                new Environment("qa", 1, "apk", "build", "new", 4096, FULL_SMP_ARM64, PINS),
                new Environment("qa", 1, "apk", "build", "host", 16384, FULL_SMP_ARM64, PINS),
                new Environment("qa", 1, "apk", "build", "host", 4096, FULL_SMP_ARM64, Map.of("kernel", "next")))) {
            assertNull(cache.peek(new Gpu(other, "backend", "pin")));
            assertSame(READY, cache.describe(new Boot(other, "debian", "13"), READY));
        }
        assertNull(cache.peek(new Gpu(HOST, "backend", "changed")));
        assertNull(cache.peek(new Gpu(HOST, "different", "pin")));
        cache.invalidateGpu();
        assertNull(cache.peek(GPU));
    }

    @Test
    public void unknownKernelDoesNotReuseTerminalOrGpuEvidence() {
        var host = new Environment("qa", 1, "apk", "build", "unknown", 4096, FULL_SMP_ARM64, PINS);
        var boot = new Boot(host, "debian", "13");
        var gpu = new Gpu(host, "backend", "pin");
        var tracker = new UmlReadinessTracker("fixture", "current");
        tracker.markProcessStarted("current", 1, 1);
        tracker.markBridgeReady("current", 2);
        tracker.markShellReady("current", 3);
        cache.observe(boot, tracker.snapshot());

        var observed = cache.probe(gpu, () -> UmlGpuQuotaPolicy.ofVramMb(128), UmlPreflightCacheTest::ok);
        assertTrue(observed.available());
        assertNull(cache.peek(gpu));
        assertSame(READY, cache.describe(boot, READY));
    }

    @Test
    public void unknownHostOrRejectedHardwareDoesNotSupplyCachedSuccess() {
        var missing = new Environment("qa", 1, "apk", "build", "host", -1, FULL_SMP_ARM64, PINS);
        var key = new Gpu(missing, "backend", "pin");
        cache.probe(key, () -> UmlGpuQuotaPolicy.ofVramMb(128), UmlPreflightCacheTest::ok);
        assertNull(cache.peek(key));
        var cpu = cache.probe(GPU, () -> UmlGpuQuotaPolicy.ofVramMb(128), quota ->
                new UmlGpuPreflightResult(true, UmlGpuTier.VULKAN_NATIVE_1_2, "llvmpipe", "1.2", "1.2",
                        "CPU", quota.vramQuotaBytes(), 1, true, List.of(), ""));
        assertFalse(cpu.available());
        assertNull(cache.peek(GPU));
        var stale = cache.probe(GPU, () -> UmlGpuQuotaPolicy.ofVramMb(128),
                quota -> ok(UmlGpuQuotaPolicy.ofVramMb(256)));
        assertFalse(stale.available());
        assertNull(cache.peek(GPU));
    }

    @Test
    public void changedQuotaReplacesTheOldTierAndCapsBothApiVersions() {
        var high = UmlGpuQuotaPolicy.ofVramMb(256);
        var low = UmlGpuQuotaPolicy.ofVramMb(128);
        for (boolean olderLoader : new boolean[]{true, false}) {
            assertEquals(UmlGpuTier.VULKAN_NATIVE_1_2, cache.probe(GPU, () -> high,
                    UmlPreflightCacheTest::ok).tier());
            var limited = cache.probe(GPU, () -> low, q -> new UmlGpuPreflightResult(
                    true, UmlGpuTier.VULKAN_ZINK_GL43, "fixture", olderLoader ? "1.1" : "1.3",
                    olderLoader ? "1.3" : "1.1", "INTEGRATED_GPU", q.vramQuotaBytes(), 1, true, List.of(), ""));
            assertTrue(limited.available());
            assertEquals(UmlGpuTier.BASIC_3D, limited.tier());
            assertEquals(low.vramQuotaBytes(), limited.quotaBytes());
            assertSame(limited, cache.peek(GPU));
            assertFalse(cache.probe(GPU, () -> high, q -> UmlGpuPreflightResult.unavailable("timeout")).available());
            assertNull(cache.peek(GPU));
        }
    }

    @Test
    public void memoryIsRecheckedAndTransientFailuresAlwaysRetry() {
        var passed = cache.probe(GPU, () -> UmlGpuQuotaPolicy.ofVramMb(128), UmlPreflightCacheTest::ok);
        assertSame(passed, cache.probe(GPU, () -> UmlGpuQuotaPolicy.ofVramMb(128), q -> {
            throw new AssertionError("same runtime and quota");
        }));
        var changed = cache.probe(GPU, () -> UmlGpuQuotaPolicy.ofVramMb(256), UmlPreflightCacheTest::ok);
        assertEquals(256L * UmlGpuQuotaPolicy.MIB, changed.quotaBytes());
        assertFalse(cache.probe(GPU, () -> UmlGpuQuotaPolicy.forHostRamMb(4096, 100),
                UmlPreflightCacheTest::ok).available());
        assertNull(cache.peek(GPU));
        assertFalse(cache.probe(GPU, () -> UmlGpuQuotaPolicy.ofVramMb(128),
                q -> UmlGpuPreflightResult.unavailable("timeout")).available());
        assertNull(cache.peek(GPU));
        try {
            assertFalse(cache.probe(GPU, () -> UmlGpuQuotaPolicy.ofVramMb(128), quota -> {
                Thread.currentThread().interrupt();
                return ok(quota);
            }).available());
            assertNull(cache.peek(GPU));
        } finally {
            assertTrue(Thread.interrupted());
        }
        assertTrue(cache.probe(GPU, () -> UmlGpuQuotaPolicy.ofVramMb(128), UmlPreflightCacheTest::ok).available());
    }

    private static UmlGpuPreflightResult ok(UmlGpuQuotaPolicy quota) {
        return new UmlGpuPreflightResult(true, UmlGpuTier.VULKAN_NATIVE_1_2, "fixture", "1.2", "1.2",
                "INTEGRATED_GPU", quota.vramQuotaBytes(), 1, true, List.of(), "");
    }
}
