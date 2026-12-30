package io.github.nyzeep.orchestella;

import android.content.Context;
import android.os.Build;
import android.system.Os;
import android.system.OsConstants;
import io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator;
import io.github.nyzeep.orchestella.runtime.distro.OfficialVoidCatalog;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroRuntimeProfile;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlKernelPayloadContract;
import java.io.File;
import java.io.InputStream;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Bounded-timeout preflight probe for standalone UML launch readiness (W3-05 / R-05).
 *
 * <p>Deliberately decoupled from {@link UmlFaceStatusRegistry}: ride-along compiler face
 * state never substitutes for standalone UML launch capability.
 */
public final class StandaloneUmlPreflightProbe {
    public static final long DEFAULT_TIMEOUT_MS = 1_500L;
    public static final long FULL_PROFILE_TIMEOUT_MS = 5_000L;
    public static final int UNKNOWN_HOST_PAGE_SIZE_BYTES = -1;
    private static final int HOST_PAGE_SIZE_4K = 4096;
    private static final int HOST_PAGE_SIZE_16K = 16384;
    private static final long ARCH_SEED_PREFLIGHT_TIMEOUT_MS = 30_000L;
    // Both standalone kernels and the two network helpers target NDK API 30.
    // This is deliberately separate from the app / QEMU minimum (API 26).
    static final int MIN_UML_SDK = 30;

    @FunctionalInterface
    public interface Checks {
        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight run() throws Exception;
    }

    private final Checks checks;
    private final long timeoutMs;
    private final LongSupplier monotonicNanos;

    public StandaloneUmlPreflightProbe(
            Checks checks, long timeoutMs, LongSupplier monotonicNanos) {
        this.checks = Objects.requireNonNull(checks, "checks");
        this.timeoutMs = Math.max(1L, timeoutMs);
        this.monotonicNanos = Objects.requireNonNull(monotonicNanos, "monotonicNanos");
    }

