package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus;
import io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog.KernelProfile;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuCapabilityAdapter;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuPreflightResult;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuQuotaPolicy;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuTier;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlReadinessTracker;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/** Bounded, process-local observations. No device identity or failure is written to disk. */
final class UmlPreflightCache {
    static final UmlPreflightCache PROCESS = new UmlPreflightCache();

    // The packaged pin sets are immutable Map.of(kernel, digest, stub, digest) values.
    record Environment(String applicationId, int versionCode, String apkPath, String hostBuild,
                       String hostKernel, int pageBytes, KernelProfile profile, Map<String, String> pins) {
        boolean known() {
            return apkPath != null && !apkPath.isBlank() && identified(hostBuild) && identified(hostKernel)
                    && (pageBytes == 4096 || pageBytes == 16384) && !pins.isEmpty();
        }

        private static boolean identified(String version) {
            return version != null && !version.isBlank() && !"unknown".equalsIgnoreCase(version.trim());
        }
    }

    record Boot(Environment environment, String distro, String version) {}
    record Gpu(Environment environment, String path, String pin) {}
    private record Sample(Gpu key, UmlGpuPreflightResult result) {}

    private volatile Boot lastBoot;
    private volatile Sample lastGpu;

    void observe(Boot key, UmlReadinessTracker.Snapshot readiness) {
        if (key != null && key.environment().known() && readiness.bridgeReady() && readiness.shellReady()) {
            lastBoot = key;
        }
    }

    // The caller always verifies the actual files and admission gates first. A previous
    // interactive shell says nothing about the current disk, network, or a future boot.
    StandaloneUmlPreflight describe(Boot key, StandaloneUmlPreflight current) {
        if (current.status() != StandalonePreflightStatus.READY || !key.equals(lastBoot)) return current;
        return new StandaloneUmlPreflight(current.status(), current.hostPageSizeBytes(), current.elapsedMs(),
                current.detail() + "。此环境下同版本发行版曾进入终端。联网状态由当前会话单独检测。");
    }

    /** UI hint only. The launcher rechecks both the backend digest and the live quota. */
    UmlGpuPreflightResult peek(Gpu key) {
        Sample sample = lastGpu;
        return sample != null && sample.key().equals(key) ? sample.result() : null;
    }

    synchronized void invalidateGpu() {
        lastGpu = null;
    }

    // Both callers have already admitted the QA channel, full profile and verified backend.
    // A second probe at startup must meet the same hardware and live-budget checks.
    static UmlGpuPreflightResult validateGpu(UmlGpuPreflightResult result, UmlGpuQuotaPolicy quota) {
        if (!result.available()) return result;
        if (result.quotaBytes() != quota.vramQuotaBytes()) {
            return UmlGpuPreflightResult.unavailable("GPU 预检返回的内存配额与本次请求不符。");
        }
        var hardware = UmlGpuCapabilityAdapter.assessPreLaunch(true, true, true, result);
        if (!hardware.available()) return UmlGpuPreflightResult.unavailable(hardware.fallbackReason());
        // The loader or device API can cap a nominally higher tier. Cache and export the same cap.
        if (hardware.tier() == UmlGpuCapabilityEvaluator.Tier.BASIC_3D && result.tier() != UmlGpuTier.BASIC_3D) {
            return new UmlGpuPreflightResult(true, UmlGpuTier.BASIC_3D, result.deviceName(),
                    result.instanceApiVersion(), result.deviceApiVersion(), result.deviceType(),
                    result.quotaBytes(), result.probeLatencyMs(), result.renderSmokePassed(),
                    result.missingCapabilities(), result.diagnosticReason());
        }
        return result;
    }

    // The isolated subprocess uses a fixed probe directory. Serialize writers, never UI reads.
    synchronized UmlGpuPreflightResult probe(
            Gpu key, Supplier<UmlGpuQuotaPolicy> memory,
            Function<UmlGpuQuotaPolicy, UmlGpuPreflightResult> run) {
        if (Thread.currentThread().isInterrupted()) return UmlGpuPreflightResult.unavailable("GPU 预检已取消");
        UmlGpuQuotaPolicy quota;
        try {
            quota = memory.get();
        } catch (UmlGpuQuotaPolicy.QuotaViolationException unavailable) {
            lastGpu = null;
            return UmlGpuPreflightResult.unavailable(unavailable.getMessage());
        } catch (RuntimeException unavailable) {
            lastGpu = null;
            return UmlGpuPreflightResult.unavailable("暂时无法读取 GPU 可用内存，请重试。");
        }
        if (Thread.currentThread().isInterrupted()) return UmlGpuPreflightResult.unavailable("GPU 预检已取消");
        UmlGpuPreflightResult cached = peek(key);
        if (cached != null && cached.quotaBytes() == quota.vramQuotaBytes()) return cached;
        lastGpu = null;
        UmlGpuPreflightResult result = validateGpu(run.apply(quota), quota);
        if (Thread.currentThread().isInterrupted()) return UmlGpuPreflightResult.unavailable("GPU 预检已取消");
        if (key.environment().known() && key.environment().profile() == KernelProfile.FULL_SMP_ARM64
                && result.available()) {
            lastGpu = new Sample(key, result);
        }
        return result;
    }
}
