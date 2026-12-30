package io.github.nyzeep.orchestella;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;
import io.github.nyzeep.orchestella.audio.StreamConnection;
import io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuRuntimeReceipt;
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.BridgeControl;
import io.github.nyzeep.orchestella.runtime.contract.BridgeHandshake;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.DisplayControl;
import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import io.github.nyzeep.orchestella.runtime.contract.SessionCapabilities;
import io.github.nyzeep.orchestella.runtime.contract.StorageContract;
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig;
import io.github.nyzeep.orchestella.runtime.contract.display.RfbDisplayChannel;
import io.github.nyzeep.orchestella.runtime.engineuml.CpioNewcToolExtractor;
import io.github.nyzeep.orchestella.runtime.engineuml.GuestFeatureBundleExtractor;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlBootPlan;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlBootPlanResolver;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlComponentVolume;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroRuntimeProfile;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlEphemeralRootFixture;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGuestComponentUpgrader;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuBackendSupervisor;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuCapabilityAdapter;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuEndpointLayout;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuPreflightResult;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuProcessFactory;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuQuotaPolicy;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceBudget;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlKernelPayloadContract;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlLaunchSpec;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlNetworkProfile;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlProcessFactory;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlProcessHandle;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlReadinessTracker;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlRootReservationRegistry;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlRuntimeSupervisor;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlShmDisplayChannel;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlShmDisplayLayout;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlShmRingFormat;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlVolumeInspector;
import io.github.nyzeep.orchestella.runtime.instance.GatewaySlotArbiter;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle;
import io.github.nyzeep.orchestella.runtime.instance.UmlComponentStorage;
import io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry;
import io.github.nyzeep.orchestella.runtime.network.download.ResilientDownloadEngine;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Isolated standalone User-Mode Linux launcher for QA end-to-end verification (W3-01 / W3-02).
 *
 * <p>Supports persistent per-instance ext4 {@code ubd0} root volumes assembled atomically on
 * first boot via {@link UmlInstanceRootfsProvisioner} (reusing {@link UmlRootfsProvisioner}'s
 * verified Alpine input as a read-only seed), while retaining compatibility with the W3-01
 * disposable HOSTFS constructor for legacy contract tests. Never alters
 * {@link UmlFaceLauncher}, {@link UmlFaceRideAlong}, QEMU, or AVF;
 * host-memory admission reads {@link UmlFaceStatusRegistry#runningMemMb()}
 * strictly as read-only input.
 */
public final class UmlInstanceLauncher implements InstanceStrategyLauncher.UserModeKernelLaunch {
    private static final String TAG = "OrchestellaUmlLauncher";
    static final String ALPINE_MINIROOTFS_RESOURCE = UmlKernelAssets.FastProfile.ROOTFS_TAR;
    static final String KERNEL_LIBRARY_NAME = "libuml_kernel.so";
    static final String STUB_LIBRARY_NAME = "libuml_stub.so";
    static final String DEFAULT_QA_HOSTNAME = "qa-uml-alpine";
    static final String DEFAULT_DEBIAN_QA_HOSTNAME = "qa-uml-debian";
    static final String DEFAULT_UBUNTU_QA_HOSTNAME = "qa-uml-ubuntu";
    static final int INITIAL_PTY_COLUMNS = 80;
    static final int INITIAL_PTY_ROWS = 24;
    static final long DEFAULT_STOP_GRACE_MS = 1_000L;
    static final long DEFAULT_TERMINATE_GRACE_MS = 2_000L;
    static final long DEFAULT_CLOSE_GRACE_MS = 2_000L;
    private static final String QEMU_BASE_INITRAMFS_RESOURCE = "initramfs.cpio.gz";
    private static final long SYSTEMD_POWEROFF_WAIT_MS = 8_000L;
    private static final Set<String> PROVISION_TOOLCHAIN_ENTRIES =
            Set.of("sbin/mkfs.ext4", "etc/mke2fs.conf", "bin/busybox", "opt/droidlayer/guest-agent");
    private static final Set<String> PROVISION_TOOLCHAIN_EXECS =
            Set.of("sbin/mkfs.ext4", "bin/busybox", "opt/droidlayer/guest-agent");

    @FunctionalInterface
    interface ExecutableResolver {
        String resolve(String libraryName) throws IOException;
    }

    @FunctionalInterface
    interface SeedInputSupplier {
        UmlInstanceRootfsProvisioner.SeedInput supply(
                InstanceStrategyLauncher.LaunchParameters parameters, String distroId)
                throws IOException;
    }

    /** Evaluates profile payload integrity for standalone UML launches. */
    @FunctionalInterface
    public interface ProfilePreflightEvaluator {
        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight evaluate(
                UmlDistroCapabilityCatalog.KernelProfile profile,
                String distroId,
                boolean requireRootfsSeed);
    }

    /** Evaluates pre-launch UML GPU acceleration eligibility (QA channel, profile, host Vulkan). */
    @FunctionalInterface
    public interface UmlGpuPreLaunchEvaluator {
        UmlGpuCapabilityEvaluator.Assessment evaluate(
                boolean qaChannelEnabled,
                UmlDistroCapabilityCatalog.KernelProfile kernelProfile);
    }

    /** Optional hook staging QA guest Vulkan ICD assets into one boot-creds directory. */
    @FunctionalInterface
    interface GuestIcdAssetStager {
        void stageIfPresent(Path bootCredsDir) throws IOException;
    }

    /** Refusal raised before launch mutations when channel, profile, or persisted config conflicts. */
    public static final class UmlLaunchAdmissionException extends IllegalStateException {
        private static final long serialVersionUID = 1L;
        private final UmlBootPlan bootPlan;

        public UmlLaunchAdmissionException(UmlBootPlan bootPlan) {
            super(formatBootPlanMessage(Objects.requireNonNull(bootPlan, "bootPlan")));
            this.bootPlan = bootPlan;
        }

        public UmlBootPlan bootPlan() {
            return bootPlan;
        }
    }

    /** Refusal raised when an assembled root volume is missing, empty, or corrupted. */
    public static final class UmlVolumeRecoveryException extends IOException {
        private static final long serialVersionUID = 1L;
        private final UmlBootPlan bootPlan;

        public UmlVolumeRecoveryException(UmlBootPlan bootPlan) {
            super(formatBootPlanMessage(Objects.requireNonNull(bootPlan, "bootPlan")));
            this.bootPlan = bootPlan;
        }

        public UmlBootPlan bootPlan() {
            return bootPlan;
        }
    }

    /** Refusal raised when profile payloads or seeds fail integrity checks without fallback. */
    public static final class UmlPayloadVerificationException extends IOException {
        private static final long serialVersionUID = 1L;

        public UmlPayloadVerificationException(String message) {
            super(message);
        }

        public UmlPayloadVerificationException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static String formatBootPlanMessage(UmlBootPlan plan) {
        if (!plan.recoveryGuidance().isBlank()) {
            return plan.detail() + " — " + plan.recoveryGuidance();
        }
        return plan.detail();
    }

    private static final ConcurrentMap<String, RuntimeProcessSupervisor.StopResult>
            LAST_FAILED_CLEANUP = new ConcurrentHashMap<>();

    /** Presentation only. A late console callback can update its own slot, never a later boot. */
    public record ProvisionProgress(UmlInstanceRootfsProvisioner.ProvisionPhase phase, long startedNanos) {}

    private static final ConcurrentMap<String, AtomicReference<ProvisionProgress>> PROVISIONING =
            new ConcurrentHashMap<>();

    public static ProvisionProgress currentProvisionProgress(String instanceId) {
        String generation = InstanceLaunchGuard.generation(instanceId);
        var slot = generation == null ? null : PROVISIONING.get(generation);
        return slot == null ? null : slot.get();
    }

    private static final AtomicBoolean PROCESS_BUDGET_CONFIGURED = new AtomicBoolean(false);
    private static final long UML_GPU_PREFLIGHT_TIMEOUT_MS = 5_000L;
    private static final long UML_GPU_READY_TIMEOUT_MS = 5_000L;
    private static final String GPU_GUEST_ASSET_DIR = "uml-gpu-guest";
    private static final String GPU_GUEST_ICD_SO_NAME = "libvulkan_orchestella.so";
    private static final String GPU_GUEST_ICD_JSON_NAME = "orchestella_icd.json";
    private static final String DISPLAY_SHM_GUEST_ASSET_DIR = "uml-display-guest";
    private static final String DISPLAY_SHM_CAPTURE_BIN_NAME = "orchestella-shm-capture";
    static final String UDP_RELAY_PAYLOAD_NAME = "udp_relay_guest";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final Context context;
    private final ExecutableResolver executableResolver;
    private final File filesDir;
    private final UmlProcessFactory processFactory;
    private final UmlRootReservationRegistry reservationRegistry;
    private final UmlInstanceBudget instanceBudget;
    private final LoopbackEndpointRegistry endpointRegistry;
    private final UmlEphemeralRootFixture.TarSource tarSource;
    private final LongSupplier monotonicNanos;
    private final long stopGraceMs;
    private final long forceWaitMs;
    private final long channelsCloseTimeoutMs;
    private final boolean persistentVolumeMode;
    private final UmlInstanceRootfsProvisioner instanceProvisioner;
    private final SeedInputSupplier seedInputSupplier;
    private final Object instanceWriteLock;
    private final InstanceLifecycle.FileStore instanceStore;
    private final Clock clock;
    private final BooleanSupplier isolatedQaChannelAllowed;
    private final ProfilePreflightEvaluator preflightEvaluator;
    private final UmlGpuPreLaunchEvaluator umlGpuPreLaunchEvaluator;
    private final Supplier<UmlGpuBackendSupervisor.State> umlGpuHostStateSupplier;
    private final UmlGpuProcessFactory umlGpuProcessFactory;
    private final Supplier<UmlGpuQuotaPolicy> umlGpuQuotaPolicySupplier;
    private final BooleanSupplier umlGpuBackendBundledSupplier;
    private final GuestIcdAssetStager guestIcdAssetStager;

    /**
     * Evaluates host pre-launch UML GPU eligibility on Android using QA channel status,
     * {@code full-smp-arm64} profile requirement, verified {@code libuml_vk_host.so} bundle,
     * and isolated subprocess Vulkan preflight (positive results scoped to this runtime and quota).
     */
    public static UmlGpuCapabilityEvaluator.Assessment evaluateHostUmlGpuPreLaunch(
            Context context, UmlDistroCapabilityCatalog.KernelProfile kernelProfile) {
        return evaluateHostUmlGpuPreLaunch(context, BuildConfig.IS_ISOLATED_QA_BUILD, kernelProfile);
    }

    /** Evaluates host pre-launch UML GPU eligibility with explicit QA channel flag. */
    public static UmlGpuCapabilityEvaluator.Assessment evaluateHostUmlGpuPreLaunch(
            Context context,
            boolean qaChannelEnabled,
            UmlDistroCapabilityCatalog.KernelProfile kernelProfile) {
        boolean fullProfile =
                kernelProfile == UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64;
        if (!qaChannelEnabled || !fullProfile || context == null) {
            return UmlGpuCapabilityAdapter.assessPreLaunch(
                    qaChannelEnabled, kernelProfile, false, null);
        }
        Context appContext = context.getApplicationContext();
        String nativeDir =
                appContext.getApplicationInfo() != null
                        ? appContext.getApplicationInfo().nativeLibraryDir
                        : null;
        if (nativeDir == null || nativeDir.isBlank()) {
            return UmlGpuCapabilityAdapter.assessPreLaunch(
                    qaChannelEnabled,
                    kernelProfile,
                    false,
                    UmlGpuPreflightResult.unavailable("nativeLibraryDir is missing"));
        }
        File libDir = new File(nativeDir);
        java.util.Map<String, String> manifestDigests = readGpuBackendManifest(appContext);
        UmlKernelAssets.GpuBackendVerificationResult verification =
                UmlKernelAssets.verifyGpuBackendPayload(
                        libDir, manifestDigests, UmlKernelAssets.GpuBackend.packagedPins());
        if (!verification.ok() || verification.binaryPath() == null) {
            UmlPreflightCache.PROCESS.invalidateGpu();
            return UmlGpuCapabilityAdapter.assessPreLaunch(
                    qaChannelEnabled,
                    kernelProfile,
                    false,
                    UmlGpuPreflightResult.unavailable(verification.detail()));
        }
        String binaryPath = verification.binaryPath();
        UmlGpuPreflightResult preflight = UmlPreflightCache.PROCESS.probe(
                StandaloneUmlPreflightProbe.gpuKey(appContext, binaryPath),
                () -> hostGpuQuota(appContext),
                quota -> runHostVulkanPreflight(appContext, Paths.get(binaryPath), quota));
        return UmlGpuCapabilityAdapter.assessPreLaunch(
                qaChannelEnabled, kernelProfile, true, preflight);
    }

    /**
     * Non-blocking fast path for UI composition: immediately returns fail-closed assessment when
     * QA channel or full profile is absent, or returns cached host Vulkan preflight if already
     * evaluated; otherwise returns {@code null} until background IO probe finishes.
     */
    public static UmlGpuCapabilityEvaluator.Assessment cachedHostUmlGpuPreLaunchOrQuickReject(
            Context context, UmlDistroCapabilityCatalog.KernelProfile kernelProfile) {
        boolean qaChannelEnabled = BuildConfig.IS_ISOLATED_QA_BUILD;
        boolean fullProfile =
                kernelProfile == UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64;
        if (!qaChannelEnabled || !fullProfile) {
            return UmlGpuCapabilityAdapter.assessPreLaunch(
                    qaChannelEnabled, kernelProfile, false, null);
        }
        if (context == null) {
            return null;
        }
        Context appContext = context.getApplicationContext();
        String nativeDir =
                appContext.getApplicationInfo() != null
                        ? appContext.getApplicationInfo().nativeLibraryDir
                        : null;
        if (nativeDir == null || nativeDir.isBlank()) {
            return null;
        }
        String candidatePath =
                new File(nativeDir, UmlKernelAssets.GpuBackend.HOST_LIB_NAME).getAbsolutePath();
        UmlGpuPreflightResult cached = UmlPreflightCache.PROCESS.peek(
                StandaloneUmlPreflightProbe.gpuKey(appContext, candidatePath));
        if (cached == null) {
            return null;
        }
        return UmlGpuCapabilityAdapter.assessPreLaunch(qaChannelEnabled, kernelProfile, true, cached);
    }

    private static java.util.Map<String, String> readGpuBackendManifest(Context appContext) {
        try (InputStream in =
                appContext
                        .getAssets()
                        .open(UmlKernelAssets.GpuBackend.BUNDLED_MANIFEST_FILE_NAME)) {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int read;
            while ((read = in.read(chunk)) >= 0) {
                buffer.write(chunk, 0, read);
            }
            String text = new String(buffer.toByteArray(), StandardCharsets.UTF_8);
            java.util.Map<String, String> digests = new java.util.LinkedHashMap<>();
            for (String line : text.split("\\r?\\n")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                String[] parts = trimmed.split("\\s+", 2);
                if (parts.length == 2) {
                    digests.put(parts[1].trim(), parts[0].trim().toLowerCase(Locale.ROOT));
                }
            }
            return digests;
        } catch (IOException | RuntimeException ignored) {
            return java.util.Collections.emptyMap();
        }
    }

    private static UmlGpuQuotaPolicy hostGpuQuota(Context appContext) {
        HostHardwareProfile profile = HostHardwareDetector.detect(appContext);
        if (profile.isLowMemory()) {
            throw new UmlGpuQuotaPolicy.QuotaViolationException(
                    UmlGpuQuotaPolicy.ViolationCode.BELOW_FLOOR, "当前可用内存不足，请稍后重试 GPU 预检。");
        }
        return UmlGpuQuotaPolicy.forHostRamMb(profile.totalRamMb(), profile.availRamMb());
    }

    private static UmlGpuPreflightResult runHostVulkanPreflight(
            Context appContext, Path hostBinaryPath, UmlGpuQuotaPolicy quotaPolicy) {
        try {
            Path probeRuntimeDir = appContext.getFilesDir().toPath().resolve("uml-gpu-preflight");
            Files.createDirectories(probeRuntimeDir);
            UmlGpuBackendSupervisor supervisor =
                    new UmlGpuBackendSupervisor(UmlGpuProcessFactory.systemDefault(), null);
            return supervisor.preflight(
                    hostBinaryPath,
                    probeRuntimeDir,
                    "host-preflight",
                    "probe",
                    quotaPolicy,
                    UML_GPU_PREFLIGHT_TIMEOUT_MS);
        } catch (IOException | RuntimeException failure) {
            String msg = failure.getMessage();
            return UmlGpuPreflightResult.unavailable(
                    "Host Vulkan preflight failed"
                            + (msg != null && !msg.isBlank() ? ": " + msg : ""));
        }
    }

    /** Configures the process-wide UML memory budget against Android host RAM and ride-along usage. */
    public static void configureProcessBudget(Context context) {
        Objects.requireNonNull(context, "context");
        Context appContext = context.getApplicationContext();
        UmlInstanceBudget.configureDefault(
                () -> {
                    HostHardwareProfile profile = HostHardwareDetector.detect(appContext);
                    return new UmlInstanceBudget.HostMemorySnapshot(
                            profile.totalRamMb(), profile.availRamMb(), profile.isLowMemory());
                },
                UmlFaceStatusRegistry::runningMemMb,
                UmlInstanceBudget.BudgetPolicy.defaults());
        PROCESS_BUDGET_CONFIGURED.set(true);
    }

    public UmlInstanceLauncher(Context context) {
        this(context, null);
    }

    public UmlInstanceLauncher(Context context, InstanceLifecycle.FileStore instanceStore) {
        this(context, instanceStore, true);
    }

    /** Isolated device-smoke entry using the W3-01 disposable root and the production network. */
    static UmlInstanceLauncher forEphemeralQa(Context context) {
        if (!BuildConfig.IS_ISOLATED_QA_BUILD) {
            throw new IllegalStateException("disposable UML boot requires an isolated QA build");
        }
        return new UmlInstanceLauncher(context, null, false);
    }

    private UmlInstanceLauncher(
            Context context, InstanceLifecycle.FileStore instanceStore, boolean persistentVolumeMode) {
        Context appContext = Objects.requireNonNull(context, "context").getApplicationContext();
        if (PROCESS_BUDGET_CONFIGURED.compareAndSet(false, true)) {
            configureProcessBudget(appContext);
        }
        this.context = appContext;
        this.executableResolver = soName -> NativeExecutableStore.ensure(appContext, soName);
        this.filesDir = appContext.getFilesDir();
        this.processFactory = new UmlNativePtyBridge();
        this.reservationRegistry = UmlRootReservationRegistry.defaultRegistry();
        this.instanceBudget = UmlInstanceBudget.defaultBudget();
        this.endpointRegistry = LoopbackEndpointRegistry.defaultRegistry();
        this.tarSource = () -> PackagedAssetStreams.openResource(appContext, ALPINE_MINIROOTFS_RESOURCE);
        this.monotonicNanos = SystemClock::elapsedRealtimeNanos;
        this.stopGraceMs = DEFAULT_STOP_GRACE_MS;
        this.forceWaitMs = UmlRuntimeSupervisor.DEFAULT_FORCE_WAIT_MS;
        this.channelsCloseTimeoutMs = UmlRuntimeSupervisor.DEFAULT_CHANNELS_CLOSE_TIMEOUT_MS;
        this.persistentVolumeMode = persistentVolumeMode;
        this.clock = Clock.systemUTC();
        this.instanceStore = instanceStore;
        this.instanceWriteLock = instanceStore != null ? instanceStore.stateMonitor() : new Object();
        UmlInstanceRootfsProvisioner.ToolchainStager toolchainStager = stageDir -> {
            try (InputStream initramfs =
                    PackagedAssetStreams.openResource(appContext, QEMU_BASE_INITRAMFS_RESOURCE)) {
                if (initramfs == null) {
                    throw new IOException("base initramfs resource unavailable for mkfs.ext4");
                }
                CpioNewcToolExtractor.extractSelected(
                        initramfs,
                        stageDir,
                        PROVISION_TOOLCHAIN_ENTRIES,
                        PROVISION_TOOLCHAIN_EXECS);
            }
        };
        this.instanceProvisioner = new UmlInstanceRootfsProvisioner(
                this.processFactory,
                this.reservationRegistry,
                toolchainStager,
                new StorageContract.DefaultStorageSpaceChecker(),
                this.clock);
        this.isolatedQaChannelAllowed = () -> BuildConfig.IS_ISOLATED_QA_BUILD;
        this.preflightEvaluator = (profile, distroId, requireRootfsSeed) ->
                StandaloneUmlPreflightProbe.forAndroid(
                                appContext, profile, distroId, requireRootfsSeed)
                        .probe();
        this.umlGpuPreLaunchEvaluator = (qa, profile) ->
                evaluateHostUmlGpuPreLaunch(appContext, qa, profile);
        this.umlGpuHostStateSupplier = null;
        this.umlGpuProcessFactory = UmlGpuProcessFactory.systemDefault();
        this.umlGpuQuotaPolicySupplier = () -> hostGpuQuota(appContext);
        this.umlGpuBackendBundledSupplier = () -> BuildConfig.UML_BUNDLED_GPU_BACKEND;
        this.guestIcdAssetStager = credsDir -> stageOptionalGuestIcdAssets(appContext, credsDir);
        this.seedInputSupplier = (parameters, distroId) ->
                resolveProductionSeed(
                        appContext,
                        filesDir.toPath(),
                        UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                                distroId,
                                resolveDistroVersionOrNull(parameters.rootfsFileName),
                                resolveKernelProfile(parameters)));
    }

    /** Pure-JVM injectable constructor preserving W3-01 disposable HOSTFS contract tests. */
    public UmlInstanceLauncher(
            File nativeLibraryDir,
            File filesDir,
            UmlProcessFactory processFactory,
            UmlRootReservationRegistry reservationRegistry,
            UmlEphemeralRootFixture.TarSource tarSource,
            LongSupplier monotonicNanos,
            long stopGraceMs,
            long forceWaitMs,
            long channelsCloseTimeoutMs) {
        this(
                nativeLibraryDir,
                filesDir,
                processFactory,
                reservationRegistry,
                permissiveJvmBudget(),
                new LoopbackEndpointRegistry(),
                tarSource,
                monotonicNanos,
                stopGraceMs,
                forceWaitMs,
                channelsCloseTimeoutMs);
    }

    /** Pure-JVM injectable constructor for W3-01 disposable HOSTFS contract tests with GPU seams. */
    public UmlInstanceLauncher(
            File nativeLibraryDir,
            File filesDir,
            UmlProcessFactory processFactory,
            UmlRootReservationRegistry reservationRegistry,
            UmlEphemeralRootFixture.TarSource tarSource,
            LongSupplier monotonicNanos,
            long stopGraceMs,
            long forceWaitMs,
            long channelsCloseTimeoutMs,
            UmlGpuPreLaunchEvaluator umlGpuPreLaunchEvaluator,
            Supplier<UmlGpuBackendSupervisor.State> umlGpuHostStateSupplier) {
        this(
                nativeLibraryDir,
                filesDir,
                processFactory,
                reservationRegistry,
                permissiveJvmBudget(),
                new LoopbackEndpointRegistry(),
                tarSource,
                monotonicNanos,
                stopGraceMs,
                forceWaitMs,
                channelsCloseTimeoutMs,
                umlGpuPreLaunchEvaluator,
                umlGpuHostStateSupplier);
    }

    /** Pure-JVM injectable constructor for W3-04 multi-instance disposable HOSTFS tests. */
    public UmlInstanceLauncher(
            File nativeLibraryDir,
            File filesDir,
            UmlProcessFactory processFactory,
            UmlRootReservationRegistry reservationRegistry,
            UmlInstanceBudget instanceBudget,
            LoopbackEndpointRegistry endpointRegistry,
            UmlEphemeralRootFixture.TarSource tarSource,
            LongSupplier monotonicNanos,
            long stopGraceMs,
            long forceWaitMs,
            long channelsCloseTimeoutMs) {
        this(
                nativeLibraryDir,
                filesDir,
                processFactory,
                reservationRegistry,
                instanceBudget,
                endpointRegistry,
                tarSource,
                monotonicNanos,
                stopGraceMs,
                forceWaitMs,
                channelsCloseTimeoutMs,
                null,
                null);
    }

    /** Pure-JVM injectable constructor exercising real UmlGpuBackendSupervisor lifecycle. */
    UmlInstanceLauncher(
            File nativeLibraryDir,
            File filesDir,
            UmlProcessFactory processFactory,
            UmlRootReservationRegistry reservationRegistry,
            UmlInstanceBudget instanceBudget,
            LoopbackEndpointRegistry endpointRegistry,
            UmlEphemeralRootFixture.TarSource tarSource,
            LongSupplier monotonicNanos,
            long stopGraceMs,
            long forceWaitMs,
            long channelsCloseTimeoutMs,
            UmlGpuPreLaunchEvaluator umlGpuPreLaunchEvaluator,
            UmlGpuProcessFactory umlGpuProcessFactory,
            Supplier<UmlGpuQuotaPolicy> umlGpuQuotaPolicySupplier,
            BooleanSupplier umlGpuBackendBundledSupplier,
            GuestIcdAssetStager guestIcdAssetStager) {
        this(
                nativeLibraryDir,
                filesDir,
                processFactory,
                reservationRegistry,
                instanceBudget,
                endpointRegistry,
                tarSource,
                monotonicNanos,
                stopGraceMs,
                forceWaitMs,
                channelsCloseTimeoutMs,
                umlGpuPreLaunchEvaluator,
                null,
                umlGpuProcessFactory,
                umlGpuQuotaPolicySupplier,
                umlGpuBackendBundledSupplier,
                guestIcdAssetStager);
    }

    private UmlInstanceLauncher(
            File nativeLibraryDir,
            File filesDir,
            UmlProcessFactory processFactory,
            UmlRootReservationRegistry reservationRegistry,
            UmlInstanceBudget instanceBudget,
            LoopbackEndpointRegistry endpointRegistry,
            UmlEphemeralRootFixture.TarSource tarSource,
            LongSupplier monotonicNanos,
            long stopGraceMs,
            long forceWaitMs,
            long channelsCloseTimeoutMs,
            UmlGpuPreLaunchEvaluator umlGpuPreLaunchEvaluator,
            Supplier<UmlGpuBackendSupervisor.State> umlGpuHostStateSupplier) {
        this(
                nativeLibraryDir,
                filesDir,
                processFactory,
                reservationRegistry,
                instanceBudget,
                endpointRegistry,
                tarSource,
                monotonicNanos,
                stopGraceMs,
                forceWaitMs,
                channelsCloseTimeoutMs,
                umlGpuPreLaunchEvaluator,
                umlGpuHostStateSupplier,
                null,
                null,
                () -> false,
                null);
    }

    private UmlInstanceLauncher(
            File nativeLibraryDir,
            File filesDir,
            UmlProcessFactory processFactory,
            UmlRootReservationRegistry reservationRegistry,
            UmlInstanceBudget instanceBudget,
            LoopbackEndpointRegistry endpointRegistry,
            UmlEphemeralRootFixture.TarSource tarSource,
            LongSupplier monotonicNanos,
            long stopGraceMs,
            long forceWaitMs,
            long channelsCloseTimeoutMs,
            UmlGpuPreLaunchEvaluator umlGpuPreLaunchEvaluator,
            Supplier<UmlGpuBackendSupervisor.State> umlGpuHostStateSupplier,
            UmlGpuProcessFactory umlGpuProcessFactory,
            Supplier<UmlGpuQuotaPolicy> umlGpuQuotaPolicySupplier,
            BooleanSupplier umlGpuBackendBundledSupplier,
            GuestIcdAssetStager guestIcdAssetStager) {
        Objects.requireNonNull(nativeLibraryDir, "nativeLibraryDir");
        this.context = null;
        this.executableResolver = soName -> new File(nativeLibraryDir, soName).getAbsolutePath();
        this.filesDir = Objects.requireNonNull(filesDir, "filesDir");
        this.processFactory = Objects.requireNonNull(processFactory, "processFactory");
        this.reservationRegistry = Objects.requireNonNull(reservationRegistry, "reservationRegistry");
        this.instanceBudget = Objects.requireNonNull(instanceBudget, "instanceBudget");
        this.endpointRegistry = Objects.requireNonNull(endpointRegistry, "endpointRegistry");
        this.tarSource = Objects.requireNonNull(tarSource, "tarSource");
        this.monotonicNanos = Objects.requireNonNull(monotonicNanos, "monotonicNanos");
        this.stopGraceMs = Math.max(0L, stopGraceMs);
        this.forceWaitMs = Math.max(0L, forceWaitMs);
        this.channelsCloseTimeoutMs = Math.max(0L, channelsCloseTimeoutMs);
        this.persistentVolumeMode = false;
        this.instanceProvisioner = null;
        this.seedInputSupplier = null;
        this.instanceWriteLock = new Object();
        this.instanceStore = null;
        this.clock = Clock.systemUTC();
        this.isolatedQaChannelAllowed = () -> true;
        this.preflightEvaluator = null;
        this.umlGpuPreLaunchEvaluator = umlGpuPreLaunchEvaluator;
        this.umlGpuHostStateSupplier = umlGpuHostStateSupplier;
        this.umlGpuProcessFactory = umlGpuProcessFactory;
        this.umlGpuQuotaPolicySupplier = umlGpuQuotaPolicySupplier;
        this.umlGpuBackendBundledSupplier =
                umlGpuBackendBundledSupplier != null ? umlGpuBackendBundledSupplier : () -> false;
        this.guestIcdAssetStager = guestIcdAssetStager;
    }

    /** Pure-JVM injectable constructor for W3-02 persistent ext4 ubd0 contract tests. */
    public UmlInstanceLauncher(
            File nativeLibraryDir,
            File filesDir,
            UmlProcessFactory processFactory,
            UmlRootReservationRegistry reservationRegistry,
            UmlInstanceRootfsProvisioner instanceProvisioner,
            SeedInputSupplier seedInputSupplier,
            Object instanceWriteLock,
            InstanceLifecycle.FileStore instanceStore,
            Clock clock,
            LongSupplier monotonicNanos,
            long stopGraceMs,
            long forceWaitMs,
            long channelsCloseTimeoutMs) {
        this(
                nativeLibraryDir,
                filesDir,
                processFactory,
                reservationRegistry,
                permissiveJvmBudget(),
                new LoopbackEndpointRegistry(),
                instanceProvisioner,
                seedInputSupplier,
                instanceWriteLock,
                instanceStore,
                clock,
                monotonicNanos,
                stopGraceMs,
                forceWaitMs,
                channelsCloseTimeoutMs);
    }

    /** Pure-JVM injectable constructor for W3-04 multi-instance persistent ext4 tests. */
    public UmlInstanceLauncher(
            File nativeLibraryDir,
            File filesDir,
            UmlProcessFactory processFactory,
            UmlRootReservationRegistry reservationRegistry,
            UmlInstanceBudget instanceBudget,
            LoopbackEndpointRegistry endpointRegistry,
            UmlInstanceRootfsProvisioner instanceProvisioner,
            SeedInputSupplier seedInputSupplier,
            Object instanceWriteLock,
            InstanceLifecycle.FileStore instanceStore,
            Clock clock,
            LongSupplier monotonicNanos,
            long stopGraceMs,
            long forceWaitMs,
            long channelsCloseTimeoutMs) {
        this(
                nativeLibraryDir,
                filesDir,
                processFactory,
                reservationRegistry,
                instanceBudget,
                endpointRegistry,
                instanceProvisioner,
                seedInputSupplier,
                instanceWriteLock,
                instanceStore,
                clock,
                monotonicNanos,
                stopGraceMs,
                forceWaitMs,
                channelsCloseTimeoutMs,
                () -> true,
                null);
    }

    /** Pure-JVM injectable constructor with explicit channel gate and profile preflight evaluator. */
    public UmlInstanceLauncher(
            File nativeLibraryDir,
            File filesDir,
            UmlProcessFactory processFactory,
            UmlRootReservationRegistry reservationRegistry,
            UmlInstanceBudget instanceBudget,
            LoopbackEndpointRegistry endpointRegistry,
            UmlInstanceRootfsProvisioner instanceProvisioner,
            SeedInputSupplier seedInputSupplier,
            Object instanceWriteLock,
            InstanceLifecycle.FileStore instanceStore,
            Clock clock,
            LongSupplier monotonicNanos,
            long stopGraceMs,
            long forceWaitMs,
            long channelsCloseTimeoutMs,
            BooleanSupplier isolatedQaChannelAllowed,
            ProfilePreflightEvaluator preflightEvaluator) {
        this(
                nativeLibraryDir,
                filesDir,
                processFactory,
                reservationRegistry,
                instanceBudget,
                endpointRegistry,
                instanceProvisioner,
                seedInputSupplier,
                instanceWriteLock,
                instanceStore,
                clock,
                monotonicNanos,
                stopGraceMs,
                forceWaitMs,
                channelsCloseTimeoutMs,
                isolatedQaChannelAllowed,
                preflightEvaluator,
                null,
                null);
    }

    /** Pure-JVM injectable constructor with explicit channel gate, preflight, and GPU seams. */
    public UmlInstanceLauncher(
            File nativeLibraryDir,
            File filesDir,
            UmlProcessFactory processFactory,
            UmlRootReservationRegistry reservationRegistry,
            UmlInstanceBudget instanceBudget,
            LoopbackEndpointRegistry endpointRegistry,
            UmlInstanceRootfsProvisioner instanceProvisioner,
            SeedInputSupplier seedInputSupplier,
            Object instanceWriteLock,
            InstanceLifecycle.FileStore instanceStore,
            Clock clock,
            LongSupplier monotonicNanos,
            long stopGraceMs,
            long forceWaitMs,
            long channelsCloseTimeoutMs,
            BooleanSupplier isolatedQaChannelAllowed,
            ProfilePreflightEvaluator preflightEvaluator,
            UmlGpuPreLaunchEvaluator umlGpuPreLaunchEvaluator,
            Supplier<UmlGpuBackendSupervisor.State> umlGpuHostStateSupplier) {
        Objects.requireNonNull(nativeLibraryDir, "nativeLibraryDir");
        this.context = null;
        this.executableResolver = soName -> new File(nativeLibraryDir, soName).getAbsolutePath();
        this.filesDir = Objects.requireNonNull(filesDir, "filesDir");
        this.processFactory = Objects.requireNonNull(processFactory, "processFactory");
        this.reservationRegistry = Objects.requireNonNull(reservationRegistry, "reservationRegistry");
        this.instanceBudget = Objects.requireNonNull(instanceBudget, "instanceBudget");
        this.endpointRegistry = Objects.requireNonNull(endpointRegistry, "endpointRegistry");
        this.tarSource = null;
        this.monotonicNanos = Objects.requireNonNull(monotonicNanos, "monotonicNanos");
        this.stopGraceMs = Math.max(0L, stopGraceMs);
        this.forceWaitMs = Math.max(0L, forceWaitMs);
        this.channelsCloseTimeoutMs = Math.max(0L, channelsCloseTimeoutMs);
        this.persistentVolumeMode = true;
        this.instanceProvisioner = Objects.requireNonNull(instanceProvisioner, "instanceProvisioner");
        this.seedInputSupplier = Objects.requireNonNull(seedInputSupplier, "seedInputSupplier");
        this.instanceWriteLock = instanceWriteLock != null ? instanceWriteLock : new Object();
        this.instanceStore = instanceStore;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.isolatedQaChannelAllowed =
                Objects.requireNonNull(isolatedQaChannelAllowed, "isolatedQaChannelAllowed");
        this.preflightEvaluator = preflightEvaluator;
        this.umlGpuPreLaunchEvaluator = umlGpuPreLaunchEvaluator;
        this.umlGpuHostStateSupplier = umlGpuHostStateSupplier;
        this.umlGpuProcessFactory = null;
        this.umlGpuQuotaPolicySupplier = null;
        this.umlGpuBackendBundledSupplier = () -> false;
        this.guestIcdAssetStager = null;
    }

    private UmlGpuCapabilityEvaluator.Assessment evaluateUmlGpuPreLaunch(
            boolean qaChannelEnabled, UmlDistroCapabilityCatalog.KernelProfile kernelProfile) {
        if (umlGpuPreLaunchEvaluator != null) {
            UmlGpuCapabilityEvaluator.Assessment assessed =
                    umlGpuPreLaunchEvaluator.evaluate(qaChannelEnabled, kernelProfile);
            if (assessed != null) {
                return assessed;
            }
        }
        return UmlGpuCapabilityAdapter.assessPreLaunch(qaChannelEnabled, kernelProfile, false, null);
    }

    private record GpuBootCreds(String authTokenHex, int listenPort, String probeJson) {}

    private record StartedGpuBackend(
            UmlGpuBackendSupervisor.State state,
            UmlGpuBackendSupervisor supervisor,
            LoopbackEndpointRegistry.EndpointLease portLease,
            int listenPort,
            long daemonPid,
            String authTokenHex,
            Path hostfsDir,
            String probeJson,
            UmlGpuCapabilityEvaluator.Assessment verifiedAssessment,
            HostCompositorBridge compositorBridge) {
        UmlGpuCapabilityEvaluator.Assessment assessmentOr(UmlGpuCapabilityEvaluator.Assessment initial) {
            return verifiedAssessment != null ? verifiedAssessment : initial;
        }

        static StartedGpuBackend inactive(UmlGpuBackendSupervisor.State state) {
            return new StartedGpuBackend(
                    state != null ? state : UmlGpuBackendSupervisor.State.UNAVAILABLE,
                    null,
                    null,
                    0,
                    -1L,
                    null,
                    null,
                    null,
                    null,
                    null);
        }
    }

    private StartedGpuBackend startHostGpuBackendIfEligible(
            String instanceId,
            String generation,
            Path runtimeDir,
            UmlGpuCapabilityEvaluator.Assessment preLaunch,
            boolean userGpuEnabled,
            AtomicReference<Session> liveSessionRef) {
        if (umlGpuHostStateSupplier != null) {
            UmlGpuBackendSupervisor.State supplied = umlGpuHostStateSupplier.get();
            return StartedGpuBackend.inactive(
                    supplied != null ? supplied : UmlGpuBackendSupervisor.State.UNAVAILABLE);
        }
        if (!userGpuEnabled || preLaunch == null || !preLaunch.available()) {
            return StartedGpuBackend.inactive(UmlGpuBackendSupervisor.State.UNAVAILABLE);
        }
        if (!umlGpuBackendBundledSupplier.getAsBoolean() || umlGpuProcessFactory == null) {
            return StartedGpuBackend.inactive(UmlGpuBackendSupervisor.State.UNAVAILABLE);
        }

        final Path hostBinaryPath;
        final UmlPreflightCache.Gpu gpuKey;
        if (context != null) {
            String nativeDir =
                    context.getApplicationInfo() != null
                            ? context.getApplicationInfo().nativeLibraryDir
                            : null;
            if (nativeDir == null || nativeDir.isBlank()) {
                return StartedGpuBackend.inactive(UmlGpuBackendSupervisor.State.UNAVAILABLE);
            }
            File libDir = new File(nativeDir);
            java.util.Map<String, String> manifestDigests = readGpuBackendManifest(context);
            UmlKernelAssets.GpuBackendVerificationResult verification =
                    UmlKernelAssets.verifyGpuBackendPayload(
                            libDir, manifestDigests, UmlKernelAssets.GpuBackend.packagedPins());
            if (!verification.ok() || verification.binaryPath() == null) {
                UmlPreflightCache.PROCESS.invalidateGpu();
                Log.w(TAG, "uml-gpu-host-unverified: " + verification.detail());
                return StartedGpuBackend.inactive(UmlGpuBackendSupervisor.State.UNAVAILABLE);
            }
            hostBinaryPath = Paths.get(verification.binaryPath());
            gpuKey = StandaloneUmlPreflightProbe.gpuKey(context, verification.binaryPath());
        } else {
            gpuKey = null;
            try {
                String resolved = executableResolver.resolve(UmlKernelAssets.GpuBackend.HOST_LIB_NAME);
                if (resolved == null || !Files.isRegularFile(Paths.get(resolved))) {
                    return StartedGpuBackend.inactive(UmlGpuBackendSupervisor.State.UNAVAILABLE);
                }
                hostBinaryPath = Paths.get(resolved);
            } catch (IOException | RuntimeException missing) {
                return StartedGpuBackend.inactive(UmlGpuBackendSupervisor.State.UNAVAILABLE);
            }
        }

        final UmlGpuQuotaPolicy quotaPolicy;
        try {
            quotaPolicy = umlGpuQuotaPolicySupplier != null ? umlGpuQuotaPolicySupplier.get() : null;
            if (quotaPolicy == null) {
                if (gpuKey != null) UmlPreflightCache.PROCESS.invalidateGpu();
                return StartedGpuBackend.inactive(UmlGpuBackendSupervisor.State.FALLBACK);
            }
        } catch (UmlGpuQuotaPolicy.QuotaViolationException quotaBelowFloor) {
            if (gpuKey != null) UmlPreflightCache.PROCESS.invalidateGpu();
            logWarnSafe("uml-gpu-quota-fallback: " + quotaBelowFloor.getMessage());
            return StartedGpuBackend.inactive(UmlGpuBackendSupervisor.State.FALLBACK);
        } catch (RuntimeException quotaFailure) {
            if (gpuKey != null) UmlPreflightCache.PROCESS.invalidateGpu();
            logWarnSafe("uml-gpu-quota-error: " + quotaFailure.getMessage());
            return StartedGpuBackend.inactive(UmlGpuBackendSupervisor.State.FALLBACK);
        }

        final LoopbackEndpointRegistry.EndpointLease portLease;
        try {
            portLease = acquireGpuPortLease(instanceId, generation);
        } catch (IOException leaseFailure) {
            logWarnSafe("uml-gpu-port-lease-failed: " + leaseFailure.getMessage());
            return StartedGpuBackend.inactive(UmlGpuBackendSupervisor.State.FALLBACK);
        }

        String tokenHex = generateGpuAuthTokenHex();
        UmlGpuBackendSupervisor.DiagnosticListener diagListener = event -> {
            if (event != null && event.state() == UmlGpuBackendSupervisor.State.FALLBACK) {
                Session active = liveSessionRef.get();
                if (active != null) {
                    active.onHostGpuSupervisorFallback(event);
                }
            }
        };
        UmlGpuBackendSupervisor supervisor =
                new UmlGpuBackendSupervisor(umlGpuProcessFactory, diagListener);
        HostCompositorBridge compositorBridge = null;
        try {
            Function<UmlGpuQuotaPolicy, UmlGpuPreflightResult> probe = quota -> supervisor.preflight(
                    hostBinaryPath, runtimeDir, instanceId, generation, quota, UML_GPU_PREFLIGHT_TIMEOUT_MS);
            // A changed quota replaces the previous observation, including when re-probing fails.
            UmlGpuPreflightResult effectivePreflight = gpuKey == null
                    ? UmlPreflightCache.validateGpu(probe.apply(quotaPolicy), quotaPolicy)
                    : UmlPreflightCache.PROCESS.probe(gpuKey, () -> quotaPolicy, probe);
            Path compositeSocketPath = null;
            if (effectivePreflight.available() && HostCompositorBridge.isNativeAvailable()) {
                Path cacheDir = context != null ? context.getCacheDir().toPath() : null;
                try {
                    UmlGpuEndpointLayout.EndpointPaths resolved =
                            UmlGpuEndpointLayout.resolve(runtimeDir, cacheDir, instanceId, generation);
                    Path sock = resolved.compositeSocketFile();
                    if (sock != null) {
                        Path sockParent = sock.getParent();
                        if (sockParent != null) {
                            Files.createDirectories(sockParent);
                            applyDirModeBestEffort(sockParent, 0700);
                        }
                        HostCompositorBridge candidateBridge = new HostCompositorBridge();
                        if (candidateBridge.startSocket(sock, tokenHex)) {
                            compositorBridge = candidateBridge;
                            compositeSocketPath = sock;
                        } else {
                            candidateBridge.close();
                        }
                    }
                } catch (IOException | RuntimeException ignored) {
                    if (compositorBridge != null) {
                        compositorBridge.close();
                        compositorBridge = null;
                    }
                    compositeSocketPath = null;
                }
            }
            UmlGpuBackendSupervisor.StartRequest startRequest =
                    new UmlGpuBackendSupervisor.StartRequest(
                            instanceId,
                            generation,
                            runtimeDir,
                            hostBinaryPath,
                            portLease.hostPort(),
                            tokenHex,
                            quotaPolicy,
                            true,
                            UML_GPU_READY_TIMEOUT_MS,
                            UML_GPU_PREFLIGHT_TIMEOUT_MS,
                            compositeSocketPath);
            UmlGpuBackendSupervisor.StartOutcome outcome =
                    supervisor.start(startRequest, effectivePreflight);
            if (outcome.state() == UmlGpuBackendSupervisor.State.RUNNING
                    && outcome.endpointPaths() != null) {
                // Only the accepted record can describe the running backend. A raw probe file
                // may advertise a tier higher than the one allowed by the loader and device.
                var verified = outcome.preflight();
                return new StartedGpuBackend(
                        UmlGpuBackendSupervisor.State.RUNNING,
                        supervisor,
                        portLease,
                        portLease.hostPort(),
                        outcome.daemonPid(),
                        tokenHex,
                        outcome.endpointPaths().hostfsDir(),
                        serializeGpuPreflightJson(verified),
                        UmlGpuCapabilityAdapter.assessPreLaunch(true, true, true, verified),
                        compositorBridge);
            }
            if (compositorBridge != null) {
                compositorBridge.close();
            }
            logWarnSafe("uml-gpu-supervisor-fallback state=" + outcome.state()
                    + " reason=" + outcome.diagnosticReason());
            supervisor.stop(UmlGpuBackendSupervisor.DEFAULT_FORCE_WAIT_MS);
            if (supervisor.residualProcessCount() == 0) {
                endpointRegistry.release(portLease);
            }
            UmlGpuBackendSupervisor.State fallbackState =
                    outcome.state() == UmlGpuBackendSupervisor.State.UNAVAILABLE
                            ? UmlGpuBackendSupervisor.State.UNAVAILABLE
                            : UmlGpuBackendSupervisor.State.FALLBACK;
            return StartedGpuBackend.inactive(fallbackState);
        } catch (RuntimeException startFailure) {
            if (compositorBridge != null) {
                compositorBridge.close();
            }
            logWarnSafe("uml-gpu-supervisor-start-failed: " + startFailure.getMessage());
            try {
                supervisor.stop(UmlGpuBackendSupervisor.DEFAULT_FORCE_WAIT_MS);
            } catch (RuntimeException ignored) {
            }
            if (supervisor.residualProcessCount() == 0) {
                endpointRegistry.release(portLease);
            }
            return StartedGpuBackend.inactive(UmlGpuBackendSupervisor.State.FALLBACK);
        }
    }

    private LoopbackEndpointRegistry.EndpointLease acquireGpuPortLease(
            String instanceId, String generation) throws IOException {
        for (int attempt = 0; attempt < 16; attempt++) {
            int port;
            try (ServerSocket pickPort = new ServerSocket()) {
                pickPort.bind(new InetSocketAddress(PortForwardingRule.LOOPBACK_ADDRESS, 0));
                port = pickPort.getLocalPort();
            }
            if (!PortForwardingRule.isReservedHostPort(port)
                    && (port < GatewaySlotArbiter.PORT_BASE
                            || port >= GatewaySlotArbiter.PORT_BASE + GatewaySlotArbiter.PORT_SLOTS)) {
                try {
                    return endpointRegistry.acquire(
                            PortForwardingRule.LOOPBACK_ADDRESS,
                            port,
                            instanceId,
                            generation,
                            "uml-gpu-host");
                } catch (IOException ownedElsewhere) {
                    // Retry with another ephemeral loopback port.
                }
            }
        }
        throw new IOException("no unreserved local loopback port available for GPU host service");
    }

    private static String generateGpuAuthTokenHex() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return StorageContract.bytesToHex(bytes);
    }

    static String serializeGpuPreflightJson(UmlGpuPreflightResult preflight) {
        if (preflight == null) {
            return "{\"available\":false,\"tier\":\"unavailable\",\"hardware_accelerated\":false}\n";
        }
        boolean hwAccel = preflight.available() && preflight.tier().isHardwareAccelerated();
        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        sb.append("\"available\":").append(preflight.available()).append(',');
        sb.append("\"tier\":\"").append(escapeJson(preflight.tier().wireValue())).append("\",");
        sb.append("\"deviceName\":\"").append(escapeJson(preflight.deviceName())).append("\",");
        sb.append("\"instanceApiVersion\":\"")
                .append(escapeJson(preflight.instanceApiVersion()))
                .append("\",");
        sb.append("\"deviceApiVersion\":\"")
                .append(escapeJson(preflight.deviceApiVersion()))
                .append("\",");
        sb.append("\"deviceType\":\"").append(escapeJson(preflight.deviceType())).append("\",");
        sb.append("\"quotaBytes\":").append(preflight.quotaBytes()).append(',');
        sb.append("\"probeLatencyMs\":").append(preflight.probeLatencyMs()).append(',');
        sb.append("\"renderSmokePassed\":").append(preflight.renderSmokePassed()).append(',');
        sb.append("\"hardware_accelerated\":").append(hwAccel).append(',');
        sb.append("\"diagnosticReason\":\"")
                .append(escapeJson(preflight.diagnosticReason()))
                .append("\"");
        sb.append("}\n");
        return sb.toString();
    }

    private static String escapeJson(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length() + 8);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    private static void stageOptionalGuestIcdAssets(Context appContext, Path bootCredsDir) {
        if (appContext == null || bootCredsDir == null) {
            return;
        }
        String soAsset = GPU_GUEST_ASSET_DIR + "/" + GPU_GUEST_ICD_SO_NAME;
        String jsonAsset = GPU_GUEST_ASSET_DIR + "/" + GPU_GUEST_ICD_JSON_NAME;
        try (InputStream soIn = appContext.getAssets().open(soAsset);
                InputStream jsonIn = appContext.getAssets().open(jsonAsset)) {
            Path soTarget = bootCredsDir.resolve(GPU_GUEST_ICD_SO_NAME);
            copyStreamToFile(soIn, soTarget, 0755);
            Path jsonTarget = bootCredsDir.resolve(GPU_GUEST_ICD_JSON_NAME);
            copyStreamToFile(jsonIn, jsonTarget, 0644);
        } catch (IOException absent) {
            // Optional QA guest ICD assets are absent in standard or host-only APKs.
        }
    }

    private static void stageOptionalGuestDisplayShmAssets(Context appContext, Path bootCredsDir) {
        if (appContext == null || bootCredsDir == null) {
            return;
        }
        String binAsset = DISPLAY_SHM_GUEST_ASSET_DIR + "/" + DISPLAY_SHM_CAPTURE_BIN_NAME;
        try (InputStream binIn = appContext.getAssets().open(binAsset)) {
            Path binTarget = bootCredsDir.resolve(DISPLAY_SHM_CAPTURE_BIN_NAME);
            copyStreamToFile(binIn, binTarget, 0755);
        } catch (IOException absent) {
            // Optional guest SHM capturer absent: UmlDisplaySession falls back cleanly to ZRLE.
        }
        if (BuildConfig.IS_ISOLATED_QA_BUILD && BuildConfig.UML_BUNDLED_GPU_BACKEND) {
            Path launcher = bootCredsDir.resolve("wl-vk");
            try (InputStream in = appContext.getAssets().open(DISPLAY_SHM_GUEST_ASSET_DIR + "/wl-vk")) {
                Files.copy(in, launcher);
            } catch (IOException absent) {
                // Never expose a partial program on the boot hostfs.
                try { Files.deleteIfExists(launcher); } catch (IOException ignored) { }
            }
        }
    }

    private static boolean isUserUmlDisplayShmEnabled(Context appContext) {
        if (appContext == null) {
            return true;
        }
        try {
            return new SettingsManager(appContext).isUmlDisplayShmEnabled();
        } catch (RuntimeException ignored) {
            return true;
        }
    }

    private static void copyStreamToFile(InputStream in, Path target, int mode) throws IOException {
        try (OutputStream out = Files.newOutputStream(
                target,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    out.write(buf, 0, n);
                }
            }
        }
        target.toFile().setReadable(true, false);
        if ((mode & 0100) != 0) {
            target.toFile().setExecutable(true, false);
        }
        applyFileModeBestEffort(target, mode);
    }

    private static void logWarnSafe(String message) {
        try {
            Log.w(TAG, message);
        } catch (RuntimeException ignored) {
            // Plain JVM unit tests use the unmocked android.jar Log stub.
        }
    }

    private static UmlInstanceBudget permissiveJvmBudget() {
        return new UmlInstanceBudget(
                () -> new UmlInstanceBudget.HostMemorySnapshot(65536, 65536, false),
                () -> 0,
                UmlInstanceBudget.BudgetPolicy.defaults());
    }

    /**
     * Consumes the cleanup outcome of the most recent failed launch for {@code instanceId},
     * or {@code null} when none was recorded.
     */
    public static RuntimeProcessSupervisor.StopResult takeLastCleanupResult(String instanceId) {
        return instanceId == null ? null : LAST_FAILED_CLEANUP.remove(instanceId);
    }

    /**
     * Verifies that all process-wide standalone UML leases (root reservation, host RAM budget,
     * and loopback forwarding endpoints) have been released for {@code instanceId}.
     */
    public static boolean areLeasesReleased(String instanceId, Path rootVolume) {
        boolean rootBusy = rootVolume != null
                && UmlRootReservationRegistry.defaultRegistry().isReserved(rootVolume);
        boolean memBusy = instanceId != null
                && UmlInstanceBudget.defaultBudget().hasActiveLease(instanceId);
        boolean portBusy = instanceId != null
                && LoopbackEndpointRegistry.defaultRegistry().hasActiveEndpointForInstance(instanceId);
        return !rootBusy && !memBusy && !portBusy;
    }

    @Override
    public ExecutionSession launch(InstanceStrategyLauncher.LaunchParameters parameters)
            throws IOException, InterruptedException {
        Objects.requireNonNull(parameters, "parameters");
        if (parameters.instanceId == null || parameters.instanceId.isBlank()) {
            throw new IllegalArgumentException("instanceId must not be blank");
        }
        if (parameters.instanceRootVolume == null || parameters.instanceRootVolume.isBlank()) {
            throw new IllegalArgumentException("instanceRootVolume must not be blank");
        }
        if (parameters.runtimeDirectory == null || parameters.runtimeDirectory.isBlank()) {
            throw new IllegalArgumentException("runtimeDirectory must not be blank");
        }
        if (!BridgeHandshake.isCanonicalToken(parameters.bridgeToken)) {
            throw new IllegalArgumentException(
                    "bridgeToken must be 64 lowercase hexadecimal characters");
        }

        LAST_FAILED_CLEANUP.remove(parameters.instanceId);

        VmHardwareConfig config =
                parameters.hardwareConfig != null
                        ? parameters.hardwareConfig
                        : VmHardwareConfig.defaultConfig();
        Path runtimeDir = Paths.get(parameters.runtimeDirectory);
        Path rootVolumePath = Paths.get(parameters.instanceRootVolume);
        Files.createDirectories(runtimeDir);

        LaunchTimeline timeline = LaunchTimeline.open(
                runtimeDir,
                parameters.instanceId,
                resolveDistroId(parameters.rootfsFileName),
                config.ramMegabytes(),
                config.cpuCores(),
                monotonicNanos);
        timeline.mark(LaunchTimeline.Stage.LAUNCH_START);

        String generation = resolveGeneration(parameters.instanceId);
        LaunchStageObserver baseStageTrace = context != null
                ? StageTraceProvider.observerForLaunch(context, parameters.instanceId, generation, "uml")
                : new LaunchStageObserver() {};
        baseStageTrace.onGate(ProductionStageRecorder.Stage.LAUNCH_REQUESTED);

        final UmlRootReservationRegistry.Reservation reservation;
        try {
            reservation = reservationRegistry.acquire(rootVolumePath, parameters.instanceId, generation);
        } catch (UmlRootReservationRegistry.RootVolumeBusyException busy) {
            if (Objects.equals(parameters.instanceId, busy.occupyingInstanceId())) {
                LAST_FAILED_CLEANUP.put(
                        parameters.instanceId, RuntimeProcessSupervisor.StopResult.UNCONFIRMED);
            }
            baseStageTrace.onFailure(ProductionStageRecorder.Failure.CREATE_FAILED);
            timeline.finish();
            throw busy;
        }

        UmlReadinessTracker readinessTracker =
                new UmlReadinessTracker(parameters.instanceId, generation);

        Path ephemeralRootDir = null;
        Path bootCredsDir = null;
        Path ephemeralGpuBootCredsDir = null;
        UmlShmDisplayLayout.LayoutPaths displayShmLayout = null;
        UmlProcessHandle spawnedHandle = null;
        ParcelFileDescriptor spawnedNetworkSocket = null;
        UmlPasstNetwork spawnedNetwork = null;
        UmlGpuBackendSupervisor spawnedGpuSupervisor = null;
        LoopbackEndpointRegistry.EndpointLease spawnedGpuPortLease = null;
        UmlInstanceBudget.MemoryLease memoryLease = null;
        Session registeredSession = null;
        boolean retainReservationOnUnconfirmedStop = false;
        AtomicReference<Session> liveSessionRef = new AtomicReference<>();
        try {
            int requestedMemMb = Math.max(UmlLaunchSpec.MIN_MEMORY_MB, config.ramMegabytes());
            memoryLease = instanceBudget.acquire(parameters.instanceId, generation, requestedMemMb);
            baseStageTrace.onGate(ProductionStageRecorder.Stage.INPUTS_BEGIN);
            String requestedDistroId = resolveDistroIdOrNull(parameters.rootfsFileName);
            Files.createDirectories(runtimeDir.resolve("tmp"));

            final UmlLaunchSpec spec;
            final String kernelProfileId;
            boolean privateServices = false;
            final boolean archGuest;
            final UmlGpuCapabilityEvaluator.Assessment umlGpuPreLaunch;
            final StartedGpuBackend startedGpu;
            final boolean userGpuEnabled = config.gpuAccelerationEnabled();
            final boolean allowHostLoopbackForGpu;
            long initialNetworkTimeout = UmlPasstNetwork.START_TIMEOUT_MS;
            UmlPreflightCache.Boot bootKey = null;
            if (persistentVolumeMode) {
                UmlBootPlan plan = resolvePersistentBootPlan(
                        parameters, requestedDistroId, rootVolumePath);
                ResolvedLaunchBinaries binaries = verifyAndResolveBinaries(
                        parameters, plan.runtimeProfile(), plan.requireRootfsSeed());
                if (context != null) {
                    bootKey = StandaloneUmlPreflightProbe.bootKey(context, binaries.runtimeProfile(),
                            StandaloneUmlPreflightProbe.detectHostPageSizeBytes());
                }
                initialNetworkTimeout = UmlPasstNetwork.initialTimeoutMs(
                        binaries.runtimeProfile().distroId(), binaries.runtimeProfile().version(),
                        plan.bootMode() == UmlBootPlan.BootMode.ASSEMBLED_REBOOT);
                kernelProfileId = binaries.runtimeProfile().profileDescriptor().profileId();
                privateServices = GuestFeatureSessionPolicy.privateServices(
                        BuildConfig.IS_ISOLATED_QA_BUILD && BuildConfig.UML_BUNDLED_FULL_PROFILE
                                && "io.github.nyzeep.orchestella.qa.w04".equals(BuildConfig.APPLICATION_ID),
                        binaries.runtimeProfile().distroId(), binaries.runtimeProfile().version(), kernelProfileId);
                archGuest = "arch".equals(binaries.runtimeProfile().distroId());
                UmlDistroCapabilityCatalog.KernelProfile kernelProfile =
                        binaries.runtimeProfile().profileDescriptor().profile();
                // W02·03: single validated CPU selection point — requested (metadata) is
                // resolved against the payload profile and recorded before any argv is built.
                // A null hardwareConfig resolves to VmHardwareConfig.defaultConfig() (2 cores):
                // on the full-smp profile that now emits ncpus=2 where pre-W02·03 launches
                // silently ran 1 vCPU; the timeline records requested=2, resolved=2 so the
                // change stays observable. UP launches still resolve to 1 regardless.
                boolean smpKernel = binaries.runtimeProfile().profileDescriptor().smpCompiled();
                int resolvedVcpus = UmlLaunchSpec.resolveVcpus(smpKernel, config.cpuCores());
                timeline.markResolvedVcpus(resolvedVcpus);

                if (plan.bootMode() == UmlBootPlan.BootMode.FIRST_PROVISION) {
                    timeline.markCredentialsOnly(LaunchTimeline.CredentialsOnlyOutcome.FIRST_PROVISION);
                    long provisionStartNanos = monotonicNanos.getAsLong();
                    UmlInstanceRootfsProvisioner.SeedInput seedInput =
                            seedInputSupplier.supply(parameters, binaries.runtimeProfile().distroId());
                    long requestedBytes = Math.max(
                            StorageContract.MIN_ROOT_VOLUME_BYTES,
                            config.diskCapacityBytes() > 0L
                                    ? config.diskCapacityBytes()
                                    : StorageContract.DEFAULT_ROOT_VOLUME_BYTES);
                    long provisionTimeoutMs = binaries.runtimeProfile().provisionTimeoutMs();
                    UmlInstanceRootfsProvisioner.GuestProvisionSpec guestProvisionSpec = null;
                    if (binaries.runtimeProfile().usesNativeSystemdInit()) {
                        GuestFeatureBundleExtractor.Bundle featureBundle;
                        try (InputStream guestInitStream = context != null
                                ? PackagedAssetStreams.openResource(context, "guest_init")
                                : UmlInstanceLauncher.class.getResourceAsStream("/guest_init")) {
                            if (guestInitStream == null) {
                                throw new IOException("guest-init-unavailable");
                            }
                            featureBundle = GuestFeatureBundleExtractor.extract(guestInitStream);
                        }
                        guestProvisionSpec = new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                                featureBundle,
                                parameters.guestUser,
                                parameters.guestPassword,
                                parameters.hasSudo,
                                parameters.mirrorConfigFileName,
                                parameters.mirrorConfigFileContent);
                    } else if (binaries.runtimeProfile().requiresGuestAgent()) {
                        guestProvisionSpec = new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                                null, parameters.guestUser, parameters.guestPassword, parameters.hasSudo,
                                parameters.mirrorConfigFileName, parameters.mirrorConfigFileContent);
                    } else if (parameters.mirrorConfigFileName != null
                            && parameters.mirrorConfigFileContent != null) {
                        guestProvisionSpec = new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                                null,
                                null,
                                null,
                                false,
                                parameters.mirrorConfigFileName,
                                parameters.mirrorConfigFileContent);
                    }
                    UmlInstanceRootfsProvisioner.ProvisionRequest provRequest =
                            new UmlInstanceRootfsProvisioner.ProvisionRequest(
                                    parameters.instanceId,
                                    generation,
                                    rootVolumePath,
                                    requestedBytes,
                                    binaries.hostname(),
                                    seedInput,
                                    UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                                    null,
                                    binaries.kernelPath(),
                                    binaries.stubExePath(),
                                    runtimeDir,
                                    instanceWriteLock,
                                    (id, gen) -> !InstanceLaunchGuard.isSuperseded(id, gen),
                                    receipt -> {
                                        if (instanceStore != null) {
                                            InstanceLifecycle.Instance current =
                                                    instanceStore.load(parameters.instanceId);
                                            InstanceLifecycle.Controller ctrl =
                                                    new InstanceLifecycle.Controller(
                                                            instanceStore, clock);
                                            ctrl.recordProvisioning(
                                                    current.id(),
                                                    new InstanceLifecycle.ProvisioningEvidence(
                                                            InstanceLifecycle
                                                                    .PROVISIONING_MARKER_VERSION,
                                                            receipt.rootfsSha256(),
                                                            receipt.provisionedAtMillis()));
                                        }
                                    },
                                    provisionTimeoutMs,
                                    stopGraceMs,
                                    forceWaitMs,
                                    channelsCloseTimeoutMs,
                                    kernelProfile,
                                    guestProvisionSpec,
                                    StandaloneUmlPreflightProbe.isDistroValidationBuild(
                                            binaries.runtimeProfile().distroId(), binaries.runtimeProfile().version()));
                    var progress = new AtomicReference<ProvisionProgress>();
                    PROVISIONING.put(generation, progress);
                    try {
                        instanceProvisioner.provisionWithHeldReservation(
                                provRequest,
                                reservation,
                                phase -> {
                                    progress.set(new ProvisionProgress(phase, provisionStartNanos));
                                    timeline.notePhase(
                                            "uml-provision-to-" + phase.name().toLowerCase(Locale.ROOT),
                                            (monotonicNanos.getAsLong() - provisionStartNanos) / 1_000_000L);
                                });
                        timeline.notePhase(
                                "uml-provision",
                                Math.max(0L, (monotonicNanos.getAsLong() - provisionStartNanos) / 1_000_000L));
                    } catch (UmlInstanceRootfsProvisioner.ProvisionException provFailure) {
                        // Keep the failing step and console tail attached to this instance's
                        // timeline: the UI copy collapses every provisioning failure into
                        // E-IO-GENERIC, which leaves nothing to diagnose afterwards.
                        String detail = provFailure.getMessage();
                        String reason = provFailure.reason();
                        String summary;
                        if (detail == null || detail.isBlank() || detail.equals(reason)) {
                            summary = reason;
                        } else if (detail.startsWith(reason + ":")) {
                            summary = detail;
                        } else {
                            summary = reason + ": " + detail;
                        }
                        timeline.noteDegradation("provision-failed: "
                                + summary.substring(0, Math.min(summary.length(), 1600)));
                        throw provFailure;
                    } finally {
                        PROVISIONING.remove(generation, progress);
                    }
                } else {
                    timeline.markCredentialsOnly(LaunchTimeline.CredentialsOnlyOutcome.HIT);
                }

                var initialAssessment = evaluateUmlGpuPreLaunch(
                        isolatedQaChannelAllowed.getAsBoolean(), kernelProfile);
                startedGpu = startHostGpuBackendIfEligible(
                        parameters.instanceId,
                        generation,
                        runtimeDir,
                        initialAssessment,
                        userGpuEnabled,
                        liveSessionRef);
                umlGpuPreLaunch = startedGpu.assessmentOr(initialAssessment);
                spawnedGpuSupervisor = startedGpu.supervisor();
                spawnedGpuPortLease = startedGpu.portLease();
                boolean enableGuestGpu = UmlGpuCapabilityAdapter.shouldEnableGuestGpu(
                        umlGpuPreLaunch, userGpuEnabled, startedGpu.state());
                allowHostLoopbackForGpu = enableGuestGpu && startedGpu.listenPort() > 0;
                GpuBootCreds gpuBootCreds =
                        (allowHostLoopbackForGpu && startedGpu.authTokenHex() != null)
                                ? new GpuBootCreds(
                                        startedGpu.authTokenHex(),
                                        startedGpu.listenPort(),
                                        startedGpu.probeJson())
                                : null;

                bootCredsDir = prepareBootCredsDir(
                        runtimeDir,
                        generation,
                        parameters.bridgeToken,
                        binaries.hostname(),
                        gpuBootCreds,
                        guestIcdAssetStager,
                        context);
                byte[] terminalProgram = GuestTerminalPayload.load(context);
                if (terminalProgram != null) {
                    try {
                        java.nio.file.Files.write(bootCredsDir.resolve(GuestTerminalPayload.NAME),
                                terminalProgram, java.nio.file.StandardOpenOption.CREATE_NEW);
                    } catch (IOException unavailable) {
                        logWarnSafe("uml-terminal-pty-not-staged");
                    }
                }
                byte[] udpRelayProgram = loadVerifiedUdpRelayPayload(context);
                if (udpRelayProgram != null) {
                    try {
                        java.nio.file.Files.write(bootCredsDir.resolve(UDP_RELAY_PAYLOAD_NAME),
                                udpRelayProgram, java.nio.file.StandardOpenOption.CREATE_NEW);
                    } catch (IOException unavailable) {
                        logWarnSafe("uml-udp-relay-not-staged");
                    }
                }
                stageNetworkLimitsCreds(bootCredsDir, context);
                if (isUmlDesktopTransportEnabledForBuild()) {
                    try {
                        displayShmLayout = UmlShmDisplayLayout.prepare(
                                runtimeDir,
                                parameters.instanceId,
                                generation,
                                UmlShmRingFormat.DEFAULT_RING_FILE_SIZE_BYTES);
                    } catch (IOException | RuntimeException shmPrepFailure) {
                        logWarnSafe("uml-display-shm-layout-skipped: " + shmPrepFailure.getMessage());
                    }
                }
                baseStageTrace.onGate(ProductionStageRecorder.Stage.INPUTS_VERIFIED);
                timeline.mark(LaunchTimeline.Stage.ASSETS_VERIFIED);

                spec = UmlLaunchSpec.builder()
                        .kernelPath(binaries.kernelPath())
                        .stubExePath(binaries.stubExePath())
                        .memMb(requestedMemMb)
                        .vcpus(resolvedVcpus)
                        .smpKernel(smpKernel)
                        .rootMode(UmlLaunchSpec.RootMode.EXT4_UBD)
                        .ubd0Path(rootVolumePath)
                        .umInitPath(binaries.runtimeProfile().nativeInitPath())
                        .credsHostfsDir(bootCredsDir)
                        .gpuHostfsDir(allowHostLoopbackForGpu ? startedGpu.hostfsDir() : null)
                        .displayHostfsDir(displayShmLayout != null ? displayShmLayout.hostfsDir() : null)
                        .runtimeDir(runtimeDir)
                        .gpuAccelerationEnabled(enableGuestGpu)
                        .extraArgs(List.of("console=tty0"))
                        .build();
                try {
                    instanceProvisioner.prepareShellAssetsForBoot(
                            spec,
                            plan.bootMode(),
                            binaries.runtimeProfile(),
                            reservation,
                            (id, gen) -> !InstanceLaunchGuard.isSuperseded(id, gen),
                            stopGraceMs,
                            forceWaitMs,
                            channelsCloseTimeoutMs);
                } catch (UmlInstanceRootfsProvisioner.ProvisionException refreshFailure) {
                    String reason = refreshFailure.reason();
                    if (UmlInstanceRootfsProvisioner.REASON_GUEST_STOP_UNCONFIRMED.equals(reason)
                            || UmlInstanceRootfsProvisioner.REASON_CANCELLED.equals(reason)
                            || UmlInstanceRootfsProvisioner.REASON_STALE_GENERATION.equals(reason)) {
                        throw refreshFailure;
                    }
                    String detail = refreshFailure.getMessage();
                    timeline.noteDegradation("shell-refresh-failed: "
                            + (detail != null && !detail.isBlank() ? detail : reason));
                } catch (IOException refreshIo) {
                    timeline.noteDegradation("shell-refresh-failed: " + refreshIo.getMessage());
                }
                if (Thread.currentThread().isInterrupted()) {
                    throw new UmlInstanceRootfsProvisioner.ProvisionException(
                            UmlInstanceRootfsProvisioner.REASON_CANCELLED,
                            "launch interrupted during shell asset refresh");
                }
                if (InstanceLaunchGuard.isSuperseded(parameters.instanceId, generation)) {
                    throw new UmlInstanceRootfsProvisioner.ProvisionException(
                            UmlInstanceRootfsProvisioner.REASON_STALE_GENERATION,
                            "launch superseded during shell asset refresh");
                }
            } else {
                String distroId = requestedDistroId != null ? requestedDistroId : "alpine";
                UmlDistroCapabilityCatalog.KernelProfile kernelProfile = resolveKernelProfile(parameters);
                UmlDistroRuntimeProfile runtimeProfile =
                        UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                                distroId, resolveDistroVersionOrNull(parameters.rootfsFileName), kernelProfile);
                kernelProfileId = runtimeProfile.profileDescriptor().profileId();
                archGuest = "arch".equals(runtimeProfile.distroId());
                // W02·03: same single validated CPU selection point for the ephemeral path.
                // See the persistent-branch note: a null hardwareConfig resolves to the
                // 2-core default and an SMP payload emits ncpus=2 for it.
                boolean smpKernel = runtimeProfile.profileDescriptor().smpCompiled();
                int resolvedVcpus = UmlLaunchSpec.resolveVcpus(smpKernel, config.cpuCores());
                timeline.markResolvedVcpus(resolvedVcpus);
                ResolvedLaunchBinaries binaries =
                        verifyAndResolveBinaries(parameters, runtimeProfile, false);
                ephemeralRootDir = UmlEphemeralRootFixture.prepare(
                        tarSource, runtimeDir, generation, parameters.bridgeToken, binaries.hostname());
                baseStageTrace.onGate(ProductionStageRecorder.Stage.INPUTS_VERIFIED);
                timeline.mark(LaunchTimeline.Stage.ASSETS_VERIFIED);

                var initialAssessment = evaluateUmlGpuPreLaunch(
                        isolatedQaChannelAllowed.getAsBoolean(), kernelProfile);
                startedGpu = startHostGpuBackendIfEligible(
                        parameters.instanceId,
                        generation,
                        runtimeDir,
                        initialAssessment,
                        userGpuEnabled,
                        liveSessionRef);
                umlGpuPreLaunch = startedGpu.assessmentOr(initialAssessment);
                spawnedGpuSupervisor = startedGpu.supervisor();
                spawnedGpuPortLease = startedGpu.portLease();
                boolean enableGuestGpu = UmlGpuCapabilityAdapter.shouldEnableGuestGpu(
                        umlGpuPreLaunch, userGpuEnabled, startedGpu.state());
                allowHostLoopbackForGpu = enableGuestGpu && startedGpu.listenPort() > 0;
                if (allowHostLoopbackForGpu && startedGpu.authTokenHex() != null) {
                    GpuBootCreds gpuBootCreds = new GpuBootCreds(
                            startedGpu.authTokenHex(),
                            startedGpu.listenPort(),
                            startedGpu.probeJson());
                    ephemeralGpuBootCredsDir = prepareBootCredsDir(
                            runtimeDir,
                            generation,
                            parameters.bridgeToken,
                            binaries.hostname(),
                            gpuBootCreds,
                            guestIcdAssetStager,
                            context);
                }
                if (isUmlDesktopTransportEnabledForBuild()) {
                    try {
                        displayShmLayout = UmlShmDisplayLayout.prepare(
                                runtimeDir,
                                parameters.instanceId,
                                generation,
                                UmlShmRingFormat.DEFAULT_RING_FILE_SIZE_BYTES);
                    } catch (IOException | RuntimeException shmPrepFailure) {
                        logWarnSafe("uml-display-shm-layout-skipped: " + shmPrepFailure.getMessage());
                    }
                }

                spec = UmlLaunchSpec.builder()
                        .kernelPath(binaries.kernelPath())
                        .stubExePath(binaries.stubExePath())
                        .memMb(requestedMemMb)
                        .vcpus(resolvedVcpus)
                        .smpKernel(smpKernel)
                        .ephemeralRootDir(ephemeralRootDir)
                        .credsHostfsDir(ephemeralGpuBootCredsDir)
                        .gpuHostfsDir(allowHostLoopbackForGpu ? startedGpu.hostfsDir() : null)
                        .displayHostfsDir(displayShmLayout != null ? displayShmLayout.hostfsDir() : null)
                        .runtimeDir(runtimeDir)
                        .gpuAccelerationEnabled(enableGuestGpu)
                        .extraArgs(List.of("console=tty0"))
                        .build();
            }

            baseStageTrace.onGate(ProductionStageRecorder.Stage.RUN_BEGIN);
            UmlProcessHandle handle;
            UmlPasstNetwork network = null;
            if (processFactory instanceof UmlNativePtyBridge androidFactory) {
                handle = androidFactory.spawnNetworked(spec, INITIAL_PTY_COLUMNS, INITIAL_PTY_ROWS);
                spawnedHandle = handle;
                try {
                    spawnedNetworkSocket = UmlNativePtyBridge.duplicateNetworkSocket(handle);
                } catch (IOException ignored) {
                    // The optional network owns its own diagnostic and cannot block the shell.
                }
                NetworkLimitPolicy limitPolicy = context != null
                        ? new SettingsManager(context).getNetworkLimitPolicy()
                        : NetworkLimitPolicy.defaults();
                network = new UmlPasstNetwork(
                        context, runtimeDir, parameters.instanceId, generation,
                        parameters.bridgeToken, spawnedNetworkSocket, endpointRegistry,
                        allowHostLoopbackForGpu, limitPolicy, initialNetworkTimeout);
                spawnedNetworkSocket = null;
                spawnedNetwork = network;
            } else {
                handle = processFactory.spawn(spec, INITIAL_PTY_COLUMNS, INITIAL_PTY_ROWS);
                spawnedHandle = handle;
            }
            readinessTracker.markProcessStarted(generation, handle.pid(), monotonicNanos.getAsLong());
            timeline.mark(LaunchTimeline.Stage.UML_STARTED);
            baseStageTrace.onGate(ProductionStageRecorder.Stage.RUN_RETURNED);

            Path sessionTempDir = persistentVolumeMode ? bootCredsDir : ephemeralRootDir;
            final UmlPasstNetwork sessionNetwork = network;
            RfbDisplayChannel.StreamConnector displayConnector =
                    (isUmlDesktopTransportEnabledForBuild() && sessionNetwork != null && parameters.bridgeToken != null)
                            ? () -> openUmlDisplayStreams(sessionNetwork)
                            : null;
            final Context appContextForDisplay = context;
            UmlShmDisplayChannel.ShmRegionMapper shmRegionMapper =
                    (displayShmLayout != null && UmlShmNativeBridge.isNativeAvailable())
                            ? UmlShmNativeBridge.mapperForFile(
                                    displayShmLayout.shmFile(), UmlShmRingFormat.DEFAULT_RING_FILE_SIZE_BYTES)
                            : null;
            BooleanSupplier preferShmSupplier = () -> DesktopEntryPolicy.shouldPreferUmlShmDisplay(
                    isUserUmlDisplayShmEnabled(appContextForDisplay));
            Session session = new Session(
                    parameters.instanceId,
                    generation,
                    handle,
                    network,
                    sessionTempDir,
                    ephemeralGpuBootCredsDir,
                    displayShmLayout,
                    reservationRegistry,
                    reservation,
                    instanceBudget,
                    memoryLease,
                    readinessTracker,
                    timeline,
                    baseStageTrace,
                    monotonicNanos,
                    forceWaitMs,
                    channelsCloseTimeoutMs,
                    DEFAULT_TERMINATE_GRACE_MS,
                    DEFAULT_CLOSE_GRACE_MS,
                    kernelProfileId,
                    displayConnector,
                    parameters.bridgeToken,
                    shmRegionMapper,
                    preferShmSupplier,
                    DesktopEntryPolicy::isQaDesktopEntryEnabled,
                    umlGpuPreLaunch,
                    userGpuEnabled,
                    startedGpu.state(),
                    startedGpu.supervisor(),
                    startedGpu.portLease(),
                    endpointRegistry,
                    startedGpu.daemonPid(),
                    true);
            session.bootKey = bootKey;
            if (archGuest && BuildConfig.IS_ISOLATED_QA_BUILD && BuildConfig.UML_BUNDLED_FULL_PROFILE
                    && ArchPowerGuard.isProbeHost(parameters.hostname)) {
                session.archGuard = ArchPowerGuard.create(session, parameters.instanceId, generation);
            }
            if (privateServices && network != null && instanceStore != null) {
                session.editor = new LocalEditorService(session, parameters.instanceId, instanceStore);
            }
            liveSessionRef.set(session);
            if (session.displayChannel != null && userGpuEnabled && umlGpuPreLaunch.available()
                    && startedGpu.state() == UmlGpuBackendSupervisor.State.RUNNING
                    && startedGpu.daemonPid() > 0) {
                // The desktop compute queue has no dependency on the optional
                // AHB socket or on an application's Vulkan swapchain.
                session.displayChannel.setDesktopGpuEnabled(true);
            }
            if (startedGpu.compositorBridge() != null) {
                session.attachHostCompositorBridge(startedGpu.compositorBridge());
            }
            if (startedGpu.supervisor() != null
                    && startedGpu.supervisor().state() == UmlGpuBackendSupervisor.State.FALLBACK) {
                session.onHostGpuSupervisorFallback(null);
            }
            registeredSession = session;

            try {
                if (network != null) network.restoreBeforePublish();
                if (network != null && parameters.bridgeToken != null) {
                    AudioHostRelay audioRelay = null;
                    boolean attached = false;
                    try {
                        String audioGeneration = (generation != null && !generation.isBlank())
                                ? generation
                                : UUID.randomUUID().toString();
                        String audioSocketName = audioConsumerSocketName(parameters.instanceId, audioGeneration);
                        audioRelay = AudioHostRelay.forConsumerSocket(
                                audioSocketName,
                                () -> openUmlAudioStream(sessionNetwork, session),
                                parameters.bridgeToken,
                                (event, detail) -> Log.i(TAG, formatAudioRelayEvent(event, detail)));
                        if (audioRelay.isListening()) {
                            network.setLoopbackReadyListener(audioRelay::reconnectTransport);
                            audioRelay.start();
                            session.attachAudioRelay(audioRelay, audioSocketName);
                            attached = true;
                        } else {
                            Log.w(TAG, "audio-relay-unavailable listener-not-bound");
                        }
                    } catch (RuntimeException | Error unavailable) {
                        Log.w(TAG, "audio-relay-unavailable " + unavailable.getClass().getSimpleName());
                    } finally {
                        if (!attached && audioRelay != null) {
                            try {
                                audioRelay.close();
                            } catch (RuntimeException ignored) {
                                // Best-effort cleanup of unattached UML audio listener.
                            }
                        }
                    }
                }
                ExecutionSessionRegistry.register(parameters.instanceId, session);
                timeline.mark(LaunchTimeline.Stage.SESSION_REGISTERED);
                return session;
            } catch (IOException | RuntimeException | Error registrationFailure) {
                baseStageTrace.onFailure(ProductionStageRecorder.Failure.UNKNOWN);
                UmlRuntimeSupervisor.StopEvidence cleanup = session.supervisor().cancelLaunch(stopGraceMs);
                RuntimeProcessSupervisor.StopResult mapped = mapStopResult(cleanup.result());
                if (mapped == RuntimeProcessSupervisor.StopResult.UNCONFIRMED) {
                    retainReservationOnUnconfirmedStop = true;
                }
                LAST_FAILED_CLEANUP.put(parameters.instanceId, mapped);
                if (mapped == RuntimeProcessSupervisor.StopResult.UNCONFIRMED) {
                    timeline.markStopUnconfirmed();
                } else {
                    timeline.markStopConfirmed(mapped);
                    timeline.finish();
                }
                if (registrationFailure instanceof IOException io) {
                    throw io;
                }
                throw new IOException("UML session registration failed", registrationFailure);
            }
        } catch (IOException | RuntimeException | Error failure) {
            if (failure instanceof UmlInstanceRootfsProvisioner.ProvisionException provisionFailure
                    && UmlInstanceRootfsProvisioner.REASON_GUEST_STOP_UNCONFIRMED.equals(
                            provisionFailure.reason())) {
                retainReservationOnUnconfirmedStop = true;
                if (spawnedHandle == null && bootCredsDir != null) {
                    try {
                        deleteTempTree(bootCredsDir);
                    } catch (IOException | RuntimeException ignored) {
                        // Best-effort cleanup of unused credentials staging dir.
                    }
                }
                LAST_FAILED_CLEANUP.put(
                        parameters.instanceId, RuntimeProcessSupervisor.StopResult.UNCONFIRMED);
                timeline.markStopUnconfirmed();
            }
            if (registeredSession == null && spawnedHandle != null) {
                if (spawnedNetworkSocket != null) {
                    try {
                        spawnedNetworkSocket.close();
                    } catch (IOException ignored) {
                        // Best-effort FD release on launch failure.
                    }
                }
                if (spawnedNetwork != null) {
                    try {
                        spawnedNetwork.closeAfterGuestExit();
                    } catch (RuntimeException unconfirmedNet) {
                        retainReservationOnUnconfirmedStop = true;
                        failure.addSuppressed(unconfirmedNet);
                    }
                }
                spawnedHandle.destroyForcibly();
                boolean reaped = false;
                try {
                    reaped = spawnedHandle.waitFor(forceWaitMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                spawnedHandle.closeChannels();
                if (!reaped) {
                    retainReservationOnUnconfirmedStop = true;
                }
            }
            if (registeredSession == null) {
                if (spawnedGpuSupervisor != null) {
                    try {
                        UmlGpuBackendSupervisor.StopEvidence gpuStop =
                                spawnedGpuSupervisor.stop(UmlGpuBackendSupervisor.DEFAULT_FORCE_WAIT_MS);
                        if (gpuStop.result() == UmlGpuBackendSupervisor.StopResult.UNCONFIRMED
                                || spawnedGpuSupervisor.residualProcessCount() != 0) {
                            retainReservationOnUnconfirmedStop = true;
                        } else if (spawnedGpuPortLease != null) {
                            endpointRegistry.release(spawnedGpuPortLease);
                            spawnedGpuPortLease = null;
                        }
                    } catch (RuntimeException gpuStopFailure) {
                        retainReservationOnUnconfirmedStop = true;
                        failure.addSuppressed(gpuStopFailure);
                    }
                }
                if (spawnedGpuPortLease != null && !retainReservationOnUnconfirmedStop) {
                    endpointRegistry.release(spawnedGpuPortLease);
                }
                if (ephemeralGpuBootCredsDir != null) {
                    try {
                        deleteTempTree(ephemeralGpuBootCredsDir);
                    } catch (IOException | RuntimeException ignored) {
                    }
                }
                if (displayShmLayout != null) {
                    UmlShmDisplayLayout.cleanup(displayShmLayout);
                }
            }
            if (!LAST_FAILED_CLEANUP.containsKey(parameters.instanceId)) {
                readinessTracker.markBridgeRejected(
                        generation,
                        UmlReadinessTracker.RejectionReason.LAUNCH_FAILED,
                        monotonicNanos.getAsLong());
                baseStageTrace.onFailure(ProductionStageRecorder.Failure.CREATE_FAILED);
                if (!retainReservationOnUnconfirmedStop && memoryLease != null) {
                    instanceBudget.release(memoryLease);
                }
                RuntimeProcessSupervisor.StopResult preSpawnCleanup = retainReservationOnUnconfirmedStop
                        ? RuntimeProcessSupervisor.StopResult.UNCONFIRMED
                        : cleanUpBeforeSpawn(
                                ephemeralRootDir != null ? ephemeralRootDir : bootCredsDir,
                                reservationRegistry,
                                reservation);
                LAST_FAILED_CLEANUP.put(parameters.instanceId, preSpawnCleanup);
                if (preSpawnCleanup != RuntimeProcessSupervisor.StopResult.UNCONFIRMED) {
                    timeline.finish();
                }
            }
            throw failure;
        }
    }

    /** Explicit stopped-volume operation only. Ordinary launch never authorizes a component swap. */
    UmlComponentVolume.Inspection maintainComponents(
            InstanceLifecycle.Instance instance, String generation, GuestFeatureBundleExtractor.Bundle bundle,
            String approvedVolumeSha256, UmlInstanceRootfsProvisioner.GenerationGuard guard) throws IOException {
        String id = instance.id();
        Path root = instance.rootVolume();
        var reservation = reservationRegistry.acquire(root, id, generation);
        boolean retain = false;
        UmlComponentStorage storage = null;
        UmlInstanceBudget.MemoryLease memory = null;
        try {
            String distro = instance.distro().id();
            String version = instance.distro().version();
            UmlBootPlan plan = UmlBootPlanResolver.resolve(
                    new UmlBootPlanResolver.RequestInputs(distro, version, instance.kernelProfile(), root),
                    loadPersistedMetadata(id), UmlVolumeInspector.inspect(root),
                    isolatedQaChannelAllowed.getAsBoolean(),
                    StandaloneUmlPreflightProbe.isDistroValidationBuild(distro, version));
            if (!plan.isAllowed() || plan.bootMode() != UmlBootPlan.BootMode.ASSEMBLED_REBOOT
                    || !plan.runtimeProfile().usesNativeSystemdInit()) {
                throw new IOException("component maintenance unavailable");
            }
            var profile = plan.runtimeProfile();
            var descriptor = profile.profileDescriptor();
            verifyProfilePreflight(profile, false);
            memory = instanceBudget.acquire(id, generation, profile.provisionMemMb());
            Path runtime = filesDir.toPath().resolve("uml-component-maintenance");
            Files.createDirectories(runtime.resolve("tmp"));
            UmlLaunchSpec boot = UmlLaunchSpec.builder()
                    .kernelPath(resolveProfileBinary(descriptor, descriptor.kernelLibName(),
                            UmlKernelPayloadContract.FailureCode.MISSING_PAYLOAD))
                    .stubExePath(resolveProfileBinary(descriptor, descriptor.stubLibName(),
                            UmlKernelPayloadContract.FailureCode.MISSING_STUB))
                    .memMb(profile.provisionMemMb())
                    .vcpus(UmlLaunchSpec.resolveVcpus(
                            descriptor.smpCompiled(), instance.hardwareConfig().cpuCores()))
                    .smpKernel(descriptor.smpCompiled()).rootMode(UmlLaunchSpec.RootMode.EXT4_UBD)
                    .ubd0Path(root).runtimeDir(runtime).build();
            var components = new UmlGuestComponentUpgrader.Components(
                    id, instance.provisioningEvidence().rootfsSha256(), profile, bundle);
            storage = instanceStore.reserveComponentStorage(id, approvedVolumeSha256);
            return UmlComponentVolume.maintain(instanceProvisioner, boot, components, reservation,
                    guard, instanceWriteLock, approvedVolumeSha256, storage.transactionDir());
        } catch (UmlInstanceRootfsProvisioner.ProvisionException failure) {
            retain = UmlInstanceRootfsProvisioner.REASON_GUEST_STOP_UNCONFIRMED.equals(failure.reason());
            throw failure;
        } finally {
            if (!retain) {
                if (storage != null) storage.close();
                if (memory != null) instanceBudget.release(memory);
                reservationRegistry.release(reservation);
            }
        }
    }

    private UmlBootPlan resolvePersistentBootPlan(
            InstanceStrategyLauncher.LaunchParameters parameters,
            String distroId,
            Path rootVolumePath)
            throws IOException {
        UmlBootPlanResolver.PersistedMetadata persisted = loadPersistedMetadata(parameters.instanceId);
        String candidateDistroId = persisted.present() ? persisted.distroId() : distroId;
        String requestedVersion = resolveDistroVersionOrNull(parameters.rootfsFileName);
        String candidateVersion = persisted.present() ? persisted.distroVersion() : requestedVersion;
        UmlVolumeInspector.VolumeInspection volInspection =
                UmlVolumeInspector.inspect(rootVolumePath);
        UmlBootPlan plan = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs(
                        distroId, requestedVersion, parameters.kernelProfile, rootVolumePath),
                persisted,
                volInspection,
                isolatedQaChannelAllowed.getAsBoolean(),
                StandaloneUmlPreflightProbe.isDistroValidationBuild(candidateDistroId, candidateVersion));
        if (!plan.isAllowed()) {
            if (plan.refusalCode() == UmlBootPlan.RefusalCode.DISTRO_UNSUPPORTED_ON_PROFILE
                    && plan.runtimeProfile() != null) {
                throw new UmlDistroCapabilityCatalog.DistroNotCreatableException(
                        plan.runtimeProfile().verdict());
            }
            if (plan.refusalCode() == UmlBootPlan.RefusalCode.MISSING_ASSEMBLED_ROOT_VOLUME
                    || plan.refusalCode() == UmlBootPlan.RefusalCode.INVALID_ROOT_VOLUME) {
                throw new UmlVolumeRecoveryException(plan);
            }
            throw new UmlLaunchAdmissionException(plan);
        }
        return plan;
    }

    private UmlBootPlanResolver.PersistedMetadata loadPersistedMetadata(String instanceId) {
        if (instanceStore == null) {
            return UmlBootPlanResolver.PersistedMetadata.absent();
        }
        try {
            InstanceLifecycle.Instance loaded = instanceStore.load(instanceId);
            return new UmlBootPlanResolver.PersistedMetadata(
                    true,
                    loaded.distro().id(),
                    loaded.distro().version(),
                    loaded.kernelProfile(),
                    loaded.rootVolume(),
                    loaded.executionIdentity(),
                    loaded.provisioningEvidence() != null);
        } catch (java.nio.file.NoSuchFileException | java.io.FileNotFoundException missing) {
            return UmlBootPlanResolver.PersistedMetadata.absent();
        } catch (IOException ioFailure) {
            if (ioFailure.getMessage() != null
                    && ioFailure.getMessage().contains("instance metadata not found")) {
                return UmlBootPlanResolver.PersistedMetadata.absent();
            }
            throw new UncheckedIOException(ioFailure);
        }
    }

    private record ResolvedLaunchBinaries(
            UmlDistroRuntimeProfile runtimeProfile,
            String kernelPath,
            String stubExePath,
            String hostname) {}

    private ResolvedLaunchBinaries verifyAndResolveBinaries(
            InstanceStrategyLauncher.LaunchParameters parameters,
            UmlDistroRuntimeProfile runtimeProfile,
            boolean requireRootfsSeed)
            throws IOException {
        verifyProfilePreflight(runtimeProfile, requireRootfsSeed);
        UmlKernelPayloadContract.ProfileDescriptor profileDescriptor =
                runtimeProfile.profileDescriptor();
        String kernelPath = resolveProfileBinary(
                profileDescriptor,
                profileDescriptor.kernelLibName(),
                UmlKernelPayloadContract.FailureCode.MISSING_PAYLOAD);
        String stubExePath = resolveProfileBinary(
                profileDescriptor,
                profileDescriptor.stubLibName(),
                UmlKernelPayloadContract.FailureCode.MISSING_STUB);
        String hostname = (parameters.hostname != null && !parameters.hostname.isBlank())
                ? parameters.hostname
                : runtimeProfile.defaultQaHostname();
        return new ResolvedLaunchBinaries(runtimeProfile, kernelPath, stubExePath, hostname);
    }

    private void verifyProfilePreflight(
            UmlDistroRuntimeProfile runtimeProfile, boolean requireRootfsSeed) throws IOException {
        UmlDistroCapabilityCatalog.KernelProfile kernelProfile =
                runtimeProfile.profileDescriptor().profile();
        if (runtimeProfile.requiresIsolatedQaChannel() && !isolatedQaChannelAllowed.getAsBoolean()) {
            throw new UmlLaunchAdmissionException(
                    new UmlBootPlan(
                            UmlBootPlan.Status.REFUSED,
                            UmlBootPlan.ResolutionKind.REFUSED_DETERMINISTIC,
                            null,
                            UmlBootPlan.RefusalCode.CHANNEL_NOT_ALLOWED,
                            runtimeProfile,
                            "kernel profile "
                                    + runtimeProfile.profileDescriptor().profileId()
                                    + " is restricted to isolated QA builds",
                            "完整档内核仅允许在隔离 QA 通道运行，已保留实例元数据与原盘。"));
        }
        if (preflightEvaluator != null) {
            var versioned = UmlDistroCapabilityCatalog.VersionedInstall.resolve(
                    runtimeProfile.distroId(), runtimeProfile.version());
            String preflightDistroSelector = versioned == null ? runtimeProfile.distroId() : versioned.selector();
            ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight profileCheck =
                    preflightEvaluator.evaluate(
                            kernelProfile, preflightDistroSelector, requireRootfsSeed);
            if (profileCheck.status()
                    != ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY) {
                if (profileCheck.status()
                        == ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNAVAILABLE
                        || profileCheck.status()
                        == ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNSUPPORTED_HOST_PAGE_SIZE) {
                    String guidance = profileCheck.status()
                            == ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNSUPPORTED_HOST_PAGE_SIZE
                            ? "当前宿主页尺寸尚未通过公开版 UML 真机验证，已保留实例元数据与原盘。"
                            : profileCheck.detail() + "，已保留实例元数据与原盘。";
                    throw new UmlLaunchAdmissionException(
                            new UmlBootPlan(
                                    UmlBootPlan.Status.REFUSED,
                                    UmlBootPlan.ResolutionKind.REFUSED_DETERMINISTIC,
                                    null,
                                    UmlBootPlan.RefusalCode.CHANNEL_NOT_ALLOWED,
                                    runtimeProfile,
                                    profileCheck.detail(),
                                    guidance));
                }
                if (profileCheck.status()
                        == ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.ASSETS_MISSING) {
                    throw new UmlPayloadVerificationException(profileCheck.detail());
                }
                throw new IOException(profileCheck.detail());
            }
        }
    }

    private String resolveProfileBinary(
            UmlKernelPayloadContract.ProfileDescriptor profileDescriptor,
            String libraryName,
            UmlKernelPayloadContract.FailureCode missingCode)
            throws IOException {
        final String resolved;
        try {
            resolved = executableResolver.resolve(libraryName);
        } catch (IOException failure) {
            if (profileDescriptor.profile() == UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64) {
                throw new UmlPayloadVerificationException(
                        "[" + missingCode + "] missing full-profile UML payload: " + libraryName,
                        failure);
            }
            throw failure;
        }
        if (profileDescriptor.profile() == UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64
                && (resolved == null || !Files.isRegularFile(Paths.get(resolved)))) {
            throw new UmlPayloadVerificationException(
                    "[" + missingCode + "] missing full-profile UML payload: " + libraryName);
        }
        return resolved;
    }

    private UmlDistroCapabilityCatalog.KernelProfile resolveKernelProfile(
            InstanceStrategyLauncher.LaunchParameters parameters) {
        String explicitProfile =
                (parameters.kernelProfile != null && !parameters.kernelProfile.isBlank())
                        ? parameters.kernelProfile.trim()
                        : null;
        String persistedProfile = null;
        if (instanceStore != null) {
            try {
                String loaded = instanceStore.load(parameters.instanceId).kernelProfile();
                if (loaded != null && !loaded.isBlank()) {
                    persistedProfile = loaded.trim();
                }
            } catch (java.nio.file.NoSuchFileException | java.io.FileNotFoundException missing) {
                persistedProfile = null;
            } catch (IOException ioFailure) {
                if (ioFailure.getMessage() != null
                        && ioFailure.getMessage().contains("instance metadata not found")) {
                    persistedProfile = null;
                } else {
                    throw new UncheckedIOException(ioFailure);
                }
            }
        }
        if (explicitProfile != null
                && persistedProfile != null
                && !explicitProfile.equals(persistedProfile)) {
            throw new UmlLaunchAdmissionException(
                    new UmlBootPlan(
                            UmlBootPlan.Status.REFUSED,
                            UmlBootPlan.ResolutionKind.REFUSED_DETERMINISTIC,
                            null,
                            UmlBootPlan.RefusalCode.CONFIG_MISMATCH,
                            null,
                            "Conflicting kernelProfile for instance "
                                    + parameters.instanceId
                                    + ": request="
                                    + explicitProfile
                                    + ", persisted="
                                    + persistedProfile,
                            ""));
        }
        String effective = explicitProfile != null ? explicitProfile : persistedProfile;
        if (effective == null || effective.isBlank()) {
            return UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64;
        }
        try {
            return UmlKernelPayloadContract.fromProfileId(effective);
        } catch (IllegalArgumentException unknown) {
            throw new UmlLaunchAdmissionException(
                    new UmlBootPlan(
                            UmlBootPlan.Status.REFUSED,
                            UmlBootPlan.ResolutionKind.REFUSED_RECOVERY_REQUIRED,
                            null,
                            UmlBootPlan.RefusalCode.UNKNOWN_KERNEL_PROFILE,
                            null,
                            unknown.getMessage(),
                            "实例配置了当前版本不支持的内核档位（" + effective + "），已保留元数据与原盘。"));
        }
    }

    private UmlInstanceRootfsProvisioner.SeedInput resolveProductionSeed(
            Context appContext,
            Path filesDir,
            UmlDistroRuntimeProfile runtimeProfile) throws IOException {
        UmlDistroCapabilityCatalog.DistroGateVerdict verdict = runtimeProfile.verdict();
        if (!verdict.canRunInQa(StandaloneUmlPreflightProbe.isDistroValidationBuild(
                verdict.distroId(), verdict.version()))) {
            throw new UmlDistroCapabilityCatalog.DistroNotCreatableException(verdict);
        }
        if (!"alpine".equals(verdict.distroId())) {
            UmlKernelAssets.StagedSeedProbe probe =
                    UmlKernelAssets.probeStagedDistroSeed(filesDir, verdict);
            if (probe.status() == UmlKernelAssets.StagedSeedStatus.NOT_STAGED) {
                throw new UmlInstanceRootfsProvisioner.ProvisionException(
                        UmlInstanceRootfsProvisioner.REASON_SEED_UNVERIFIED,
                        verdict.distroId()
                                + " rootfs tarball missing from uml-rootfs and distro-inputs: "
                                + verdict.expectedFileName());
            }
            if (probe.status() == UmlKernelAssets.StagedSeedStatus.SIZE_MISMATCH) {
                throw new UmlInstanceRootfsProvisioner.ProvisionException(
                        UmlInstanceRootfsProvisioner.REASON_PARTIAL_INPUT,
                        verdict.distroId()
                                + " rootfs size mismatch: expected="
                                + verdict.expectedSizeBytes()
                                + ", actual="
                                + probe.actualSizeBytes());
            }
            if (probe.status() == UmlKernelAssets.StagedSeedStatus.CHECKSUM_MISMATCH) {
                throw new UmlInstanceRootfsProvisioner.ProvisionException(
                        UmlInstanceRootfsProvisioner.REASON_CHECKSUM_MISMATCH,
                        verdict.distroId()
                                + " rootfs digest mismatch: expected="
                                + verdict.expectedSha256()
                                + ", actual="
                                + probe.actualSha256());
            }
            return new UmlInstanceRootfsProvisioner.SeedInput(
                    verdict.distroId(),
                    verdict.version(),
                    probe.file(),
                    null,
                    null,
                    verdict.expectedSha256(),
                    verdict.expectedSizeBytes());
        }
        UmlKernelAssets.RootfsDownload.Entry entry =
                UmlKernelAssets.RootfsDownload.Entry.alpineMinirootfsAarch64();
        if (verdict.expectedSha256() != null
                && (!entry.sha256Pin().equalsIgnoreCase(verdict.expectedSha256())
                        || (verdict.expectedSizeBytes() > 0L
                                && entry.sizeBytes() != verdict.expectedSizeBytes()))) {
            throw new UmlPayloadVerificationException(
                    "[" + UmlKernelPayloadContract.FailureCode.SHA256_MISMATCH
                            + "] UML rootfs pin drift between UmlKernelAssets and capability catalog");
        }
        UmlRootfsProvisioner.ProvisionReceipt receipt = UmlRootfsProvisioner.provision(
                new ResilientDownloadEngine(),
                entry,
                filesDir,
                BuildConfig.UML_ROOTFS_DOWNLOAD_ENABLED,
                e -> PackagedAssetStreams.openResource(appContext, e.fileName()));
        if (!receipt.enabled()) {
            throw new IOException("UML rootfs provisioning is disabled by build flag");
        }
        Path sidecar = receipt.extractedDir().resolveSibling(
                receipt.extractedDir().getFileName() + ".verified");
        return new UmlInstanceRootfsProvisioner.SeedInput(
                verdict.distroId(),
                verdict.version(),
                receipt.file(),
                receipt.extractedDir(),
                sidecar,
                entry.sha256Pin(),
                entry.sizeBytes());
    }

    private static Path prepareBootCredsDir(
            Path runtimeDir,
            String generation,
            String bridgeToken,
            String hostname,
            GpuBootCreds gpuBootCreds,
            GuestIcdAssetStager guestIcdStager,
            Context appContext)
            throws IOException {
        String safeGen = generation.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safeGen.isEmpty() || ".".equals(safeGen) || "..".equals(safeGen)) {
            safeGen = "gen";
        }
        Path credsDir = runtimeDir.toAbsolutePath().normalize().resolve("boot-creds-" + safeGen);
        deleteTempTree(credsDir);
        Files.createDirectories(credsDir);
        applyDirModeBestEffort(credsDir, 0700);
        Path tokenFile = credsDir.resolve("bridge.token");
        Files.write(
                tokenFile,
                (bridgeToken + "\n").getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE);
        tokenFile.toFile().setReadable(true, true);
        applyFileModeBestEffort(tokenFile, 0600);
        String safeHost = (hostname == null || hostname.isBlank())
                ? DEFAULT_QA_HOSTNAME
                : hostname.replaceAll("[^A-Za-z0-9-]", "");
        if (safeHost.isEmpty()) {
            safeHost = DEFAULT_QA_HOSTNAME;
        }
        Path hostFile = credsDir.resolve("hostname");
        Files.write(
                hostFile,
                (safeHost + "\n").getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE);
        hostFile.toFile().setReadable(true, false);
        applyFileModeBestEffort(hostFile, 0644);
        if (gpuBootCreds != null
                && UmlGpuEndpointLayout.isValidHexToken(gpuBootCreds.authTokenHex())
                && gpuBootCreds.listenPort() > 0) {
            Path gpuTokenFile = credsDir.resolve(UmlGpuEndpointLayout.TOKEN_FILE_NAME);
            Files.write(
                    gpuTokenFile,
                    gpuBootCreds.authTokenHex().getBytes(StandardCharsets.US_ASCII),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
            gpuTokenFile.toFile().setReadable(true, true);
            applyFileModeBestEffort(gpuTokenFile, 0600);

            Path gpuPortFile = credsDir.resolve("gpu.port");
            Files.write(
                    gpuPortFile,
                    (gpuBootCreds.listenPort() + "\n").getBytes(StandardCharsets.US_ASCII),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
            gpuPortFile.toFile().setReadable(true, false);
            applyFileModeBestEffort(gpuPortFile, 0644);

            if (gpuBootCreds.probeJson() != null && !gpuBootCreds.probeJson().isBlank()) {
                Path gpuProbeFile = credsDir.resolve(UmlGpuEndpointLayout.PROBE_OUT_FILE_NAME);
                Files.write(
                        gpuProbeFile,
                        gpuBootCreds.probeJson().getBytes(StandardCharsets.UTF_8),
                        StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE);
                gpuProbeFile.toFile().setReadable(true, false);
                applyFileModeBestEffort(gpuProbeFile, 0644);
            }
            if (guestIcdStager != null) {
                try {
                    guestIcdStager.stageIfPresent(credsDir);
                } catch (IOException | RuntimeException stageFailure) {
                    logWarnSafe("uml-gpu-guest-icd-stage-skipped: " + stageFailure.getMessage());
                }
            }
        }
        stageOptionalGuestDisplayShmAssets(appContext, credsDir);
        return credsDir;
    }

    private static void stageNetworkLimitsCreds(Path credsDir, Context appContext) {
        if (credsDir == null) {
            return;
        }
        try {
            NetworkLimitPolicy policy = appContext != null
                    ? new SettingsManager(appContext).getNetworkLimitPolicy()
                    : NetworkLimitPolicy.defaults();
            int slots = policy.umlMaxConnections();
            int idleSec = Math.max(
                    io.github.nyzeep.orchestella.runtime.engineuml.UmlNetworkProfile.MIN_TCP_IDLE_SECONDS,
                    policy.umlTcpIdleTimeoutMs() / 1000);
            String payload = "MAX_FORWARD_SLOTS=" + slots + "\nTCP_IDLE_SECONDS=" + idleSec + "\n";
            Path limitsFile = credsDir.resolve("network.limits");
            Files.write(
                    limitsFile,
                    payload.getBytes(StandardCharsets.US_ASCII),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
            limitsFile.toFile().setReadable(true, false);
            applyFileModeBestEffort(limitsFile, 0644);
        } catch (IOException | RuntimeException ignored) {
            // Optional limit override: guest script falls back cleanly to embedded defaults (32 / 300s).
        }
    }

    private static void applyDirModeBestEffort(Path target, int mode) {
        applyFileModeBestEffort(target, mode);
    }

    private static void applyFileModeBestEffort(Path target, int mode) {
        if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            return;
        }
        try {
            Set<PosixFilePermission> perms = EnumSet.noneOf(PosixFilePermission.class);
            if ((mode & 0400) != 0) perms.add(PosixFilePermission.OWNER_READ);
            if ((mode & 0200) != 0) perms.add(PosixFilePermission.OWNER_WRITE);
            if ((mode & 0100) != 0) perms.add(PosixFilePermission.OWNER_EXECUTE);
            if ((mode & 0040) != 0) perms.add(PosixFilePermission.GROUP_READ);
            if ((mode & 0020) != 0) perms.add(PosixFilePermission.GROUP_WRITE);
            if ((mode & 0010) != 0) perms.add(PosixFilePermission.GROUP_EXECUTE);
            if ((mode & 0004) != 0) perms.add(PosixFilePermission.OTHERS_READ);
            if ((mode & 0002) != 0) perms.add(PosixFilePermission.OTHERS_WRITE);
            if ((mode & 0001) != 0) perms.add(PosixFilePermission.OTHERS_EXECUTE);
            Files.setPosixFilePermissions(target, perms);
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private static void deleteTempTree(Path dir) throws IOException {
        if (dir == null || !Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        for (String sensitive : new String[] {"bridge.token", UmlGpuEndpointLayout.TOKEN_FILE_NAME}) {
            Path tokenFile = dir.resolve(sensitive);
            if (Files.isRegularFile(tokenFile, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.write(tokenFile, new byte[65], StandardOpenOption.TRUNCATE_EXISTING);
                } catch (IOException ignored) {
                }
            }
        }
        List<Path> entries;
        try (var walk = Files.walk(dir)) {
            entries = walk.sorted(Comparator.reverseOrder()).collect(Collectors.toList());
        }
        for (Path entry : entries) {
            Files.deleteIfExists(entry);
        }
    }

    private static RuntimeProcessSupervisor.StopResult cleanUpBeforeSpawn(
            Path ephemeralRootDir,
            UmlRootReservationRegistry registry,
            UmlRootReservationRegistry.Reservation reservation) {
        boolean rootCleaned = true;
        if (ephemeralRootDir != null) {
            try {
                deleteTempTree(ephemeralRootDir);
            } catch (IOException | RuntimeException failure) {
                rootCleaned = false;
            }
        }
        if (rootCleaned) {
            registry.release(reservation);
            return RuntimeProcessSupervisor.StopResult.CONFIRMED;
        }
        return RuntimeProcessSupervisor.StopResult.UNCONFIRMED;
    }

    private static String resolveGeneration(String instanceId) {
        String active = InstanceLaunchGuard.generation(instanceId);
        if (active != null && !active.isBlank()) {
            return active;
        }
        return "uml-" + UUID.randomUUID();
    }

    static String resolveDistroVersionOrNull(String rootfsFileName) {
        if (rootfsFileName == null || rootfsFileName.isBlank()) {
            return null;
        }
        String trimmed = rootfsFileName.trim();
        if (UmlDistroCapabilityCatalog.VersionedInstall.FEDORA_45.seed().rootfsFileName().equals(trimmed)) {
            return UmlDistroCapabilityCatalog.VersionedInstall.FEDORA_45.seed().version();
        }
        var musl = io.github.nyzeep.orchestella.runtime.distro.OfficialVoidCatalog.musl();
        if (musl.rootfsFileName().equals(trimmed)) return musl.version();
        if (io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog.UBUNTU_2604_CLOUDIMG_FILE_NAME
                        .equals(trimmed)
                || io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog.isUbuntu2604Selector(trimmed)) {
            return io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog.UBUNTU_2604_VERSION;
        }
        return null;
    }

    static String resolveDistroIdOrNull(String rootfsFileName) {
        if (rootfsFileName == null || rootfsFileName.isBlank()) {
            return null;
        }
        if (io.github.nyzeep.orchestella.runtime.distro.OfficialVoidCatalog.musl().rootfsFileName()
                .equals(rootfsFileName.trim())) return "void";
        if (io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog.isUbuntu2604Selector(rootfsFileName)
                || io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog.UBUNTU_2604_CLOUDIMG_FILE_NAME
                        .equals(rootfsFileName.trim())) {
            return "ubuntu";
        }
        if (ALPINE_MINIROOTFS_RESOURCE.equals(rootfsFileName) || rootfsFileName.startsWith("alpine-")) {
            return "alpine";
        }
        if ("debian".equalsIgnoreCase(rootfsFileName.trim())
                || rootfsFileName.toLowerCase(Locale.ROOT).startsWith("debian-")) {
            return "debian";
        }
        if ("ubuntu".equalsIgnoreCase(rootfsFileName.trim())
                || rootfsFileName.toLowerCase(Locale.ROOT).startsWith("ubuntu-")) {
            return "ubuntu";
        }
        for (UmlDistroCapabilityCatalog.DistroGateVerdict verdict : UmlDistroCapabilityCatalog.listKnownForProfile(
                UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64)) {
            if (rootfsFileName.equals(verdict.expectedFileName())) {
                return verdict.distroId();
            }
        }
        return QemuLaunchEvidence.resolveDistroId(rootfsFileName);
    }

    static String resolveDistroId(String rootfsFileName) {
        String resolved = resolveDistroIdOrNull(rootfsFileName);
        return resolved != null ? resolved : "alpine";
    }

    private static final long UML_LOOPBACK_READY_TIMEOUT_MS = 5_000L;

    static byte[] loadVerifiedUdpRelayPayload(Context context) {
        if (context == null) return null;
        try (InputStream binary = PackagedAssetStreams.openResource(context, UDP_RELAY_PAYLOAD_NAME);
                InputStream record = PackagedAssetStreams.openResource(
                        context, UDP_RELAY_PAYLOAD_NAME + ".properties")) {
            if (binary == null || record == null) return null;
            java.util.Properties manifest = new java.util.Properties();
            manifest.load(record);
            if (!"1".equals(manifest.getProperty("schema"))
                    || !"guest-assets/agent/udp-relay.c".equals(manifest.getProperty("source"))
                    || !manifest.getProperty("source_sha256", "").matches("[0-9a-f]{64}")) {
                return null;
            }
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] bytes = new byte[8192];
            int n;
            while ((n = binary.read(bytes)) >= 0) {
                if (n == 0 || buffer.size() + n > 524288) return null;
                buffer.write(bytes, 0, n);
            }
            byte[] result = buffer.toByteArray();
            if (result.length < 64 || result[0] != 127 || result[1] != 'E' || result[2] != 'L'
                    || result[3] != 'F' || result[4] != 2 || result[5] != 1 || result[16] != 2
                    || result[17] != 0 || (result[18] & 255) != 183 || result[19] != 0) {
                return null;
            }
            String actualHash = StorageContract.sha256Hex(result);
            return actualHash.equals(manifest.getProperty("sha256")) ? result : null;
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    static String formatAudioRelayEvent(String event, String detail) {
        return "audio-relay " + event + (detail == null || detail.isEmpty() ? "" : " " + detail);
    }

    static String audioConsumerSocketName(String instanceId, String launchGeneration) {
        return QemuInstanceLauncher.audioConsumerSocketName(instanceId, launchGeneration);
    }

    // Host transport must not be initialized by the public channel, even when an Activity
    // is invoked outside the normal capability-gated UI.
    static boolean isUmlDesktopTransportEnabledForBuild() {
        return BuildConfig.IS_ISOLATED_QA_BUILD;
    }

    static RfbDisplayChannel.Streams openUmlDisplayStreams(UmlPasstNetwork network)
            throws IOException {
        network.start();
        network.awaitReady(UML_LOOPBACK_READY_TIMEOUT_MS);
        Socket socket = network.openAuthenticatedGuestLoopback(UmlNetworkProfile.GUEST_DISPLAY_RELAY_PORT);
        try {
            return new RfbDisplayChannel.Streams(
                    socket.getInputStream(), socket.getOutputStream(), socket);
        } catch (IOException | RuntimeException failure) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Best-effort cleanup of opened loopback socket.
            }
            throw failure;
        }
    }

    private static StreamConnection openUmlAudioStream(UmlPasstNetwork network, Session session)
            throws IOException {
        if (session.closed.get()) {
            throw new IOException("UML session closed");
        }
        network.start();
        network.awaitReady(UML_LOOPBACK_READY_TIMEOUT_MS);
        Socket socket = network.openAuthenticatedGuestLoopback(UmlNetworkProfile.GUEST_AUDIO_RELAY_PORT);
        return new SocketStreamConnection(socket);
    }

    private static final class SocketStreamConnection implements StreamConnection {
        private final Socket socket;

        SocketStreamConnection(Socket socket) {
            this.socket = Objects.requireNonNull(socket, "socket");
        }

        @Override
        public InputStream inputStream() throws IOException {
            return socket.getInputStream();
        }

        @Override
        public OutputStream outputStream() throws IOException {
            return socket.getOutputStream();
        }

        @Override
        public void close() throws IOException {
            try {
                socket.shutdownInput();
            } catch (IOException | RuntimeException ignored) {
                // Best-effort half-close to wake blocked stream reads.
            }
            try {
                socket.shutdownOutput();
            } catch (IOException | RuntimeException ignored) {
                // Best-effort half-close before closing the socket.
            }
            socket.close();
        }
    }

    static RuntimeProcessSupervisor.StopResult mapStopResult(UmlRuntimeSupervisor.StopResult result) {
        return switch (result) {
            case CONFIRMED -> RuntimeProcessSupervisor.StopResult.CONFIRMED;
            case UNCONFIRMED -> RuntimeProcessSupervisor.StopResult.UNCONFIRMED;
            case ALREADY_STOPPED -> RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED;
        };
    }

    /** Standalone UML session owning PTY, Bridge v1 client, ephemeral root, and reservation. */
    public static final class Session implements ExecutionSession, RuntimeOwnedSession, ArchPowerGuard.Owner {
        private ArchPowerGuard archGuard;
        private UmlPreflightCache.Boot bootKey;

        @Override public ArchPowerGuard archPowerGuard() { return archGuard; }
        @Override public TerminalPtyHub secondaryTerminals() {
            return handle instanceof TerminalPtyHub.Source source ? source.terminalHub() : null;
        }

        private final String instanceId;
        private final String generation;
        private final String kernelProfile;
        private LocalEditorService editor;
        private final UmlProcessHandle handle;
        private final UmlPasstNetwork network;
        private final Path ephemeralRootDir;
        private final UmlReadinessTracker readinessTracker;
        private final LaunchTimeline timeline;
        private final LaunchStageObserver stageObserver;
        private final LongSupplier monotonicNanos;
        private final long channelsCloseTimeoutMs;
        private final long terminateGraceMs;
        private final long closeGraceMs;
        private final UmlRuntimeSupervisor supervisor;
        private final UmlDisplaySession displayChannel;
        private final UmlShmDisplayLayout.LayoutPaths displayShmLayout;
        private final BooleanSupplier qaDesktopSwitchProvider;

        private final Object bridgeLock = new Object();
        private final Object terminateLock = new Object();
        private final AtomicBoolean bridgeServing = new AtomicBoolean(false);
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean poweroffAttempted = new AtomicBoolean(false);
        private final AtomicBoolean terminalEofHandled = new AtomicBoolean(false);
        private final AtomicBoolean systemdReadyMarked = new AtomicBoolean(false);
        private final java.util.concurrent.CountDownLatch powerDownLatch =
                new java.util.concurrent.CountDownLatch(1);
        private volatile boolean kernelPowerDownObserved;
        private volatile ShutdownEvidence lastShutdownEvidence;
        private BridgeClient bridgeClient;
        private volatile BridgeControl.Clipboard clipboardBridge;
        private volatile AudioHostRelay audioRelay;
        private volatile String audioConsumerSocketName;
        private final AtomicBoolean desktopAudioRelayReady = new AtomicBoolean(false);
        private volatile boolean desktopFeatureReady;
        private final UmlGpuCapabilityEvaluator.Assessment umlGpuPreLaunchAssessment;
        private final boolean umlGpuUserEnabled;
        private final Object umlGpuLock = new Object();
        private volatile UmlGpuBackendSupervisor.State umlGpuHostState;
        private final UmlGpuBackendSupervisor gpuSupervisor;
        private final LoopbackEndpointRegistry.EndpointLease gpuPortLease;
        private final LoopbackEndpointRegistry endpointRegistry;
        private final Path extraBootCredsDir;
        private volatile long gpuDaemonPid;
        private volatile HostCompositorBridge hostCompositorBridge;
        private volatile Consumer<UmlGpuCapabilityEvaluator.RuntimeVerdict> umlGpuVerdictChangeListener;
        private final AtomicReference<UmlGpuCapabilityEvaluator.RuntimeVerdict> umlGpuRuntimeVerdict =
                new AtomicReference<>();

        Session(
                String instanceId,
                String generation,
                UmlProcessHandle handle,
                UmlPasstNetwork network,
                Path ephemeralRootDir,
                UmlRootReservationRegistry reservationRegistry,
                UmlRootReservationRegistry.Reservation reservation,
                UmlReadinessTracker readinessTracker,
                LaunchTimeline timeline,
                LaunchStageObserver baseStageTrace,
                LongSupplier monotonicNanos,
                long forceWaitMs,
                long channelsCloseTimeoutMs,
                long terminateGraceMs,
                long closeGraceMs) {
            this(
                    instanceId,
                    generation,
                    handle,
                    network,
                    ephemeralRootDir,
                    reservationRegistry,
                    reservation,
                    null,
                    null,
                    readinessTracker,
                    timeline,
                    baseStageTrace,
                    monotonicNanos,
                    forceWaitMs,
                    channelsCloseTimeoutMs,
                    terminateGraceMs,
                    closeGraceMs,
                    null);
        }

        Session(
                String instanceId,
                String generation,
                UmlProcessHandle handle,
                UmlPasstNetwork network,
                Path ephemeralRootDir,
                UmlRootReservationRegistry reservationRegistry,
                UmlRootReservationRegistry.Reservation reservation,
                UmlInstanceBudget instanceBudget,
                UmlInstanceBudget.MemoryLease memoryLease,
                UmlReadinessTracker readinessTracker,
                LaunchTimeline timeline,
                LaunchStageObserver baseStageTrace,
                LongSupplier monotonicNanos,
                long forceWaitMs,
                long channelsCloseTimeoutMs,
                long terminateGraceMs,
                long closeGraceMs,
                String kernelProfile) {
            this(
                    instanceId,
                    generation,
                    handle,
                    network,
                    ephemeralRootDir,
                    reservationRegistry,
                    reservation,
                    instanceBudget,
                    memoryLease,
                    readinessTracker,
                    timeline,
                    baseStageTrace,
                    monotonicNanos,
                    forceWaitMs,
                    channelsCloseTimeoutMs,
                    terminateGraceMs,
                    closeGraceMs,
                    kernelProfile,
                    null,
                    null,
                    DesktopEntryPolicy::isQaDesktopEntryEnabled);
        }

        Session(
                String instanceId,
                String generation,
                UmlProcessHandle handle,
                UmlPasstNetwork network,
                Path ephemeralRootDir,
                UmlRootReservationRegistry reservationRegistry,
                UmlRootReservationRegistry.Reservation reservation,
                UmlInstanceBudget instanceBudget,
                UmlInstanceBudget.MemoryLease memoryLease,
                UmlReadinessTracker readinessTracker,
                LaunchTimeline timeline,
                LaunchStageObserver baseStageTrace,
                LongSupplier monotonicNanos,
                long forceWaitMs,
                long channelsCloseTimeoutMs,
                long terminateGraceMs,
                long closeGraceMs,
                String kernelProfile,
                RfbDisplayChannel.StreamConnector displayConnector,
                String displayToken,
                BooleanSupplier qaDesktopSwitchProvider) {
            this(
                    instanceId,
                    generation,
                    handle,
                    network,
                    ephemeralRootDir,
                    reservationRegistry,
                    reservation,
                    instanceBudget,
                    memoryLease,
                    readinessTracker,
                    timeline,
                    baseStageTrace,
                    monotonicNanos,
                    forceWaitMs,
                    channelsCloseTimeoutMs,
                    terminateGraceMs,
                    closeGraceMs,
                    kernelProfile,
                    displayConnector,
                    displayToken,
                    qaDesktopSwitchProvider,
                    null,
                    true,
                    UmlGpuBackendSupervisor.State.RUNNING,
                    false);
        }

        Session(
                String instanceId,
                String generation,
                UmlProcessHandle handle,
                UmlPasstNetwork network,
                Path ephemeralRootDir,
                UmlRootReservationRegistry reservationRegistry,
                UmlRootReservationRegistry.Reservation reservation,
                UmlInstanceBudget instanceBudget,
                UmlInstanceBudget.MemoryLease memoryLease,
                UmlReadinessTracker readinessTracker,
                LaunchTimeline timeline,
                LaunchStageObserver baseStageTrace,
                LongSupplier monotonicNanos,
                long forceWaitMs,
                long channelsCloseTimeoutMs,
                long terminateGraceMs,
                long closeGraceMs,
                String kernelProfile,
                RfbDisplayChannel.StreamConnector displayConnector,
                String displayToken,
                BooleanSupplier qaDesktopSwitchProvider,
                UmlGpuCapabilityEvaluator.Assessment umlGpuPreLaunchAssessment,
                boolean umlGpuUserEnabled,
                UmlGpuBackendSupervisor.State umlGpuHostState,
                boolean initializeUmlGpuVerdict) {
            this(
                    instanceId,
                    generation,
                    handle,
                    network,
                    ephemeralRootDir,
                    null,
                    null,
                    reservationRegistry,
                    reservation,
                    instanceBudget,
                    memoryLease,
                    readinessTracker,
                    timeline,
                    baseStageTrace,
                    monotonicNanos,
                    forceWaitMs,
                    channelsCloseTimeoutMs,
                    terminateGraceMs,
                    closeGraceMs,
                    kernelProfile,
                    displayConnector,
                    displayToken,
                    null,
                    null,
                    qaDesktopSwitchProvider,
                    umlGpuPreLaunchAssessment,
                    umlGpuUserEnabled,
                    umlGpuHostState,
                    null,
                    null,
                    null,
                    -1L,
                    initializeUmlGpuVerdict);
        }

        Session(
                String instanceId,
                String generation,
                UmlProcessHandle handle,
                UmlPasstNetwork network,
                Path ephemeralRootDir,
                Path extraBootCredsDir,
                UmlShmDisplayLayout.LayoutPaths displayShmLayout,
                UmlRootReservationRegistry reservationRegistry,
                UmlRootReservationRegistry.Reservation reservation,
                UmlInstanceBudget instanceBudget,
                UmlInstanceBudget.MemoryLease memoryLease,
                UmlReadinessTracker readinessTracker,
                LaunchTimeline timeline,
                LaunchStageObserver baseStageTrace,
                LongSupplier monotonicNanos,
                long forceWaitMs,
                long channelsCloseTimeoutMs,
                long terminateGraceMs,
                long closeGraceMs,
                String kernelProfile,
                RfbDisplayChannel.StreamConnector displayConnector,
                String displayToken,
                UmlShmDisplayChannel.ShmRegionMapper shmRegionMapper,
                BooleanSupplier preferShmSupplier,
                BooleanSupplier qaDesktopSwitchProvider,
                UmlGpuCapabilityEvaluator.Assessment umlGpuPreLaunchAssessment,
                boolean umlGpuUserEnabled,
                UmlGpuBackendSupervisor.State umlGpuHostState,
                UmlGpuBackendSupervisor gpuSupervisor,
                LoopbackEndpointRegistry.EndpointLease gpuPortLease,
                LoopbackEndpointRegistry endpointRegistry,
                long gpuDaemonPid,
                boolean initializeUmlGpuVerdict) {
            this.instanceId = instanceId;
            this.generation = generation;
            this.kernelProfile = kernelProfile;
            this.handle = handle;
            this.network = network;
            this.ephemeralRootDir = ephemeralRootDir;
            this.extraBootCredsDir = extraBootCredsDir;
            this.displayShmLayout = displayShmLayout;
            this.readinessTracker = readinessTracker;
            this.umlGpuPreLaunchAssessment = umlGpuPreLaunchAssessment;
            this.umlGpuUserEnabled = umlGpuUserEnabled;
            this.umlGpuHostState =
                    umlGpuHostState != null
                            ? umlGpuHostState
                            : UmlGpuBackendSupervisor.State.UNAVAILABLE;
            this.gpuSupervisor = gpuSupervisor;
            this.gpuPortLease = gpuPortLease;
            this.endpointRegistry = endpointRegistry;
            this.gpuDaemonPid =
                    this.umlGpuHostState == UmlGpuBackendSupervisor.State.RUNNING ? gpuDaemonPid : -1L;
            if (initializeUmlGpuVerdict) {
                this.umlGpuRuntimeVerdict.set(
                        UmlGpuCapabilityAdapter.assessRuntime(
                                this.umlGpuPreLaunchAssessment,
                                this.umlGpuUserEnabled,
                                this.umlGpuHostState,
                                null));
            }
            this.timeline = timeline;
            this.monotonicNanos = monotonicNanos;
            this.channelsCloseTimeoutMs = channelsCloseTimeoutMs;
            this.terminateGraceMs = terminateGraceMs;
            this.closeGraceMs = closeGraceMs;
            this.qaDesktopSwitchProvider =
                    qaDesktopSwitchProvider != null
                            ? qaDesktopSwitchProvider
                            : DesktopEntryPolicy::isQaDesktopEntryEnabled;
            this.displayChannel =
                    (displayConnector != null && BridgeHandshake.isCanonicalToken(displayToken))
                            ? new UmlDisplaySession(
                                    displayConnector,
                                    displayToken,
                                    this::bridgeClient,
                                    shmRegionMapper,
                                    preferShmSupplier)
                            : null;
            this.stageObserver = new GenerationAwareStageObserver(baseStageTrace);
            this.supervisor = new UmlRuntimeSupervisor(
                    handle,
                    this::closeChannelsQuietly,
                    () -> {
                        RuntimeException firstFailure = null;
                        try {
                            if (network != null) network.closeAfterGuestExit();
                        } catch (RuntimeException netFailure) {
                            firstFailure = netFailure;
                        }
                        try {
                            stopGpuSupervisorAndReleasePort();
                        } catch (RuntimeException gpuFailure) {
                            if (firstFailure == null) {
                                firstFailure = gpuFailure;
                            } else {
                                firstFailure.addSuppressed(gpuFailure);
                            }
                        }
                        try {
                            cleanupEphemeralRoot(ephemeralRootDir);
                            if (extraBootCredsDir != null && !extraBootCredsDir.equals(ephemeralRootDir)) {
                                cleanupEphemeralRoot(extraBootCredsDir);
                            }
                            if (displayShmLayout != null) {
                                UmlShmDisplayLayout.cleanup(displayShmLayout);
                            }
                        } catch (RuntimeException rootFailure) {
                            if (firstFailure == null) {
                                firstFailure = rootFailure;
                            } else {
                                firstFailure.addSuppressed(rootFailure);
                            }
                        } finally {
                            if (instanceBudget != null && memoryLease != null) {
                                instanceBudget.release(memoryLease);
                            }
                        }
                        if (firstFailure != null) {
                            throw firstFailure;
                        }
                    },
                    reservationRegistry,
                    reservation,
                    forceWaitMs,
                    channelsCloseTimeoutMs,
                    new TimelineStopObserver());
        }

        private void stopGpuSupervisorAndReleasePort() {
            boolean gpuUnconfirmed = false;
            if (gpuSupervisor != null) {
                UmlGpuBackendSupervisor.StopEvidence evidence =
                        gpuSupervisor.stop(UmlGpuBackendSupervisor.DEFAULT_FORCE_WAIT_MS);
                if (evidence.result() == UmlGpuBackendSupervisor.StopResult.UNCONFIRMED
                        || gpuSupervisor.residualProcessCount() != 0) {
                    gpuUnconfirmed = true;
                }
            }
            if (!gpuUnconfirmed) {
                if (gpuPortLease != null && endpointRegistry != null) {
                    endpointRegistry.release(gpuPortLease);
                }
                synchronized (umlGpuLock) {
                    gpuDaemonPid = -1L;
                    if (gpuSupervisor != null) {
                        umlGpuHostState = UmlGpuBackendSupervisor.State.STOPPED;
                    }
                }
            } else {
                throw new IllegalStateException("UML GPU host backend stop unconfirmed");
            }
        }

        private static void cleanupEphemeralRoot(Path dir) {
            if (dir == null) {
                return;
            }
            try {
                if (Files.isRegularFile(dir.resolve("bridge.token"), LinkOption.NOFOLLOW_LINKS)) {
                    deleteTempTree(dir);
                } else {
                    UmlEphemeralRootFixture.cleanup(dir);
                }
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        private void closeChannelsQuietly() {
            closed.set(true);
            desktopFeatureReady = false;
            desktopAudioRelayReady.set(false);
            synchronized (umlGpuLock) {
                umlGpuVerdictChangeListener = null;
                umlGpuRuntimeVerdict.set(null);
            }
            AudioHostRelay relay = audioRelay;
            audioRelay = null;
            audioConsumerSocketName = null;
            if (relay != null) {
                try {
                    relay.close();
                } catch (RuntimeException ignored) {
                    // Best-effort teardown of UML audio relay before network shutdown.
                }
            }
            HostCompositorBridge compositorToClose = hostCompositorBridge;
            hostCompositorBridge = null;
            if (compositorToClose != null) {
                try {
                    compositorToClose.close();
                } catch (RuntimeException ignored) {
                }
            }
            if (displayChannel != null) {
                try {
                    displayChannel.close();
                } catch (RuntimeException ignored) {
                    // Best-effort teardown of UML RFB display channel before network shutdown.
                }
            }
            BridgeClient client;
            synchronized (bridgeLock) {
                client = this.bridgeClient;
                this.bridgeClient = null;
            }
            try {
                handle.controlInput().close();
            } catch (IOException | RuntimeException ignored) {
                // Best-effort pipe unblock for BridgeClient response pump.
            }
            try {
                handle.controlOutput().close();
            } catch (IOException | RuntimeException ignored) {
                // Best-effort pipe unblock for BridgeClient response pump.
            }
            if (client != null) {
                try {
                    long readerWaitMs = Math.min(250L, Math.max(1L, channelsCloseTimeoutMs / 2L));
                    client.awaitDisconnectedReader(readerWaitMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        void attachHostCompositorBridge(HostCompositorBridge bridge) {
            this.hostCompositorBridge = bridge;
            if (displayChannel != null) {
                displayChannel.setHostCompositorBridge(bridge);
            }
        }

        public HostCompositorBridge hostCompositorBridge() {
            return hostCompositorBridge;
        }

        void attachAudioRelay(AudioHostRelay relay, String consumerSocketName) {
            this.audioRelay = relay;
            this.audioConsumerSocketName = consumerSocketName;
        }

        UmlReadinessTracker readinessTracker() {
            return readinessTracker;
        }

        UmlRuntimeSupervisor supervisor() {
            return supervisor;
        }

        Path ephemeralRootDir() {
            return ephemeralRootDir;
        }

        @Override
        public String launchGeneration() {
            return generation;
        }

        @Override
        public String kernelProfile() {
            return kernelProfile;
        }

        String generation() {
            return generation;
        }

        long guestPid() {
            return handle.pid();
        }

        private boolean isCurrentGeneration() {
            return !InstanceLaunchGuard.isSuperseded(instanceId, generation);
        }

        @Override
        public DisplayControl displayControl() {
            return displayChannel;
        }

        @Override
        public DisplayChannel displayChannel() {
            return displayChannel;
        }

        @Override
        public String audioConsumerSocketName() {
            return audioConsumerSocketName;
        }

        @Override
        public boolean connectDisplay(boolean keyboard, boolean unicodeText, boolean pointer) {
            return connectDisplayInternal(keyboard, unicodeText, pointer, false);
        }

        @Override
        public boolean reconnectDisplay(boolean keyboard, boolean unicodeText, boolean pointer) {
            return connectDisplayInternal(keyboard, unicodeText, pointer, true);
        }

        @Override
        public void onDisplayGenerationObserved(String generation) {
            if (displayChannel != null && !closed.get()) {
                displayChannel.onGenerationObserved(generation);
            }
        }

        @Override
        public boolean canUpdateCaptureOnLiveStream() {
            return displayChannel != null && !closed.get() && displayChannel.isShmActive();
        }

        @Override
        public boolean quiesceDisplayStreamForResize() {
            return displayChannel != null && !closed.get() && displayChannel.quiesceRfbForResize();
        }

        @Override
        public boolean requiresVerifiedCaptureGeneration() {
            return displayChannel != null && !closed.get();
        }

        @Override
        public long desktopTransportEpoch() {
            return network == null ? 0L : network.loopbackEpoch();
        }

        @Override
        public void observeDesktopAudioRelay(boolean ready) {
            if (closed.get()) {
                return;
            }
            if (!ready) {
                desktopAudioRelayReady.set(false);
                return;
            }
            if (desktopAudioRelayReady.compareAndSet(false, true)) {
                AudioHostRelay relay = this.audioRelay;
                if (relay != null) {
                    relay.wakeForVerifiedGuestAudio();
                }
            }
        }

        /** Last POSIX errno returned by SHM {@code munmap()} on teardown (0 == clean unmap). */
        public int lastSharedUnmapErrno() {
            return displayChannel != null ? displayChannel.lastSharedUnmapErrno() : 0;
        }

        /** Private SHM display layout prepared for this UML session, or null when unavailable. */
        public UmlShmDisplayLayout.LayoutPaths displayShmLayout() {
            return displayShmLayout;
        }

        private boolean connectDisplayInternal(
                boolean keyboard, boolean unicodeText, boolean pointer, boolean force) {
            if (displayChannel == null || closed.get()) {
                return false;
            }
            if (network != null) {
                network.start();
            }
            return displayChannel.connect(
                    new RfbDisplayChannel.InputCapabilities(keyboard, unicodeText, pointer), force);
        }

        @Override
        public String displayStatus() {
            return displayChannel == null ? "显示数据面不可用" : displayChannel.message();
        }

        @Override
        public void markDesktopFeatureReady(boolean ready) {
            this.desktopFeatureReady = ready;
        }

        /** Transport and installed feature readiness before opt-in to the isolated QA desktop. */
        boolean hasReadyDesktopTransport() {
            return displayChannel != null && !closed.get() && desktopFeatureReady;
        }

        @Override
        public UmlGpuCapabilityEvaluator.RuntimeVerdict umlGpuRuntimeVerdict() {
            return umlGpuRuntimeVerdict.get();
        }

        /** Active isolated host GPU daemon PID, or {@code -1L} when inactive/fallback/stopped. */
        public long getGpuDaemonPid() {
            if (closed.get()) {
                return -1L;
            }
            return umlGpuHostState == UmlGpuBackendSupervisor.State.RUNNING ? gpuDaemonPid : -1L;
        }

        /** Current host GPU backend supervisor state observed by this session. */
        public UmlGpuBackendSupervisor.State umlGpuHostState() {
            return umlGpuHostState;
        }

        /** Registers an optional listener notified immediately on live host GPU fallback transitions. */
        public void setUmlGpuVerdictChangeListener(
                Consumer<UmlGpuCapabilityEvaluator.RuntimeVerdict> listener) {
            synchronized (umlGpuLock) {
                this.umlGpuVerdictChangeListener = closed.get() ? null : listener;
            }
        }

        void onHostGpuSupervisorFallback(UmlGpuBackendSupervisor.GpuDiagnosticEvent event) {
            final UmlGpuCapabilityEvaluator.RuntimeVerdict updated;
            final Consumer<UmlGpuCapabilityEvaluator.RuntimeVerdict> listener;
            synchronized (umlGpuLock) {
                if (closed.get()) {
                    return;
                }
                umlGpuHostState = UmlGpuBackendSupervisor.State.FALLBACK;
                gpuDaemonPid = -1L;
                updated = UmlGpuCapabilityAdapter.assessRuntime(
                        umlGpuPreLaunchAssessment,
                        umlGpuUserEnabled,
                        UmlGpuBackendSupervisor.State.FALLBACK,
                        null);
                umlGpuRuntimeVerdict.set(updated);
                listener = umlGpuVerdictChangeListener;
            }
            if (displayChannel != null) {
                displayChannel.setDesktopGpuEnabled(false);
                displayChannel.downgradeHostComposite(
                        HostCompositePolicy.ReasonCode.HOST_COMPOSITE_SOCKET_DISCONNECTED);
                displayChannel.setHostCompositorBridge(null);
            }
            HostCompositorBridge compositorToClose = hostCompositorBridge;
            hostCompositorBridge = null;
            if (compositorToClose != null) {
                try {
                    compositorToClose.close();
                } catch (RuntimeException ignored) {
                }
            }
            if (listener != null) {
                try {
                    listener.accept(updated);
                } catch (RuntimeException ignored) {
                    // Listener faults must never disrupt GPU crash fallback handling.
                }
            }
        }

        UmlGpuBackendSupervisor gpuSupervisorForTest() {
            return gpuSupervisor;
        }

        @Override
        public void updateUmlGpuRuntimeReceipt(UmlGpuRuntimeReceipt receipt) {
            synchronized (umlGpuLock) {
                if (closed.get()) {
                    return;
                }
                umlGpuRuntimeVerdict.set(
                        UmlGpuCapabilityAdapter.assessRuntime(
                                umlGpuPreLaunchAssessment,
                                umlGpuUserEnabled,
                                umlGpuHostState,
                                receipt));
            }
        }

        @Override
        public FullLinuxContract.CapabilityMatrix capabilityMatrix() {
            boolean rfbReady = qaDesktopSwitchProvider.getAsBoolean() && hasReadyDesktopTransport();
            SessionCapabilities declaration =
                    SessionCapabilities.builder(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
                            .ownership(SessionCapabilities.Ownership.RUNTIME_OWNED)
                            .terminal(true)
                            .bridge(true)
                            .display(rfbReady
                                    ? SessionCapabilities.DisplayTransport.RFB
                                    : SessionCapabilities.DisplayTransport.NONE)
                            .portForwarding(portForwardingEngine() != null)
                            .build();
            return FullLinuxContract.CapabilityMatrix.from(
                    declaration, FullLinuxContract.CapabilityMatrix.USER_MODE_KERNEL_ALLOWED_CAPABILITIES);
        }

        @Override
        public ServiceForward openServiceForward(int guestPort) throws IOException {
            if (editor == null || guestPort != LocalEditorService.PORT || closed.get() || !handle.isAlive()) {
                throw new IOException("private service unavailable");
            }
            return editor.open();
        }

        boolean privateServicesAvailable() {
            return editor != null && !closed.get() && handle.isAlive() && isCurrentGeneration();
        }

        public LocalEditorService editorService() {
            return privateServicesAvailable() ? editor : null;
        }

        @Override
        public PortForwardingEngine.Live portForwardingEngine() {
            return network != null && network.isRunning() ? network : null;
        }

        @Override
        public String networkDiagnostic() {
            UmlPasstNetwork.Status current = networkStatus();
            return current == UmlPasstNetwork.Status.READY
                    ? null
                    : "uml-network-" + current.name().toLowerCase(Locale.ROOT);
        }

        @Override
        public String networkStatusHint() {
            return liveNetworkHint(networkStatus(),
                    !closed.get() && isCurrentGeneration() && readinessTracker.snapshot().shellReady());
        }

        static String liveNetworkHint(UmlPasstNetwork.Status status, boolean shellReady) {
            String hint = UmlPasstNetwork.userStatusHint(status);
            return shellReady && (status == UmlPasstNetwork.Status.OFFLINE || status == UmlPasstNetwork.Status.NO_IPV4_DNS)
                    ? "本地终端已就绪。" + hint : hint;
        }

        UmlPasstNetwork.Status networkStatus() {
            return network == null ? UmlPasstNetwork.Status.TRANSPORT_UNAVAILABLE : network.status();
        }

        @Override
        public int waitFor() throws InterruptedException {
            return handle.waitFor();
        }

        @Override
        public boolean isRuntimeAlive() {
            return supervisor.isRuntimeAlive();
        }

        private boolean protectedArchOwner() {
            // The exit watcher must still release channels and the root after
            // waitFor(). isRuntimeAlive() also counts a held root reservation.
            return archGuard != null && handle.isAlive() && !archGuard.canTerminateLiveGuest()
                    && ExecutionSessionRegistry.get(instanceId) == this;
        }

        @Override
        public RuntimeProcessSupervisor.StopResult stopRuntime(long graceMs) {
            if (protectedArchOwner()) return RuntimeProcessSupervisor.StopResult.UNCONFIRMED;
            timeline.mark(LaunchTimeline.Stage.STOP_REQUESTED);
            stageObserver.onGate(ProductionStageRecorder.Stage.STOP_REQUESTED);
            UmlRuntimeSupervisor.StopEvidence evidence = supervisor.stop(graceMs);
            RuntimeProcessSupervisor.StopResult mapped = mapStopResult(evidence.result());
            if (mapped == RuntimeProcessSupervisor.StopResult.UNCONFIRMED) {
                timeline.markStopUnconfirmed();
            } else {
                timeline.markStopConfirmed(mapped);
                stageObserver.onStopFact(ProductionStageRecorder.StopFact.OWNED_VM_STOPPED);
                stageObserver.onFinish();
                timeline.finish();
            }
            return mapped;
        }

        /** Outcome of the guest Bridge {@code POWER poweroff} phase inside {@link #terminate()}. */
        enum GuestPoweroffOutcome {
            ACCEPTED,
            REJECTED,
            TRANSPORT_FAILED,
            SKIPPED_NOT_AUTHENTICATED,
            SKIPPED_ALREADY_EXITED,
            SKIPPED_CLOSED,
            SKIPPED_DUPLICATE
        }

        /** Structured shutdown ordering record distinguishing guest poweroff from host fallback stop. */
        static final class ShutdownEvidence {
            private final GuestPoweroffOutcome guestPoweroffOutcome;
            private final String failureDetail;
            private final boolean guestExitedBeforeHostStop;
            private final boolean hostFallbackStopUsed;
            private final RuntimeProcessSupervisor.StopResult stopResult;
            private final boolean rootReleased;

            ShutdownEvidence(
                    GuestPoweroffOutcome guestPoweroffOutcome,
                    String failureDetail,
                    boolean guestExitedBeforeHostStop,
                    boolean hostFallbackStopUsed,
                    RuntimeProcessSupervisor.StopResult stopResult,
                    boolean rootReleased) {
                this.guestPoweroffOutcome = Objects.requireNonNull(guestPoweroffOutcome, "guestPoweroffOutcome");
                this.failureDetail = failureDetail;
                this.guestExitedBeforeHostStop = guestExitedBeforeHostStop;
                this.hostFallbackStopUsed = hostFallbackStopUsed;
                this.stopResult = Objects.requireNonNull(stopResult, "stopResult");
                this.rootReleased = rootReleased;
            }

            GuestPoweroffOutcome guestPoweroffOutcome() { return guestPoweroffOutcome; }
            String failureDetail() { return failureDetail; }
            boolean guestExitedBeforeHostStop() { return guestExitedBeforeHostStop; }
            boolean hostFallbackStopUsed() { return hostFallbackStopUsed; }
            RuntimeProcessSupervisor.StopResult stopResult() { return stopResult; }
            boolean rootReleased() { return rootReleased; }
        }

        ShutdownEvidence lastShutdownEvidence() {
            return lastShutdownEvidence;
        }

        @Override
        public void terminate() throws IOException {
            ArchPowerGuard.power(this, true, this::terminateChecked);
        }

        private void terminateChecked() throws IOException {
            synchronized (terminateLock) {
                GuestPoweroffOutcome poweroffOutcome;
                String failureDetail = null;
                boolean waitForGracefulExit = false;

                BridgeClient client;
                synchronized (bridgeLock) {
                    client = this.bridgeClient;
                }

                if (closed.get()) {
                    poweroffOutcome = GuestPoweroffOutcome.SKIPPED_CLOSED;
                } else if (!handle.isAlive()) {
                    poweroffOutcome = GuestPoweroffOutcome.SKIPPED_ALREADY_EXITED;
                } else if (client == null || !client.isControlAuthenticated()) {
                    poweroffOutcome = GuestPoweroffOutcome.SKIPPED_NOT_AUTHENTICATED;
                } else if (!poweroffAttempted.compareAndSet(false, true)) {
                    poweroffOutcome = GuestPoweroffOutcome.SKIPPED_DUPLICATE;
                } else {
                    try {
                        BridgeClient.Result powerResult =
                                client.power(BridgeControl.PowerAction.POWEROFF);
                        if (powerResult != null && powerResult.accepted()) {
                            poweroffOutcome = GuestPoweroffOutcome.ACCEPTED;
                            waitForGracefulExit = true;
                        } else {
                            poweroffOutcome = GuestPoweroffOutcome.REJECTED;
                            failureDetail = powerResult == null ? "null-result" : powerResult.responseKind();
                        }
                    } catch (IOException | RuntimeException failure) {
                        poweroffOutcome = GuestPoweroffOutcome.TRANSPORT_FAILED;
                        failureDetail = failure.getClass().getSimpleName();
                    }
                }

                if (waitForGracefulExit) {
                    try {
                        awaitPowerDownOrExit(Math.max(terminateGraceMs, SYSTEMD_POWEROFF_WAIT_MS));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }

                boolean guestExitedBeforeHostStop = !handle.isAlive();
                RuntimeProcessSupervisor.StopResult stopResult = stopRuntime(terminateGraceMs);
                UmlRuntimeSupervisor.StopEvidence supervisorEvidence = supervisor.lastEvidence();
                boolean hostFallbackStopUsed =
                        supervisorEvidence != null
                                && (supervisorEvidence.result() == UmlRuntimeSupervisor.StopResult.CONFIRMED
                                        || supervisorEvidence.forced()
                                        || !guestExitedBeforeHostStop);
                boolean rootReleased = supervisorEvidence != null && supervisorEvidence.rootReleased();
                ShutdownEvidence previous = this.lastShutdownEvidence;
                boolean isRepeatNoOp =
                        poweroffOutcome == GuestPoweroffOutcome.SKIPPED_CLOSED
                                || poweroffOutcome == GuestPoweroffOutcome.SKIPPED_ALREADY_EXITED
                                || poweroffOutcome == GuestPoweroffOutcome.SKIPPED_DUPLICATE;
                if (previous == null
                        || !isRepeatNoOp
                        || previous.stopResult() == RuntimeProcessSupervisor.StopResult.UNCONFIRMED) {
                    this.lastShutdownEvidence = new ShutdownEvidence(
                            poweroffOutcome,
                            failureDetail,
                            guestExitedBeforeHostStop,
                            hostFallbackStopUsed,
                            stopResult,
                            rootReleased);
                }
                if (stopResult == RuntimeProcessSupervisor.StopResult.UNCONFIRMED) {
                    throw new IOException("UML virtual machine stop was not confirmed");
                }
            }
        }

        @Override
        public void close() {
            if (protectedArchOwner()) return;
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            stopRuntime(closeGraceMs);
        }

        @Override
        public OutputStream terminalInput() throws IOException {
            return handle.terminalInput();
        }

        @Override
        public InputStream terminalOutput() throws IOException {
            InputStream raw = handle.terminalOutput();
            final StringBuilder markerTail = new StringBuilder();
            return new FilterInputStream(raw) {
                @Override
                public int read() throws IOException {
                    int value = super.read();
                    if (value == -1) {
                        onTerminalEof();
                    } else {
                        observeTerminalMarkerChar((char) (value & 0xFF), markerTail);
                    }
                    return value;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    int count = super.read(b, off, len);
                    if (count == -1) {
                        onTerminalEof();
                    } else if (count > 0) {
                        for (int i = 0; i < count; i++) {
                            observeTerminalMarkerChar((char) (b[off + i] & 0xFF), markerTail);
                        }
                    }
                    return count;
                }
            };
        }

        private void observeTerminalMarkerChar(char ch, StringBuilder tail) {
            if (kernelPowerDownObserved && systemdReadyMarked.get()) {
                return;
            }
            tail.append(ch);
            if (tail.length() > 64) {
                tail.delete(0, tail.length() - 64);
            }
            if (!systemdReadyMarked.get()
                    && ch == '\u0007'
                    && tail.indexOf("\u001b]133;O;orchestella=systemd-ready\u0007") >= 0) {
                markSystemdReady();
            }
            if (!kernelPowerDownObserved && (ch == '\n' || ch == '\r')) {
                if (tail.indexOf("reboot: Power down") >= 0) {
                    kernelPowerDownObserved = true;
                    powerDownLatch.countDown();
                }
            }
        }

        boolean awaitPowerDownOrExit(long timeoutMs) throws InterruptedException {
            long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
            while (System.nanoTime() < deadlineNanos) {
                if (!handle.isAlive()) {
                    return true;
                }
                if (kernelPowerDownObserved) {
                    if (handle.isAlive()) {
                        Thread.sleep(150L);
                    }
                    return true;
                }
                long remainingMs = Math.min(50L,
                        Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())));
                powerDownLatch.await(remainingMs, TimeUnit.MILLISECONDS);
            }
            return !handle.isAlive() || kernelPowerDownObserved;
        }

        private void onTerminalEof() {
            if (terminalEofHandled.compareAndSet(false, true)) {
                UmlRuntimeSupervisor.StopEvidence evidence = supervisor.signalTerminalEof();
                if (evidence != null
                        && evidence.result() != UmlRuntimeSupervisor.StopResult.UNCONFIRMED) {
                    timeline.markStopConfirmed(mapStopResult(evidence.result()));
                    timeline.finish();
                }
            }
        }

        @Override
        public OutputStream controlInput() throws IOException {
            return handle.controlInput();
        }

        @Override
        public InputStream controlOutput() throws IOException {
            return handle.controlOutput();
        }

        @Override
        public boolean resizeTerminalHost(int columns, int rows) {
            return handle.resizeTerminal(columns, rows);
        }

        @Override
        public BridgeClient bridgeClient() {
            synchronized (bridgeLock) {
                if (closed.get()) {
                    return null;
                }
                if (bridgeClient == null) {
                    try {
                        bridgeClient = new BridgeClient(
                                new PreAuthHelloEchoFilterInputStream(controlOutput()),
                                controlInput());
                    } catch (IOException unavailable) {
                        return null;
                    }
                }
                return bridgeClient;
            }
        }

        @Override
        public boolean recoverControlChannel() {
            return false;
        }

        @Override
        public void registerClipboardBridge(BridgeControl.Clipboard clipboard) {
            this.clipboardBridge = clipboard;
        }

        @Override
        public BridgeControl.Clipboard clipboardBridge() {
            return this.clipboardBridge;
        }

        @Override
        public boolean markBridgeServing() {
            return bridgeServing.compareAndSet(false, true);
        }

        LaunchTimeline launchTimeline() {
            return timeline;
        }

        @Override
        public LaunchStageObserver launchStageObserver() {
            return stageObserver;
        }

        @Override
        public void markShellReady() {
            if (!isCurrentGeneration()) {
                readinessTracker.markBridgeRejected(
                        generation,
                        UmlReadinessTracker.RejectionReason.STALE_GENERATION,
                        monotonicNanos.getAsLong());
                return;
            }
            if (network != null && !closed.get()) {
                network.start();
            }
            AudioHostRelay relay = this.audioRelay;
            if (relay != null && !closed.get()) {
                relay.reconnectTransport();
            }
            long nowNanos = monotonicNanos.getAsLong();
            boolean firstPrompt = !readinessTracker.snapshot().shellPromptObserved();
            boolean promoted = readinessTracker.markShellReady(generation, nowNanos);
            if (firstPrompt && readinessTracker.snapshot().shellPromptObserved()) {
                long startedMs = timeline.elapsedMs(LaunchTimeline.Stage.UML_STARTED);
                if (startedMs >= 0L) {
                    long deltaSinceProcess = Math.max(
                            0L,
                            (nowNanos - readinessTracker.snapshot().processStartedNanos()) / 1_000_000L);
                    timeline.notePhase("shell-prompt-observed", startedMs + deltaSinceProcess);
                }
            }
            if (promoted) {
                publishShellReady();
            }
        }

        private void publishShellReady() {
            timeline.mark(LaunchTimeline.Stage.SHELL_READY);
            if (bootKey != null && !closed.get() && isCurrentGeneration()) {
                UmlPreflightCache.PROCESS.observe(bootKey, readinessTracker.snapshot());
            }
            if (network != null && editor != null) network.shellReady(generation, this::privateServicesAvailable);
        }

        public void markSystemdReady() {
            if (!isCurrentGeneration()) {
                return;
            }
            systemdReadyMarked.set(true);
            if (readinessTracker.markSystemdReady(generation, monotonicNanos.getAsLong())) {
                timeline.mark(LaunchTimeline.Stage.SYSTEMD_READY);
            }
        }

        private final class GenerationAwareStageObserver implements LaunchStageObserver {
            private final LaunchStageObserver delegate;

            GenerationAwareStageObserver(LaunchStageObserver delegate) {
                this.delegate = delegate;
            }

            @Override
            public void onGate(ProductionStageRecorder.Stage stage) {
                if (!isCurrentGeneration()) {
                    return;
                }
                delegate.onGate(stage);
            }

            @Override
            public void onGateAuthenticated(ProductionStageRecorder.Stage stage) {
                if (!isCurrentGeneration()) {
                    readinessTracker.markBridgeRejected(
                            generation,
                            UmlReadinessTracker.RejectionReason.STALE_GENERATION,
                            monotonicNanos.getAsLong());
                    return;
                }
                delegate.onGateAuthenticated(stage);
                if (stage == ProductionStageRecorder.Stage.AGENT_AUTHENTICATED) {
                    if (readinessTracker.markBridgeReady(generation, monotonicNanos.getAsLong())) {
                        timeline.mark(LaunchTimeline.Stage.BRIDGE_READY);
                        if (readinessTracker.snapshot().shellReady()) {
                            publishShellReady();
                        }
                    }
                }
            }

            @Override
            public void onFallback(ProductionStageRecorder.Failure failure) {
                if (!isCurrentGeneration()) {
                    return;
                }
                delegate.onFallback(failure);
            }

            @Override
            public void onFailure(ProductionStageRecorder.Failure failure) {
                if (!isCurrentGeneration()) {
                    return;
                }
                delegate.onFailure(failure);
                if (failure == ProductionStageRecorder.Failure.READINESS_FAILED) {
                    BridgeClient client;
                    synchronized (bridgeLock) {
                        client = Session.this.bridgeClient;
                    }
                    UmlReadinessTracker.RejectionReason reason =
                            client != null && "failed".equals(client.readinessState())
                                    ? UmlReadinessTracker.RejectionReason.TIMEOUT
                                    : UmlReadinessTracker.RejectionReason.UNAUTHORIZED;
                    readinessTracker.markBridgeRejected(
                            generation,
                            reason,
                            monotonicNanos.getAsLong());
                }
            }

            @Override
            public void onCancel() {
                if (!isCurrentGeneration()) {
                    return;
                }
                readinessTracker.cancel(generation, monotonicNanos.getAsLong());
                delegate.onCancel();
            }

            @Override
            public void onStopFact(ProductionStageRecorder.StopFact fact) {
                delegate.onStopFact(fact);
            }

            @Override
            public void onFinish() {
                delegate.onFinish();
            }
        }

        private final class TimelineStopObserver implements UmlRuntimeSupervisor.StopObserver {
            @Override
            public void onProcessReaped(long pid, int exitCode) {
                timeline.mark(LaunchTimeline.Stage.EXIT_OBSERVED);
            }

            @Override
            public void onChannelsReleased(boolean released) {}

            @Override
            public void onResourcesReleased(boolean released) {}

            @Override
            public void onRootReleased(boolean released) {}
        }
    }

    /**
     * Filters early UML {@code /dev/ttyS0} kernel echo of host {@code HELLO} lines (and blank
     * CRLF/LF lines) before the guest emits {@code READY 1}, preventing {@link BridgeClient} from
     * treating its own echoed handshake as an unauthenticated guest request. Passes every error,
     * post-ready frame, and oversized line through unchanged.
     */
    static final class PreAuthHelloEchoFilterInputStream extends InputStream {
        private static final int MAX_PRE_AUTH_LINE_BYTES = 4096;

        private final InputStream delegate;
        private byte[] pending = new byte[0];
        private int pendingPos;
        private boolean passthrough;

        PreAuthHelloEchoFilterInputStream(InputStream delegate) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
        }

        @Override
        public int read() throws IOException {
            if (pendingPos < pending.length) {
                return pending[pendingPos++] & 0xFF;
            }
            if (passthrough) {
                return delegate.read();
            }
            if (!fillPreAuthBuffer()) {
                return -1;
            }
            return pending[pendingPos++] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (b == null) {
                throw new NullPointerException("b");
            }
            if (off < 0 || len < 0 || len > b.length - off) {
                throw new IndexOutOfBoundsException("invalid offset/length");
            }
            if (len == 0) {
                return 0;
            }
            if (pendingPos < pending.length) {
                int count = Math.min(len, pending.length - pendingPos);
                System.arraycopy(pending, pendingPos, b, off, count);
                pendingPos += count;
                return count;
            }
            if (passthrough) {
                return delegate.read(b, off, len);
            }
            if (!fillPreAuthBuffer()) {
                return -1;
            }
            int count = Math.min(len, pending.length - pendingPos);
            System.arraycopy(pending, pendingPos, b, off, count);
            pendingPos += count;
            return count;
        }

        @Override
        public int available() throws IOException {
            int buffered = pending.length - pendingPos;
            return buffered > 0 ? buffered : delegate.available();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        private boolean fillPreAuthBuffer() throws IOException {
            while (true) {
                ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(128);
                boolean hitNewline = false;
                while (lineBuf.size() < MAX_PRE_AUTH_LINE_BYTES) {
                    int value = delegate.read();
                    if (value < 0) {
                        break;
                    }
                    lineBuf.write(value);
                    if (value == '\n') {
                        hitNewline = true;
                        break;
                    }
                }
                byte[] raw = lineBuf.toByteArray();
                if (raw.length == 0) {
                    passthrough = true;
                    return false;
                }
                if (!hitNewline) {
                    if (lineBuf.size() >= MAX_PRE_AUTH_LINE_BYTES) {
                        passthrough = true;
                    }
                    pending = raw;
                    pendingPos = 0;
                    return true;
                }
                String trimmed = new String(raw, StandardCharsets.US_ASCII).trim();
                if (trimmed.isEmpty() || isEchoedHello(trimmed)) {
                    continue;
                }
                if (trimmed.startsWith("ORCHESTELLA/READY ")
                        || trimmed.startsWith("DROIDLAYER/READY ")) {
                    passthrough = true;
                }
                pending = raw;
                pendingPos = 0;
                return true;
            }
        }

        private static boolean isEchoedHello(String trimmed) {
            return "ORCHESTELLA/HELLO".equals(trimmed)
                    || "DROIDLAYER/HELLO".equals(trimmed)
                    || trimmed.startsWith("ORCHESTELLA/HELLO ")
                    || trimmed.startsWith("DROIDLAYER/HELLO ");
        }
    }
}