    /** Creates the production Android probe inspecting host page size, native libs, and rootfs seed. */
    public static StandaloneUmlPreflightProbe forAndroid(Context context) {
        return forAndroid(context, UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
    }

    /** Creates a profile-scoped Android preflight probe (fast-up-arm64 or full-smp-arm64). */
    public static StandaloneUmlPreflightProbe forAndroid(
            Context context, UmlDistroCapabilityCatalog.KernelProfile profile) {
        return forAndroid(context, profile, null);
    }

    /** Creates a profile- and distro-scoped Android preflight probe requiring rootfs seed validation. */
    public static StandaloneUmlPreflightProbe forAndroid(
            Context context, UmlDistroCapabilityCatalog.KernelProfile profile, String distroId) {
        return forAndroid(context, profile, distroId, true);
    }

    /** Creates a profile- and distro-scoped Android preflight probe with explicit seed requirement. */
    public static StandaloneUmlPreflightProbe forAndroid(
            Context context,
            UmlDistroCapabilityCatalog.KernelProfile profile,
            String distroId,
            boolean requireRootfsSeed) {
        return forAndroid(context, profile, distroId, requireRootfsSeed, false);
    }

    public static StandaloneUmlPreflightProbe forWizard(Context context, String selector) {
        return forAndroid(context, UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64, selector, false, true);
    }

    private static StandaloneUmlPreflightProbe forAndroid(
            Context context, UmlDistroCapabilityCatalog.KernelProfile profile, String distroId,
            boolean requireRootfsSeed, boolean wizard) {
        Context appContext = Objects.requireNonNull(context, "context").getApplicationContext();
        Objects.requireNonNull(profile, "profile");
        long timeoutMs = profile == UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64
                ? FULL_PROFILE_TIMEOUT_MS
                : DEFAULT_TIMEOUT_MS;
        if (profile == UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64
                && requireRootfsSeed && "arch".equalsIgnoreCase(distroId)) {
            timeoutMs = ARCH_SEED_PREFLIGHT_TIMEOUT_MS;
        }
        return new StandaloneUmlPreflightProbe(
                () -> probeAndroid(appContext, profile, distroId, requireRootfsSeed, wizard),
                timeoutMs,
                android.os.SystemClock::elapsedRealtimeNanos);
    }

    /** Executes the preflight probe within {@code timeoutMs}; timeouts return {@code TIMED_OUT}. */
    public ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight probe() {
        long startNanos = monotonicNanos.getAsLong();
        ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "standalone-uml-preflight");
            thread.setDaemon(true);
            return thread;
        });
        Future<ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight> future =
                executor.submit((Callable<ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight>) checks::run);
        try {
            ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight result =
                    future.get(timeoutMs, TimeUnit.MILLISECONDS);
            long elapsedMs = elapsedMs(startNanos);
            if (result == null) {
                return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                        ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.INCOMPLETE,
                        -1,
                        elapsedMs,
                        "独立 UML 预检返回空结果");
            }
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    result.status(),
                    result.hostPageSizeBytes(),
                    Math.max(elapsedMs, result.elapsedMs()),
                    result.detail());
        } catch (TimeoutException timeout) {
            future.cancel(true);
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.TIMED_OUT,
                    -1,
                    elapsedMs(startNanos),
                    "独立 UML 预检超时（>" + timeoutMs + "ms）");
        } catch (InterruptedException interrupted) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.INCOMPLETE,
                    -1,
                    elapsedMs(startNanos),
                    "独立 UML 预检被中断");
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause() != null ? failed.getCause() : failed;
            String msg = cause.getMessage() != null && !cause.getMessage().isBlank()
                    ? cause.getMessage()
                    : cause.getClass().getSimpleName();
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.INCOMPLETE,
                    -1,
                    elapsedMs(startNanos),
                    "独立 UML 预检失败：" + msg);
        } finally {
            executor.shutdownNow();
        }
    }

    private long elapsedMs(long startNanos) {
        return Math.max(0L, (monotonicNanos.getAsLong() - startNanos) / 1_000_000L);
    }

    /**
     * Reads the Android host page size via {@code Os.sysconf(_SC_PAGESIZE)}, returning {@code -1}
     * when unavailable (fail-closed for public UML admission).
     */
    public static int detectHostPageSizeBytes() {
        return detectHostPageSizeBytes(() -> Os.sysconf(OsConstants._SC_PAGESIZE));
    }

    static int detectHostPageSizeBytes(LongSupplier readPageSize) {
        try {
            return normalizePageSize(readPageSize.getAsLong());
        } catch (Throwable ignored) {
            return UNKNOWN_HOST_PAGE_SIZE_BYTES;
        }
    }

    private static int normalizePageSize(long bytes) {
        return bytes > 0L && bytes <= Integer.MAX_VALUE ? (int) bytes : UNKNOWN_HOST_PAGE_SIZE_BYTES;
    }

    private static ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight unknownPageSize(int bytes) {
        // An invalid sysconf value must still stop launch before the atomic fallback path.
        return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNAVAILABLE,
                bytes, 0L, "暂时无法读取宿主页大小，请重试");
    }

    private static UmlPreflightCache.Environment environment(
            Context context, UmlDistroCapabilityCatalog.KernelProfile profile, int pageSize) {
        return new UmlPreflightCache.Environment(
                BuildConfig.APPLICATION_ID, BuildConfig.VERSION_CODE, context.getApplicationInfo().sourceDir,
                Build.FINGERPRINT, System.getProperty("os.version"), pageSize, profile,
                profile == UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64
                        ? UmlKernelAssets.FullProfile.packagedPins() : UmlKernelAssets.FastProfile.packagedPins());
    }

    static UmlPreflightCache.Boot bootKey(Context context, UmlDistroRuntimeProfile runtime, int pageSize) {
        return new UmlPreflightCache.Boot(environment(context, runtime.profileDescriptor().profile(), pageSize),
                runtime.distroId(), runtime.version());
    }

    static UmlPreflightCache.Gpu gpuKey(Context context, String path) {
        return new UmlPreflightCache.Gpu(environment(context,
                UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64, detectHostPageSizeBytes()),
                path, UmlKernelAssets.GpuBackend.packagedPins().get(UmlKernelAssets.GpuBackend.HOST_LIB_NAME));
    }

    /**
     * Bucket check only. A known 16 KB host may run an isolated validation build;
     * that never substitutes for physical evidence or opens public admission.
     */
    public static boolean allowsHostPageSize(long bytes, boolean isolatedValidation) {
        return bytes == HOST_PAGE_SIZE_4K || (isolatedValidation && bytes == HOST_PAGE_SIZE_16K);
    }

    /** Keep the device-floor hint, catalog and final launch probe on the same host classification. */
    public static boolean isEmulator() {
        return Build.FINGERPRINT.startsWith("generic")
                || Build.FINGERPRINT.startsWith("unknown")
                || Build.MODEL.toLowerCase(java.util.Locale.ROOT).contains("google_sdk")
                || Build.MODEL.toLowerCase(java.util.Locale.ROOT).contains("emulator")
                || Build.MANUFACTURER.toLowerCase(java.util.Locale.ROOT).contains("genymotion")
                || Build.BRAND.startsWith("generic")
                || Build.DEVICE.startsWith("generic")
                || "google_sdk".equals(Build.PRODUCT)
                || "ranchu".equals(Build.HARDWARE)
                || "goldfish".equals(Build.HARDWARE);
    }

    private static String hostRestriction() {
        return hostRestriction(Build.VERSION.SDK_INT,
                !isEmulator() && java.util.Arrays.asList(Build.SUPPORTED_ABIS).contains("arm64-v8a"));
    }

    static String hostRestriction(int sdkInt, boolean physicalArm64) {
        if (sdkInt < MIN_UML_SDK) return "独立 UML 需要 Android 11（API 30）或更高版本";
        if (!physicalArm64) return "独立 UML 需要 ARM64 物理设备";
        return null;
    }

    /** Cheap inventory for presentation, not a substitute for the bounded launch-time integrity probe. */
    public record InstalledProfiles(String hostRestriction, boolean fast, boolean full) {}

    public static InstalledProfiles installedProfiles(Context context) {
        String nativeDir = context.getApplicationInfo().nativeLibraryDir;
        return installedProfiles(hostRestriction(), BuildConfig.UML_BUNDLED_FAST_PROFILE,
                BuildConfig.UML_BUNDLED_FULL_PROFILE, name -> {
                    if (nativeDir == null || nativeDir.isBlank()) return false;
                    File file = new File(nativeDir, name);
                    return file.isFile() && file.length() > 0L && file.canExecute();
                });
    }

    static InstalledProfiles installedProfiles(
            String restriction, boolean fastEnabled, boolean fullEnabled, Predicate<String> present) {
        boolean network = (fastEnabled || fullEnabled)
                && present.test("libuml_net.so") && present.test("libuml_passt.so");
        var fast = UmlKernelPayloadContract.descriptorFor(UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
        var full = UmlKernelPayloadContract.descriptorFor(UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        return new InstalledProfiles(restriction,
                fastEnabled && network && present.test(fast.kernelLibName()) && present.test(fast.stubLibName()),
                fullEnabled && network && present.test(full.kernelLibName()) && present.test(full.stubLibName()));
    }

    public static boolean offers(UmlDistroCapabilityCatalog.VersionedInstall entry) {
        return entry.availableInBuild(BuildConfig.UML_BUNDLED_FULL_PROFILE, BuildConfig.IS_ISOLATED_QA_BUILD,
                isDistroValidationBuild(entry.seed().id(), entry.seed().version()));
    }

    /** Only new volumes need the assembler and guest bootstrap. Never require them to reopen a disk. */
    public static String creationBlocker(Context context, UmlDistroCapabilityCatalog.VersionedInstall entry) {
        return creationBlocker(entry, name -> {
            try (InputStream stream = PackagedAssetStreams.openResource(context, name)) {
                return stream != null && stream.read() != -1;
            } catch (java.io.IOException missing) {
                return false;
            }
        });
    }

    static String creationBlocker(
            UmlDistroCapabilityCatalog.VersionedInstall entry, Predicate<String> present) {
        if (!present.test("initramfs.cpio.gz")) return "当前安装包缺少 UML 根盘装配工具。";
        if (entry != UmlDistroCapabilityCatalog.VersionedInstall.VOID_MUSL && !present.test("guest_init")) {
            return "当前安装包缺少来宾初始化载荷。";
        }
        return null;
    }

    public static boolean hasVoidAgent(java.nio.file.Path files) {
        var agent = files.resolve("distro-inputs").resolve(OfficialVoidCatalog.AGENT);
        try {
            return java.nio.file.Files.isRegularFile(agent, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && java.nio.file.Files.size(agent) == OfficialVoidCatalog.AGENT_SIZE
                    && OfficialVoidCatalog.AGENT_SHA256.equals(UmlKernelAssets.sha256Hex(agent.toFile()));
        } catch (java.io.IOException unavailable) {
            return false;
        }
    }

    public static boolean isDistroValidationBuild(String distroId) {
        return allowsDistroValidation(BuildConfig.IS_ISOLATED_QA_BUILD, BuildConfig.APPLICATION_ID, distroId);
    }

    public static boolean isDistroValidationBuild(String distroId, String distroVersion) {
        return allowsDistroValidation(
                BuildConfig.IS_ISOLATED_QA_BUILD, BuildConfig.APPLICATION_ID, distroId, distroVersion);
    }

    static boolean allowsDistroValidation(boolean isolatedQa, String applicationId, String distroId) {
        return allowsDistroValidation(isolatedQa, applicationId, distroId, null);
    }

    static boolean allowsDistroValidation(
            boolean isolatedQa, String applicationId, String distroId, String distroVersion) {
        if (!isolatedQa || distroId == null) {
            return false;
        }
        String normalized = distroId.trim().toLowerCase(java.util.Locale.ROOT);
        boolean ubuntu2604 = io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog
                .isUbuntu2604(normalized, distroVersion);
        // Wave 03 / Wave 04 inherit the Wave 02 QA instances without widening public admission.
        if ("io.github.nyzeep.orchestella.qa.w0211".equals(applicationId)
                || "io.github.nyzeep.orchestella.qa.w03".equals(applicationId)
                || "io.github.nyzeep.orchestella.qa.w04".equals(applicationId)) {
            if ("void".equals(normalized)) {
                return UmlDistroCapabilityCatalog.versionedSeed(normalized, distroVersion) != null;
            }
            if (ubuntu2604) {
                return true;
            }
            return switch (normalized) {
                case "arch", "almalinux", "rocky", "fedora", "opensuse" -> true;
                default -> false;
            };
        }
        return switch (normalized) {
            case "arch" -> "io.github.nyzeep.orchestella.qa.w0207".equals(applicationId);
            case "almalinux", "rocky" -> "io.github.nyzeep.orchestella.qa.w0208".equals(applicationId);
            case "fedora" -> "io.github.nyzeep.orchestella.qa.w0209".equals(applicationId);
            case "opensuse" -> "io.github.nyzeep.orchestella.qa.w0210".equals(applicationId);
            default -> false;
        };
    }

    private static ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight probeAndroid(
            Context appContext,
            UmlDistroCapabilityCatalog.KernelProfile profile,
            String distroId,
            boolean requireRootfsSeed,
            boolean wizard)
            throws java.io.IOException {
        int pageSize;
        try {
            pageSize = normalizePageSize(Os.sysconf(OsConstants._SC_PAGESIZE));
        } catch (Throwable failure) {
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.INCOMPLETE,
                    -1,
                    0L,
                    "无法读取宿主页大小：" + failure.getClass().getSimpleName());
        }
        if (pageSize <= 0) return unknownPageSize(pageSize);
        if (!allowsHostPageSize(pageSize, BuildConfig.IS_ISOLATED_QA_BUILD)) {
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNSUPPORTED_HOST_PAGE_SIZE,
                    pageSize,
                    0L,
                    "不支持的宿主页大小：" + pageSize + " B");
        }
        InstalledProfiles installed = installedProfiles(appContext);
        if (installed.hostRestriction() != null) {
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNAVAILABLE,
                    pageSize, 0L, installed.hostRestriction());
        }
        io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroRuntimeProfile runtimeProfile =
                UmlDistroCapabilityCatalog.resolveRuntimeProfile(distroId, profile);
        if (runtimeProfile.requiresIsolatedQaChannel() && !BuildConfig.IS_ISOLATED_QA_BUILD) {
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNAVAILABLE,
                    pageSize,
                    0L,
                    "[" + UmlKernelPayloadContract.FailureCode.PROFILE_MISMATCH
                            + "] 完整档 UML 内核仅允许在隔离 QA 通道运行");
        }
        if (distroId != null) {
            ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight distroCheck =
                    checkDistroProfile(runtimeProfile.verdict(), pageSize,
                            isDistroValidationBuild(runtimeProfile.distroId(), runtimeProfile.version()));
            if (distroCheck != null) {
                return distroCheck;
            }
        }
        var entry = UmlDistroCapabilityCatalog.VersionedInstall.resolve(
                runtimeProfile.distroId(), runtimeProfile.version());
        if (entry != null && !offers(entry)) {
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNAVAILABLE,
                    pageSize, 0L, "当前通道未内置或未开放该版本的 UML 完整档。");
        }
        if (entry != null && (wizard || requireRootfsSeed)) {
            String missing = creationBlocker(appContext, entry);
            if (missing != null) {
                return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                        ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.ASSETS_MISSING,
                        pageSize, 0L, missing);
            }
            if (entry == UmlDistroCapabilityCatalog.VersionedInstall.VOID_MUSL
                    && !hasVoidAgent(appContext.getFilesDir().toPath())) {
                return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                        ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNAVAILABLE,
                        pageSize, 0L, "请先导入 Void QA 关机代理，校验通过后才能创建。");
            }
        }
        String nativeDir = appContext.getApplicationInfo().nativeLibraryDir;
        if (nativeDir == null || nativeDir.isBlank()) {
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.ASSETS_MISSING,
                    pageSize,
                    0L,
                    "缺少 nativeLibraryDir");
        }
        boolean full = profile == UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64;
        if (!(full ? installed.full() : installed.fast())) {
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.ASSETS_MISSING,
                    pageSize, 0L, "缺少 UML 内核、启动桩或网络辅助载荷");
        }
        var descriptor = UmlKernelPayloadContract.descriptorFor(profile);
        var manifest = readAssetManifest(appContext, descriptor.manifestAssetName());
        boolean hasSeed = !requireRootfsSeed || (full
                ? hasSeedForProfile(appContext, runtimeProfile)
                : hasBundledOrStagedAlpineRootfs(appContext));
        var checked = evaluateProfilePreflight(profile, pageSize, new File(nativeDir), manifest,
                full ? UmlKernelAssets.FullProfile.packagedPins() : UmlKernelAssets.FastProfile.packagedPins(),
                hasSeed, requireRootfsSeed, BuildConfig.IS_ISOLATED_QA_BUILD);
        return UmlPreflightCache.PROCESS.describe(bootKey(appContext, runtimeProfile, pageSize), checked);
    }

    private static boolean hasSeedForProfile(
            Context appContext,
            io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroRuntimeProfile runtimeProfile)
            throws java.io.IOException {
        if ("alpine".equals(runtimeProfile.distroId())) {
            return hasBundledOrStagedAlpineRootfs(appContext);
        }
        return hasPackagedOrStagedDistroRootfs(appContext, runtimeProfile.verdict());
    }

    private static boolean hasPackagedOrStagedDistroRootfs(
            Context appContext, UmlDistroCapabilityCatalog.DistroGateVerdict verdict) {
        String fileName = verdict.expectedFileName();
        String expectedSha = verdict.expectedSha256();
        if (fileName == null || fileName.isBlank() || expectedSha == null || expectedSha.isBlank()) {
            return false;
        }
        try (InputStream in = PackagedAssetStreams.openResource(appContext, fileName)) {
            if (in != null) {
                return true;
            }
        } catch (Exception ignored) {
            // Fall through to staged rootfs directories check.
        }
        try {
            return UmlKernelAssets.probeStagedDistroSeed(
                            appContext.getFilesDir().toPath(), verdict)
                    .status()
                    == UmlKernelAssets.StagedSeedStatus.VERIFIED;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean hasBundledOrStagedAlpineRootfs(Context appContext)
            throws java.io.IOException {
        try (InputStream in = PackagedAssetStreams.openResource(
                appContext, UmlKernelAssets.FastProfile.ROOTFS_TAR)) {
            if (in != null) {
                return true;
            }
        } catch (Exception ignored) {
            // Fall through to staged rootfs cache check.
        }
        UmlRootfsProvisioner.ReadinessReport staged = UmlRootfsProvisioner.readiness(
                UmlKernelAssets.RootfsDownload.Entry.alpineMinirootfsAarch64(),
                appContext.getFilesDir().toPath(),
                BuildConfig.UML_ROOTFS_DOWNLOAD_ENABLED);
        if (staged.ready()) {
            return true;
        }
        // The native wizard verifies its seed under distro-inputs; extraction does not
        // happen until first launch. A ready extract cannot be a first-boot prerequisite.
        var alpine = UmlDistroCapabilityCatalog.evaluate(
                "alpine", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
        return UmlKernelAssets.probeStagedDistroSeed(appContext.getFilesDir().toPath(), alpine).status()
                == UmlKernelAssets.StagedSeedStatus.VERIFIED;
    }

    static boolean hasStagedDebianRootfs(Context appContext) {
        return hasPackagedOrStagedDistroRootfs(
                appContext,
                UmlDistroCapabilityCatalog.evaluate(
                        "debian", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64));
    }

    /** Pure-JVM distro + profile preflight check returning explicit failure codes without fallback. */
    public static ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight evaluateDistroProfilePreflight(
            UmlDistroCapabilityCatalog.KernelProfile profile,
            String distroId,
            int hostPageSize,
            File nativeLibDir,
            Map<String, String> manifestDigests,
            Map<String, String> expectedPins,
            boolean hasRootfsSeed) {
        return evaluateDistroProfilePreflight(
                profile,
                distroId,
                hostPageSize,
                nativeLibDir,
                manifestDigests,
                expectedPins,
                hasRootfsSeed,
                true,
                true);
    }

    /**
     * Pure-JVM distro + profile preflight check decoupling assembled-volume reboot (seed optional)
     * from first-time provisioning (seed required) while enforcing isolated QA channel gates.
     */
    public static ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight evaluateDistroProfilePreflight(
            UmlDistroCapabilityCatalog.KernelProfile profile,
            String distroId,
            int hostPageSize,
            File nativeLibDir,
            Map<String, String> manifestDigests,
            Map<String, String> expectedPins,
            boolean hasRootfsSeed,
            boolean requireRootfsSeed,
            boolean isolatedQaChannelAllowed) {
        Objects.requireNonNull(profile, "profile");
        io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroRuntimeProfile runtimeProfile =
                UmlDistroCapabilityCatalog.resolveRuntimeProfile(distroId, profile);
        if (runtimeProfile.requiresIsolatedQaChannel() && !isolatedQaChannelAllowed) {
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNAVAILABLE,
                    hostPageSize,
                    0L,
                    "[" + UmlKernelPayloadContract.FailureCode.PROFILE_MISMATCH
                            + "] 完整档 UML 内核仅允许在隔离 QA 通道运行");
        }
        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight distroCheck =
                checkDistroProfile(runtimeProfile.verdict(), hostPageSize, false);
        if (distroCheck != null) {
            return distroCheck;
        }
        return evaluateProfilePreflight(
                profile,
                hostPageSize,
                nativeLibDir,
                manifestDigests,
                expectedPins,
                hasRootfsSeed,
                requireRootfsSeed,
                isolatedQaChannelAllowed);
    }

    private static ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight checkDistroProfile(
            UmlDistroCapabilityCatalog.DistroGateVerdict verdict,
            int hostPageSize,
            boolean candidateValidationAllowed) {
        if (!verdict.canRunInQa(candidateValidationAllowed)) {
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.ASSETS_MISSING,
                    hostPageSize,
                    0L,
                    "[" + UmlKernelPayloadContract.FailureCode.PROFILE_MISMATCH + "] "
                            + new UmlDistroCapabilityCatalog.DistroNotCreatableException(verdict).getMessage());
        }
        if (hostPageSize <= 0) return unknownPageSize(hostPageSize);
        if (!verdict.allowsHostPageSize(hostPageSize)) {
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNSUPPORTED_HOST_PAGE_SIZE,
                    hostPageSize,
                    0L,
                    verdict.distroId() + " 在此 UML 内核档位要求 "
                            + verdict.requiredHostPageSizeBytes() + " B 宿主页");
        }
        return null;
    }

    /** Pure-JVM profile preflight check returning explicit failure codes without fallback. */
    public static ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight evaluateProfilePreflight(
            UmlDistroCapabilityCatalog.KernelProfile profile,
            int hostPageSize,
            File nativeLibDir,
            Map<String, String> manifestDigests,
            Map<String, String> expectedPins,
            boolean hasRootfsSeed) {
        return evaluateProfilePreflight(
                profile,
                hostPageSize,
                nativeLibDir,
                manifestDigests,
                expectedPins,
                hasRootfsSeed,
                true,
                true);
    }

    /** Pure-JVM profile preflight check with explicit seed requirement and channel gate. */
    public static ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight evaluateProfilePreflight(
            UmlDistroCapabilityCatalog.KernelProfile profile,
            int hostPageSize,
            File nativeLibDir,
            Map<String, String> manifestDigests,
            Map<String, String> expectedPins,
            boolean hasRootfsSeed,
            boolean requireRootfsSeed,
            boolean isolatedQaChannelAllowed) {
        Objects.requireNonNull(profile, "profile");
        if (hostPageSize <= 0) return unknownPageSize(hostPageSize);
        if (hostPageSize != 4096 && hostPageSize != 16384) {
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNSUPPORTED_HOST_PAGE_SIZE,
                    hostPageSize,
                    0L,
                    "不支持的宿主页大小：" + hostPageSize + " B");
        }
        if (!allowsHostPageSize(hostPageSize, isolatedQaChannelAllowed)) {
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNSUPPORTED_HOST_PAGE_SIZE,
                    hostPageSize,
                    0L,
                    "[" + UmlKernelPayloadContract.FailureCode.PROFILE_MISMATCH
                            + "] UML 在公开版仅开放 4 KB 物理设备，当前宿主页（"
                            + (hostPageSize / 1024) + " KB）尚未通过真机验证");
        }
        UmlKernelAssets.ProfileVerificationResult result = UmlKernelAssets.verifyProfilePayload(
                profile, nativeLibDir, manifestDigests, expectedPins);
        if (!result.ok()) {
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.ASSETS_MISSING,
                    hostPageSize,
                    0L,
                    "[" + result.failureCode() + "] " + result.detail());
        }
        if (requireRootfsSeed && !hasRootfsSeed) {
            return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.ASSETS_MISSING,
                    hostPageSize,
                    0L,
                    "[" + UmlKernelPayloadContract.FailureCode.MISSING_PAYLOAD + "] 缺少目标根盘种子");
        }
        UmlKernelPayloadContract.ProfileDescriptor desc =
                UmlKernelPayloadContract.descriptorFor(profile);
        return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
                hostPageSize,
                0L,
                "独立 UML " + desc.profileId() + " 载荷与 " + (hostPageSize / 1024) + " KB 宿主页预检通过");
    }

    private static Map<String, String> readAssetManifest(Context context, String assetName) {
        try (InputStream in = context.getAssets().open(assetName)) {
            return UmlKernelAssets.readManifest(in);
        } catch (Exception ignored) {
            return Map.of();
        }
    }
}
