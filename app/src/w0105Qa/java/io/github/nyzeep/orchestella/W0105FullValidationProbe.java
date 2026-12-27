package io.github.nyzeep.orchestella;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.system.Os;
import android.system.StructStat;
import android.view.KeyEvent;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.StaleObjectException;
import androidx.test.uiautomator.UiObject2;
import io.github.nyzeep.orchestella.W0204FlutterEvidence.State;
import io.github.nyzeep.orchestella.flutterbridge.WorkstationRoute;
import io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator;
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import io.github.nyzeep.orchestella.runtime.contract.Protocol;
import io.github.nyzeep.orchestella.runtime.contract.StorageContract;
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig;
import io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry;
import io.github.nyzeep.orchestella.runtime.distro.DistroManifest;
import io.github.nyzeep.orchestella.runtime.distro.OfficialDebianCatalog;
import io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog;
import io.github.nyzeep.orchestella.runtime.engineuml.CpioNewcToolExtractor;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceBudget;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlKernelPayloadContract;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlLaunchSpec;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlProcessHandle;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlRootReservationRegistry;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlRuntimeSupervisor;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlVolumeInspector;
import io.github.nyzeep.orchestella.runtime.instance.GatewaySlotArbiter;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle;
import io.github.nyzeep.orchestella.runtime.instance.InstanceStorageManager;
import io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig;
import io.github.nyzeep.orchestella.runtime.instance.features.GuestFeatureStatus;
import io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry;
import io.github.nyzeep.orchestella.runtime.network.PortForwardingManager;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Isolated QA 4 KB physical-device instrumentation probe for W01-05:
 * re-verifies the frozen qa.w0105 candidate end-to-end across ordinary QA entry,
 * Debian 13 + Docker full workload, foreground keepalive/reattach/reboot, fault/backup/lease
 * regressions, Alpine/QEMU compatibility, multi-window Debian launch distributions, and paired
 * fast-vs-full Alpine benchmarks.
 */
public final class W0105FullValidationProbe extends Instrumentation {
    private static final String DEBIAN_TAR = "debian-13-rootfs.tar.xz";
    private static final String UBUNTU_UML_TAR = "ubuntu-24.04.5-uml-arm64-rootfs.tar.gz";
    private static final String W0205_EVIDENCE_DIR = "w0205-evidence";
    private static final String W0205_STATE_FILE = "w0205-state.properties";
    private static final String W0205_APT_TEST_PACKAGE = "curl";
    private static final String W0206_EVIDENCE_DIR = "w0206-evidence";
    private static final String W0206_APK_TEST_PACKAGE = "curl";
    private static final String ALPINE_TAR = UmlKernelAssets.FastProfile.ROOTFS_TAR;
    private static final String ALPINE_SHA256 = UmlKernelAssets.FastProfile.pins().get(ALPINE_TAR);
    private static final long ALPINE_SIZE_BYTES = UmlKernelAssets.FastProfile.ROOTFS_TAR_SIZE_BYTES;
    private static final DistroManifest ALPINE_MANIFEST = new DistroManifest(
            "alpine",
            "3.22.2",
            "aarch64",
            "https://dl-cdn.alpinelinux.org/alpine/v3.22/releases/aarch64/" + ALPINE_TAR,
            ALPINE_TAR,
            ALPINE_SHA256,
            ALPINE_SIZE_BYTES);

    private static final long DISK_QUOTA_8G_BYTES = 8L * 1024L * 1024L * 1024L;
    private static final String BASE_IMAGE_TAR_NAME = "base-image-arm64.tar";
    private static final String BASE_IMAGE_TAR_SHA256 =
            "fec83b8e84be131f34159e4cfdedfac3825c167a2dc42bd6a3e93d11d7368582";
    private static final String BASE_IMAGE_ID =
            "sha256:171e65262c8018f8f09a360006af2acbb2c0c494cb2be933025b466ea3d672dc";
    private static final int GUEST_CONTAINER_HOST_PORT = 18_088;
    private static final int GUEST_DEAD_PORT = 18_099;
    private static final long PROVISION_PROMPT_TIMEOUT_MS = 360_000L;
    private static final long REBOOT_PROMPT_TIMEOUT_MS = 120_000L;
    private static final long ALPINE_PROMPT_TIMEOUT_MS = 90_000L;
    private static final long SYSTEMD_ACTIVE_TIMEOUT_MS = 45_000L;
    private static final long BRIDGE_TIMEOUT_MS = 30_000L;
    private static final long STOP_GRACE_MS = 8_000L;
    private static final int MAX_TIMEOUT_TAIL_CHARS = 4_096;
    // OSC may end with BEL or ST; the Arch console uses ST, so a BEL-only rule eats whole lines.
    private static final Pattern ANSI_ESCAPE_PATTERN = Pattern.compile(
            "\\u001B(?:\\[[0-9;?]*[A-Za-z]|\\][^\\u0007\\u001B]*(?:\\u0007|\\u001B\\\\))");
    /** Guest KEY=VALUE lines: W02·08's emit() strips URL/query punctuation. */
    private static final Pattern GUEST_FIELD_PATTERN =
            Pattern.compile("[A-Z][A-Z0-9_]*=[A-Za-z0-9_+.,:/-]+");
    /** Fedora's emit() keeps ? & @ % = so metalink/baseurl repository evidence survives the PTY. */
    private static final Pattern GUEST_FIELD_URL_PATTERN =
            Pattern.compile("[A-Z][A-Z0-9_]*=[A-Za-z0-9_+.,:/?&@%=-]+");
    /** Matches PTY resize evidence even when OSC 3008 shell integration shares the same line. */
    private static final Pattern PTY_TARGET_SIZE_PATTERN =
            Pattern.compile("(PTY_[A-Z0-9]+)=34 116");
    private static final Pattern PTY_ANY_SIZE_PATTERN =
            Pattern.compile("PTY_[A-Z0-9]+=[0-9]+ [0-9]+");

    private String stage = "init";
    private String action = "preflight";
    /** W02·04: live evidence flushed even when the action fails mid-flight. */
    private org.json.JSONObject w0204LiveEvidence;
    private String variant = "fast";
    private int iteration = 1;
    private int startIter = 1;
    private int pairIndex = 1;
    private int count = 30;    private int calibrationVcpu = 2;

    private boolean warmup = true;
    /** W02·08: operator asked to skip the SAF export/import leg (graded as DEGRADED_SAF_SKIPPED). */
    private boolean w0208SkipSaf;
    /** W02·08: which RPM 9.9 distro the lifecycle targets; each keeps its own evidence file. */
    private String w0208Distro = "almalinux";
    private boolean w0211UpdateXbps;
    private String w0208RunToken = "";
    private String w0207RunToken = "";
    private String w0207CacheMode = "";
    private String w0207CacheDigest = "";
    private boolean w0207ManualCreate;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        if (arguments != null) {
            action = arguments.getString("action", "preflight");
            variant = arguments.getString("variant", "fast");
            iteration = parsePositiveInt(arguments.getString("iteration", "1"), 1);
            startIter = parsePositiveInt(arguments.getString("start_iter", "1"), 1);
            pairIndex = parsePositiveInt(arguments.getString("pair_index", "1"), 1);
            count = parsePositiveInt(arguments.getString("count", "30"), 30);
            calibrationVcpu = parsePositiveInt(arguments.getString("vcpu", "2"), 2);
            warmup = !"false".equalsIgnoreCase(arguments.getString("warmup", "true"));
            w0208SkipSaf = "true".equalsIgnoreCase(arguments.getString("skip_saf", "false"));
            w0208Distro = arguments.getString("distro", "almalinux");
            w0211UpdateXbps = "true".equals(arguments.getString("w0211_update_xbps"));
            w0207RunToken = arguments.getString("w0207_run_token", "");
            w0207CacheMode = arguments.getString("w0207_cache_mode", "");
            w0207CacheDigest = arguments.getString("w0207_cache_sha256", "");
            w0207ManualCreate = "true".equals(arguments.getString("w0207_manual_create", "false"));
            // W02·08 passes w0208_run_token, W02·09 passes w0209_run_token, W02·10 passes
            // w0210_run_token, W02·11 passes w0211_run_token; whichever is present seeds the
            // shared 32-hex run token.
            w0208RunToken = arguments.getString("w0211_run_token",
                    arguments.getString("w0210_run_token",
                            arguments.getString("w0209_run_token",
                                    arguments.getString("w0208_run_token", ""))));
        }
        start();
    }

    @Override
    public void onStart() {
        Bundle result = new Bundle();
        int code = Activity.RESULT_CANCELED;
        try {
            Context target = getTargetContext();
            // W02·03: the guard stays fail-closed on the isolated QA channel while the QA
            // purpose became a build parameter (W02·01), so any .qa.<purpose> package passes
            // and non-QA packages (release/dev/foreign) are still refused.
            require(
                    BuildConfig.IS_ISOLATED_QA_BUILD
                            && target.getPackageName().matches(
                                    ".*\\.qa\\.[a-z0-9]{1,32}(?:\\.test)?"),
                    "w0105-build-guard");
            UmlInstanceLauncher.configureProcessBudget(target);
            switch (action) {
                case "preflight" -> runPreflight(target, result);
                case "normal_entry_check" -> runNormalEntryCheck(target, result);
                case "debian_full_chain" -> runDebianFullChain(target, result);
                case "fault_and_compat" -> runFaultAndCompat(target, result);
                case "debian_bench_prepare" -> runDebianBenchPrepare(target, result);
                case "debian_first_provision" -> runDebianFirstProvision(target);
                case "debian_cold_boot" -> runDebianBenchBoot(target, "cold_provisioned");
                case "debian_warm_restart" -> runDebianBenchBoot(target, "warm_restart");
                case "debian_warm_restart_batch" -> runDebianWarmRestartBatch(target, result);
                case "debian_warm_reconnect" -> runDebianWarmReconnect(target);
                case "debian_vcpu_calibration" -> runDebianVcpuCalibration(target);
                case "alpine_paired_prepare" -> runAlpinePairedPrepare(target, result);
                case "alpine_paired_cold" -> runAlpinePairedCold(target);
                case "alpine_paired_warm_pair" -> runAlpinePairedWarmPair(target);
                case "alpine_paired_warm_batch" -> runAlpinePairedWarmBatch(target, result);
                case "alpine_paired_reconnect" -> runAlpinePairedReconnect(target);
                case "qemu_debian_ref" -> runQemuDebianRef(target, result);
                case "w0204_wizard_create" -> runW0204WizardCreate(target, result);
                case "w0204_feature_online" -> runW0204FeatureOnline(target, result);
                case "w0204_offline_leg" -> runW0204OfflineLeg(target, result);
                case "w0204_recovery_cycle" -> runW0204RecoveryCycle(target, result);
                case "w0205_ubuntu_wizard_create" -> runW0205UbuntuWizardCreate(target, result);
                case "w0205_ubuntu_reboot_and_saf" -> runW0205UbuntuRebootAndSaf(target, result);
                case "w0205_ubuntu_fault_states" -> runW0205UbuntuFaultStates(target, result);
                case "w0206_alpine_fast_e2e" -> runW0206AlpineProfileE2e(
                        target, result, UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64, 1,
                        "w0206_alpine_fast_e2e");
                case "w0206_alpine_full_e2e" -> runW0206AlpineProfileE2e(
                        target, result, UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64, 2,
                        "w0206_alpine_full_e2e");
                case "w0206_alpine_fault_and_compat" -> runW0206AlpineFaultAndCompat(target, result);
                case "w0207_arch_lifecycle_v2", "w0211_arch_recovery_seed" -> runW0207ArchLifecycle(target, result);
                case "w0211_arch_recovery_sample" -> runArchRecoverySample(target, result);
                case "w0211_ubuntu_sample", "w0211_distro_sample" -> runDistroSample(target, result);
                case "w0208_rpm_lifecycle" -> runRpmLifecycle(target, result, w0208Profile(w0208Distro), w0208Distro);
                case "w0209_fedora_lifecycle" -> {
                    require("fedora".equals(w0208Distro),
                            "W02.09 only drives the fedora lifecycle, got: " + w0208Distro);
                    runRpmLifecycle(target, result, W0209_FEDORA, "fedora");
                }
                case "w0210_opensuse_lifecycle" -> {
                    require("opensuse".equals(w0208Distro),
                            "W02.10 only drives the opensuse lifecycle, got: " + w0208Distro);
                    runRpmLifecycle(target, result, W0210_OPENSUSE, "opensuse");
                }
                case "w0211_multi_instance_isolation" -> runW0211MultiInstanceIsolation(target, result);
                default -> throw new IllegalArgumentException("unknown action: " + action);
            }
            result.putString("w0105_status", "PASS");
            result.putString("w0105_stage", stage);
            code = Activity.RESULT_OK;
        } catch (Throwable failure) {
            result.putString("w0105_status", "FAIL");
            result.putString("w0105_stage", stage);
            result.putString(
                    "w0105_error",
                    sanitizeDetail(failure.getClass().getSimpleName() + ": " + failure.getMessage()));
            w0204FlushFailureEvidence(getTargetContext(), failure);
        }
        finish(code, result);
    }

    private void runPreflight(Context target, Bundle out) throws Exception {
        reportStage("preflight");
        // W02·03: pass the distro id explicitly. Since the W02·02 catalog convergence,
        // a null distro resolves to "unknown" whose verdict carries no expected rootfs
        // file name, so the staged-seed check would fail closed on a perfectly staged
        // Debian seed (device regression W01·05 never re-ran).
        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight fullPre =
                StandaloneUmlPreflightProbe.forAndroid(
                        target,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        "debian").probe();
        require(
                fullPre.status() == ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
                "full preflight failed: " + fullPre.status() + " " + fullPre.detail());
        require(fullPre.hostPageSizeBytes() == 4096, "expected 4 KB host");

        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight fastPre =
                StandaloneUmlPreflightProbe.forAndroid(
                        target,
                        UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
                        "alpine").probe();
        require(
                fastPre.status() == ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
                "fast preflight failed: " + fastPre.status() + " " + fastPre.detail());

        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight fullAlpinePre =
                StandaloneUmlPreflightProbe.forAndroid(
                        target,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        "alpine").probe();
        require(
                fullAlpinePre.status() == ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
                "full alpine preflight failed: " + fullAlpinePre.status() + " " + fullAlpinePre.detail());

        boolean fastDebianRefused = false;
        try {
            UmlDistroCapabilityCatalog.requireCreatable(
                    "debian", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
        } catch (UmlDistroCapabilityCatalog.DistroNotCreatableException expected) {
            fastDebianRefused = true;
        }
        require(fastDebianRefused, "FAST_UP_ARM64 must refuse Debian");

        Path filesDir = target.getFilesDir().toPath();
        Path debianTar = filesDir.resolve("distro-inputs").resolve(DEBIAN_TAR);
        require(Files.isRegularFile(debianTar), "missing Debian tarball");
        Path fixturesDir = filesDir.resolve("w0104-fixtures");
        Path baseImgTar = fixturesDir.resolve(BASE_IMAGE_TAR_NAME);
        require(Files.isRegularFile(fixturesDir.resolve("w0104-lock.json")), "missing lock");
        require(Files.isRegularFile(baseImgTar), "missing base image tar");
        require(Files.isRegularFile(fixturesDir.resolve("apt-repo/qa-w0104-archive.gpg")), "missing gpg");
        require(Files.isRegularFile(fixturesDir.resolve("apt-repo/dists/trixie/InRelease")), "missing InRelease");
        require(BASE_IMAGE_TAR_SHA256.equals(sha256File(baseImgTar)), "base image sha256 mismatch");

        out.putInt("host_page_size", fullPre.hostPageSizeBytes());
        out.putString("w0105_summary", "preflight_ok");
    }

    private void runNormalEntryCheck(Context target, Bundle out) throws Exception {
        reportStage("normal_entry_check");
        Path filesDir = target.getFilesDir().toPath();
        Path entryRoot = Files.createDirectories(filesDir.resolve("w0105-entry-check"));
        try {
            Path storeDir = entryRoot.resolve("instances");
            Path rootsDir = entryRoot.resolve("roots");
            InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
            InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
            IsolatedQaExecutionEntry qa = new IsolatedQaExecutionEntry();
            InstanceLifecycle.Instance inst = qa.ensurePersistentDebianInstance(store, controller, rootsDir);
            require("debian".equals(inst.distro().id()), "expected debian");
            require("13".equals(inst.distro().version()), "expected debian 13");
            require("full-smp-arm64".equals(inst.kernelProfile()), "expected full-smp-arm64");
            require(
                    inst.executionIdentity().strategy().strategy()
                            == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                    "expected USER_MODE_KERNEL");

            // Confirm public release catalog remains FAIL-CLOSED.
            var catalog = UmlReleaseEvidenceCatalog.current();
            require(!catalog.phase1SignedOff(), "public catalog must remain fail-closed");
            require(!DesktopEntryPolicy.supportsDesktop(), "desktop entry must remain locked");
            out.putString("normal_entry_instance_id", inst.id());
            out.putString("w0105_summary", "normal_entry_qa_metadata_and_fail_closed_ok");
        } finally {
            deleteTreeBestEffort(entryRoot);
        }
    }

    private void runW0211MultiInstanceIsolation(Context target, Bundle out) throws Exception {
        reportStage("w0211_iso_init");
        Path filesDir = target.getFilesDir().toPath();
        Path distroInputsDir = filesDir.resolve("distro-inputs");
        stageAlpineIfMissing(target, distroInputsDir.resolve(ALPINE_TAR));

        Path probeRoot = filesDir.resolve("w0211-multi-isolation");
        deleteTreeBestEffort(probeRoot);
        Files.createDirectories(probeRoot);

        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(
                Files.createDirectories(probeRoot.resolve("instances")));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        Path rootsDir = Files.createDirectories(probeRoot.resolve("roots"));
        Path runtimeRoot = Files.createDirectories(probeRoot.resolve("runtime"));

        IsolatedQaExecutionEntry qa = new IsolatedQaExecutionEntry();
        InstanceLifecycle.Instance instA = qa.createStandaloneUmlInstance(
                store, controller, rootsDir, "w0211-iso-a", 512);
        InstanceLifecycle.Instance instB = qa.createStandaloneUmlInstance(
                store, controller, rootsDir, "w0211-iso-b", 512);

        require(!instA.id().equals(instB.id()), "w0211 expected distinct instance ids");
        require(!instA.rootVolume().equals(instB.rootVolume()), "w0211 expected distinct root volumes");
        require(!instA.bridgeToken().equals(instB.bridgeToken()), "w0211 expected distinct bridge tokens");
        require("w0211-iso-a".equals(instA.hostname()) && "w0211-iso-b".equals(instB.hostname()),
                "w0211 expected distinct hostnames");
        require(instA.hardwareConfig().ramMegabytes() == 512 && instB.hardwareConfig().ramMegabytes() == 512,
                "w0211 expected 512 MiB memory per instance");

        String genA = null;
        String genB = null;
        ExecutionSession sessionA = null;
        ExecutionSession sessionB = null;
        LoopbackEndpointRegistry endpointRegistry = LoopbackEndpointRegistry.defaultRegistry();
        LoopbackEndpointRegistry.EndpointLease leaseA = null;
        LoopbackEndpointRegistry.EndpointLease leaseB = null;
        RuntimeProcessSupervisor.StopResult stopA;
        RuntimeProcessSupervisor.StopResult stopB;
        boolean isoBAliveAfterAStop = false;

        try {
            UmlInstanceLauncher launcher = new UmlInstanceLauncher(target, store);

            // 1. Start instance A (Alpine FAST_UP_ARM64) under multi-UML concurrency policy
            reportStage("w0211_iso_start_a");
            genA = InstanceLaunchGuard.begin(instA.id());
            require(genA != null, "w0211 guard busy for instance A");
            InstanceLaunchSequence.beforeLaunch(
                    controller, instA, InstanceLifecycle.ConcurrencyPolicy.ISOLATED_MULTI_USER_MODE_KERNEL);
            Path rtDirA = Files.createDirectories(runtimeRoot.resolve(instA.id()));
            sessionA = launcher.launch(paramsForAlpine(instA, distroInputsDir, rtDirA));
            require(sessionA instanceof UmlInstanceLauncher.Session, "w0211 A expected UML session");
            ExecutionSessionRegistry.LiveSession liveA = ExecutionSessionRegistry.getLiveSession(instA.id());
            require(liveA != null, "w0211 A missing live session");
            awaitPromptAndBridge(liveA, sessionA, instA.bridgeToken(), ALPINE_PROMPT_TIMEOUT_MS,
                    "w0211-iso-bridge-a");
            BridgeClient bridgeA = sessionA.bridgeClient();
            require(bridgeA != null && bridgeA.ping().accepted(), "w0211 A bridge ping failed");
            require(UmlInstanceBudget.defaultBudget().hasActiveLease(instA.id()),
                    "w0211 A missing budget lease");
            require(UmlRootReservationRegistry.defaultRegistry().isReserved(instA.rootVolume()),
                    "w0211 A missing root reservation");

            // 2. Start instance B concurrently without stopping instance A
            reportStage("w0211_iso_start_b");
            genB = InstanceLaunchGuard.begin(instB.id());
            require(genB != null, "w0211 guard busy for instance B");
            InstanceLaunchSequence.beforeLaunch(
                    controller, instB, InstanceLifecycle.ConcurrencyPolicy.ISOLATED_MULTI_USER_MODE_KERNEL);
            Path rtDirB = Files.createDirectories(runtimeRoot.resolve(instB.id()));
            sessionB = launcher.launch(paramsForAlpine(instB, distroInputsDir, rtDirB));
            require(sessionB instanceof UmlInstanceLauncher.Session, "w0211 B expected UML session");
            ExecutionSessionRegistry.LiveSession liveB = ExecutionSessionRegistry.getLiveSession(instB.id());
            require(liveB != null, "w0211 B missing live session");
            awaitPromptAndBridge(liveB, sessionB, instB.bridgeToken(), ALPINE_PROMPT_TIMEOUT_MS,
                    "w0211-iso-bridge-b");
            BridgeClient bridgeB = sessionB.bridgeClient();
            require(bridgeB != null && bridgeB.ping().accepted(), "w0211 B bridge ping failed");

            require(liveA.isAlive() && liveB.isAlive(), "w0211 both instances must be alive concurrently");
            require(UmlInstanceBudget.defaultBudget().hasActiveLease(instA.id())
                            && UmlInstanceBudget.defaultBudget().hasActiveLease(instB.id()),
                    "w0211 expected active budget leases for both A and B");
            require(UmlInstanceBudget.defaultBudget().committedStandaloneMb() >= 1024,
                    "w0211 expected >= 1024 MiB committed standalone budget");
            require(UmlRootReservationRegistry.defaultRegistry().isReserved(instA.rootVolume())
                            && UmlRootReservationRegistry.defaultRegistry().isReserved(instB.rootVolume()),
                    "w0211 expected active root reservations for both A and B");

            // 3. Write distinct rootfs markers and assert cross-instance isolation & distinct hostnames
            reportStage("w0211_iso_markers");
            String writeA = runGuestCmd(
                    liveA,
                    "printf 'ISO_A_SECRET\\n' >/root/.w0211-iso-marker-a && sync && echo W0211_WROTE_A",
                    "__W0211_WA__",
                    15_000L);
            require(writeA.contains("W0211_WROTE_A"), "w0211 write marker A failed: " + writeA);

            String writeB = runGuestCmd(
                    liveB,
                    "printf 'ISO_B_SECRET\\n' >/root/.w0211-iso-marker-b && sync && echo W0211_WROTE_B",
                    "__W0211_WB__",
                    15_000L);
            require(writeB.contains("W0211_WROTE_B"), "w0211 write marker B failed: " + writeB);

            String checkA = runGuestCmd(
                    liveA,
                    "sh -ec 'MA=$(cat /root/.w0211-iso-marker-a); "
                            + "if [ -e /root/.w0211-iso-marker-b ]; then MB=LEAKED; else MB=ABSENT; fi; "
                            + "HN=$(hostname); printf \"ISO_A;M=%s;OTHER=%s;HN=%s\\n\" \"$MA\" \"$MB\" \"$HN\"'",
                    "__W0211_CA__",
                    15_000L);
            String lineA = extractResultLine(checkA, "ISO_A;");
            require("ISO_A_SECRET".equals(extractField(lineA, "M=")), "w0211 A marker mismatch: " + checkA);
            require("ABSENT".equals(extractField(lineA, "OTHER=")), "w0211 A saw B marker: " + checkA);
            String guestHostA = extractField(lineA, "HN=");
            require("w0211-iso-a".equals(guestHostA), "w0211 A hostname mismatch: " + checkA);

            String checkB = runGuestCmd(
                    liveB,
                    "sh -ec 'MB=$(cat /root/.w0211-iso-marker-b); "
                            + "if [ -e /root/.w0211-iso-marker-a ]; then MA=LEAKED; else MA=ABSENT; fi; "
                            + "HN=$(hostname); printf \"ISO_B;M=%s;OTHER=%s;HN=%s\\n\" \"$MB\" \"$MA\" \"$HN\"'",
                    "__W0211_CB__",
                    15_000L);
            String lineB = extractResultLine(checkB, "ISO_B;");
            require("ISO_B_SECRET".equals(extractField(lineB, "M=")), "w0211 B marker mismatch: " + checkB);
            require("ABSENT".equals(extractField(lineB, "OTHER=")), "w0211 B saw A marker: " + checkB);
            String guestHostB = extractField(lineB, "HN=");
            require("w0211-iso-b".equals(guestHostB), "w0211 B hostname mismatch: " + checkB);
            require(!guestHostA.equals(guestHostB), "w0211 guest hostnames must differ");

            // 4. Acquire independent LoopbackEndpointRegistry leases and verify conflict refusal
            reportStage("w0211_iso_loopback_leases");
            int portA = pickFreeUserPort(instA.id());
            int portB = pickFreeUserPort(instB.id(), portA);
            require(portA != portB, "w0211 loopback ports must differ");
            leaseA = endpointRegistry.acquire("127.0.0.1", portA, instA.id(), genA, "w0211-rule-a");
            leaseB = endpointRegistry.acquire("127.0.0.1", portB, instB.id(), genB, "w0211-rule-b");
            require(endpointRegistry.ownerOf("127.0.0.1", portA) == leaseA, "w0211 lease A owner mismatch");
            require(endpointRegistry.ownerOf("127.0.0.1", portB) == leaseB, "w0211 lease B owner mismatch");

            boolean conflictBOnA = false;
            try {
                endpointRegistry.acquire("127.0.0.1", portA, instB.id(), genB, "w0211-conflict-b-on-a");
            } catch (IOException expected) {
                conflictBOnA = true;
            }
            require(conflictBOnA, "w0211 expected conflict refusal when B acquires A's port");

            boolean conflictAOnB = false;
            try {
                endpointRegistry.acquire("127.0.0.1", portB, instA.id(), genA, "w0211-conflict-a-on-b");
            } catch (IOException expected) {
                conflictAOnB = true;
            }
            require(conflictAOnB, "w0211 expected conflict refusal when A acquires B's port");

            // 5. Cleanly stop instance A and verify instance B remains alive with intact marker
            reportStage("w0211_iso_stop_a");
            endpointRegistry.release(leaseA);
            leaseA = null;
            require(endpointRegistry.ownerOf("127.0.0.1", portB) == leaseB
                            && endpointRegistry.hasActiveEndpointForInstance(instB.id()),
                    "w0211 releasing A's lease must not affect B's lease");

            stopA = stopAnySession(sessionA);
            ExecutionSessionRegistry.unregister(instA.id(), sessionA);
            sessionA = null;
            InstanceLaunchGuard.end(instA.id(), genA);
            genA = null;
            reconcileStopState(store, controller, instA.id());
            require(stopA == RuntimeProcessSupervisor.StopResult.CONFIRMED,
                    "w0211 instance A stop not CONFIRMED: " + stopA);
            require(UmlInstanceLauncher.areLeasesReleased(instA.id(), instA.rootVolume()),
                    "w0211 instance A leases not released after stop");

            reportStage("w0211_iso_verify_b_after_a_stop");
            require(liveB.isAlive(), "w0211 instance B died after A stopped");
            require(bridgeB.ping().accepted(), "w0211 instance B bridge failed after A stopped");
            String checkBAfterA = runGuestCmd(
                    liveB,
                    "sh -ec 'MB=$(cat /root/.w0211-iso-marker-b); "
                            + "if [ -e /root/.w0211-iso-marker-a ]; then MA=LEAKED; else MA=ABSENT; fi; "
                            + "HN=$(hostname); printf \"B_ALIVE;M=%s;OTHER=%s;HN=%s\\n\" \"$MB\" \"$MA\" \"$HN\"'",
                    "__W0211_BA__",
                    15_000L);
            String lineBAfterA = extractResultLine(checkBAfterA, "B_ALIVE;");
            require("ISO_B_SECRET".equals(extractField(lineBAfterA, "M=")),
                    "w0211 B marker corrupted after A stop: " + checkBAfterA);
            require("ABSENT".equals(extractField(lineBAfterA, "OTHER=")),
                    "w0211 B saw A marker after A stop: " + checkBAfterA);
            require("w0211-iso-b".equals(extractField(lineBAfterA, "HN=")),
                    "w0211 B hostname mismatch after A stop: " + checkBAfterA);
            isoBAliveAfterAStop = true;

            // 6. Cleanly stop instance B and verify full lease & zero-state cleanup
            reportStage("w0211_iso_stop_b");
            endpointRegistry.release(leaseB);
            leaseB = null;

            stopB = stopAnySession(sessionB);
            ExecutionSessionRegistry.unregister(instB.id(), sessionB);
            sessionB = null;
            InstanceLaunchGuard.end(instB.id(), genB);
            genB = null;
            reconcileStopState(store, controller, instB.id());
            require(stopB == RuntimeProcessSupervisor.StopResult.CONFIRMED,
                    "w0211 instance B stop not CONFIRMED: " + stopB);
            require(UmlInstanceLauncher.areLeasesReleased(instB.id(), instB.rootVolume()),
                    "w0211 instance B leases not released after stop");

            assertZeroState(instA.id(), instA.rootVolume());
            assertZeroState(instB.id(), instB.rootVolume());

            out.putString("iso_instance_a_id", instA.id());
            out.putString("iso_instance_b_id", instB.id());
            out.putString("iso_a_stop", stopA.name());
            out.putBoolean("iso_b_alive_after_a_stop", isoBAliveAfterAStop);
            out.putString("iso_b_stop", stopB.name());
            out.putString("w0105_summary", "w0211_multi_instance_isolation_ok");
        } finally {
            if (leaseA != null) {
                endpointRegistry.release(leaseA);
            }
            if (leaseB != null) {
                endpointRegistry.release(leaseB);
            }
            if (sessionA != null || genA != null) {
                cleanupSessionSafely(sessionA, store, controller, instA.id(), genA, null);
            }
            if (sessionB != null || genB != null) {
                cleanupSessionSafely(sessionB, store, controller, instB.id(), genB, null);
            }
            try {
                deleteTreeBestEffort(probeRoot);
            } catch (Throwable ignored) {
            }
        }
    }

    private void runDebianFullChain(Context target, Bundle out) throws Exception {
        reportStage("full_chain_init");
        Path filesDir = target.getFilesDir().toPath();
        Path distroInputsDir = filesDir.resolve("distro-inputs");
        Path fixturesDir = filesDir.resolve("w0104-fixtures");
        Path probeRoot = filesDir.resolve("w0105-fullchain");
        deleteTreeBestEffort(probeRoot);
        Files.createDirectories(probeRoot);
        Path storeDir = probeRoot.resolve("instances");
        Path rootsDir = probeRoot.resolve("roots");
        Path runtimeRoot = Files.createDirectories(probeRoot.resolve("runtime"));

        try {
            InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
            InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
            IsolatedQaExecutionEntry qa = new IsolatedQaExecutionEntry();
            InstanceLifecycle.Instance debian = qa.ensurePersistentDebianInstance(
                    store,
                    controller,
                    rootsDir,
                    null,
                    IsolatedQaExecutionEntry.DEFAULT_DEBIAN_RAM_MB,
                    DISK_QUOTA_8G_BYTES,
                    IsolatedQaExecutionEntry.DEFAULT_DEBIAN_QA_HOSTNAME);

            int hostPort = pickFreeUserPort(debian.id());
            int deadHostPort = pickFreeUserPort(debian.id(), hostPort);
            PortForwardingManager fwdMgr =
                    PortForwardingManager.forInstance(debian.id(), filesDir.resolve("network"));
            clearRules(fwdMgr);
            try {
                String volSha = runFullChainBoot1(
                        target, store, controller, distroInputsDir, fixturesDir, runtimeRoot,
                        debian, fwdMgr, hostPort, deadHostPort, out);
                require(!isBound(hostPort), "hostPort bound after boot1");
                require(UmlInstanceLauncher.areLeasesReleased(debian.id(), debian.rootVolume()),
                        "leases leaked after boot1");

                InstanceLifecycle.Instance reloaded = store.load(debian.id());
                runFullChainBoot2(
                        target, store, controller, distroInputsDir, runtimeRoot,
                        reloaded, fwdMgr, hostPort, volSha, out);
                require(!isBound(hostPort), "hostPort bound after boot2");
                require(UmlInstanceLauncher.areLeasesReleased(debian.id(), debian.rootVolume()),
                        "leases leaked after boot2");
                assertZeroState(debian.id(), debian.rootVolume());
                out.putString("w0105_summary", "debian_docker_full_chain_and_persistence_ok");
            } finally {
                clearRules(fwdMgr);
            }
        } finally {
            deleteTreeBestEffort(probeRoot);
        }
    }

    private String runFullChainBoot1(
            Context target,
            InstanceLifecycle.FileStore store,
            InstanceLifecycle.Controller controller,
            Path distroInputsDir,
            Path fixturesDir,
            Path runtimeRoot,
            InstanceLifecycle.Instance inst,
            PortForwardingManager fwdMgr,
            int hostPort,
            int deadHostPort,
            Bundle out) throws Exception {
        String gen = InstanceLaunchGuard.begin(inst.id());
        require(gen != null, "boot1 launch guard busy");
        InstanceLaunchSequence.beforeLaunch(
                controller, inst, InstanceLifecycle.ConcurrencyPolicy.SINGLE_RUNNING_INSTANCE);
        OrchestellaForegroundService.start(
                target, inst.id(), "debian 13", "FULL_SMP_ARM64", BatteryPolicy.BALANCED, gen);
        Path instanceRuntimeDir = Files.createDirectories(runtimeRoot.resolve(inst.id()));
        ExecutionSession session = null;
        try {
            UmlInstanceLauncher launcher = new UmlInstanceLauncher(target, store);
            session = launcher.launch(paramsForDebian(inst, distroInputsDir, instanceRuntimeDir));
            UmlInstanceLauncher.Session umlSession = (UmlInstanceLauncher.Session) session;
            ExecutionSessionRegistry.LiveSession live = ExecutionSessionRegistry.getLiveSession(inst.id());
            require(live != null, "missing LiveSession");

            awaitPrompt(live, PROVISION_PROMPT_TIMEOUT_MS);
            BridgeClient bridge = authenticateBridge(session, inst.bridgeToken());
            awaitSystemdActive(live, SYSTEMD_ACTIVE_TIMEOUT_MS);
            umlSession.markShellReady();
            String firstEcho = runGuestCmd(live, "echo W0105_FIRST_ECHO", "__W0105_ECHO1__", 10_000L);
            require(firstEcho.contains("W0105_FIRST_ECHO"), "first cmd echo failed");

            long netDeadline = SystemClock.elapsedRealtime() + 10_000L;
            while (SystemClock.elapsedRealtime() < netDeadline
                    && umlSession.networkStatus() != UmlPasstNetwork.Status.READY) {
                SystemClock.sleep(100L);
            }
            out.putString("boot1_net_status", umlSession.networkStatus().name());
            out.putString("boot1_cred_outcome", umlSession.launchTimeline().credentialsOnlyOutcome().name());
            require(umlSession.launchTimeline().credentialsOnlyOutcome()
                    == LaunchTimeline.CredentialsOnlyOutcome.FIRST_PROVISION, "expected FIRST_PROVISION");

            // Check guest page size, nproc, kernel, and foreground lease.
            String sysCheck = runGuestCmd(
                    live,
                    "printf 'GPAGE=%s;NPROC=%s;UNAME=%s;PID1=%s\\n' "
                            + "\"$(getconf PAGESIZE)\" \"$(nproc)\" \"$(uname -r)\" \"$(cat /proc/1/comm)\"",
                    "__W0105_SYS__",
                    15_000L);
            out.putString("boot1_guest_sys", extractResultLine(sysCheck, "GPAGE="));
            require(sysCheck.contains("GPAGE=16384") && sysCheck.contains("PID1=systemd"),
                    "guest sys check failed: " + sysCheck);

            awaitForegroundLease(1, true, 5_000L);

            // Install 25 signed packages offline & test online apt-get update
            reportStage("full_chain_apt");
            String hostFixturesPath = fixturesDir.toAbsolutePath().toString();
            String mountRes = runGuestCmd(
                    live,
                    "mkdir -p /mnt/w0104-fixtures && (mount -t hostfs -o "
                            + shellQuote("hostfs=" + hostFixturesPath)
                            + " none /mnt/w0104-fixtures || LIBMOUNT_FORCE_MOUNT2=always mount -t hostfs -o "
                            + shellQuote(hostFixturesPath)
                            + " none /mnt/w0104-fixtures) && test -r /mnt/w0104-fixtures/w0104-lock.json "
                            + "&& printf '%s%s\\n' 'HOSTFS_' 'OK'",
                    "__W0105_MNT__",
                    15_000L);
            require(mountRes.contains("HOSTFS_OK"), "hostfs fixtures mount failed");

            String onlineAptRes = runGuestCmd(
                    live,
                    "timeout -k 5 120 apt-get update -o Acquire::ForceIPv4=true -o Acquire::Retries=2 -o Acquire::http::Timeout=15 -o Acquire::Languages=none </dev/null >/tmp/online-apt.log 2>&1 "
                            + "&& printf '%s%s\\n' 'ONLINE_APT_' 'OK' "
                            + "|| printf '%s%s=%s\\n' 'ONLINE_APT_' 'ERR' \"$(tail -n 2 /tmp/online-apt.log | tr '\\n' ' ')\"",
                    "__W0105_OAPT__",
                    135_000L);
            out.putString("boot1_online_apt",
                    onlineAptRes.contains("ONLINE_APT_OK")
                            ? "ONLINE_APT_OK"
                            : extractResultLine(onlineAptRes, "ONLINE_APT_ERR="));

            String offlineInstRes = runGuestCmd(
                    live,
                    "sh -ec '"
                            + "printf \"deb [signed-by=/mnt/w0104-fixtures/apt-repo/qa-w0104-archive.gpg] file:///mnt/w0104-fixtures/apt-repo trixie main\\n\" >/etc/apt/sources.list.d/w0104-offline.list; "
                            + "trap \"rm -f /etc/apt/sources.list.d/w0104-offline.list\" EXIT; "
                            + "apt-get update -o Dir::Etc::sourcelist=/etc/apt/sources.list.d/w0104-offline.list -o Dir::Etc::sourceparts=- "
                            + "-o Acquire::AllowInsecureRepositories=false -o Acquire::AllowDowngradeToInsecureRepositories=false -o APT::Get::AllowUnauthenticated=false </dev/null >/tmp/offline-apt.log 2>&1; "
                            + "DEBIAN_FRONTEND=noninteractive timeout -k 10 660 apt-get install -y --no-install-recommends "
                            + "-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold "
                            + "-o Dir::Etc::sourcelist=/etc/apt/sources.list.d/w0104-offline.list -o Dir::Etc::sourceparts=- "
                            + "-o APT::Get::AllowUnauthenticated=false "
                            + "docker.io docker-cli containerd runc iptables nftables ca-certificates python3 </dev/null >>/tmp/offline-apt.log 2>&1"
                            + "' && printf '%s%s\\n' 'OFFLINE_INST_' 'OK' "
                            + "|| { printf '%s%s\\n' 'OFFLINE_INST_' 'FAIL'; tail -n 40 /tmp/offline-apt.log 2>/dev/null || :; }",
                    "__W0105_IAPT__",
                    700_000L);
            require(offlineInstRes.contains("OFFLINE_INST_OK"), "offline apt install failed: " + offlineInstRes);

            String closureRes = runGuestCmd(
                    live,
                    "python3 - <<'PY'\n"
                            + "import hashlib, json, pathlib, subprocess\n"
                            + "lock = json.loads(pathlib.Path('/mnt/w0104-fixtures/w0104-lock.json').read_text())\n"
                            + "for p in lock['packages']:\n"
                            + "    deb = pathlib.Path('/mnt/w0104-fixtures/apt-repo') / p['filename']\n"
                            + "    assert hashlib.sha256(deb.read_bytes()).hexdigest() == p['sha256'], p['name']\n"
                            + "    inst = subprocess.check_output(['dpkg-query', '-W', '-f=${Status}\\t${Version}', p['name']], text=True).strip()\n"
                            + "    assert inst == 'install ok installed\\t' + p['version'], (p['name'], inst)\n"
                            + "print('CLOSURE_' + 'VERIFIED=' + str(len(lock['packages'])))\n"
                            + "PY",
                    "__W0105_CLOSURE__",
                    30_000L);
            require(closureRes.contains("CLOSURE_VERIFIED=25"), "closure failed: " + closureRes);
            out.putString("boot1_offline_apt", "CLOSURE_VERIFIED=25");

            // CLI separation + runc + SysV IPC + docker info + build + run + DNS/TLS + bridge + port fwd
            reportStage("full_chain_docker");
            String dockerPrep = runGuestCmd(
                    live,
                    "sh -ec '"
                            + "systemctl stop docker.service docker.socket 2>/dev/null || :; "
                            + "docker --version && ! docker info >/dev/null 2>&1; "
                            + "systemctl start containerd.service docker.service; "
                            + "for i in $(seq 1 30); do docker info >/dev/null 2>&1 && break; sleep 1; done; "
                            + "docker info -f \"VER={{.ServerVersion}};DRV={{.Driver}};CG={{.CgroupVersion}}:{{.CgroupDriver}};RT={{.DefaultRuntime}};SEC={{join .SecurityOptions \\\"|\\\"}}" + "\"'"
                            + " | tee /tmp/dinfo.txt && grep -q 'DRV=overlay2' /tmp/dinfo.txt && grep -q 'CG=2:systemd' /tmp/dinfo.txt",
                    "__W0105_DINFO__",
                    90_000L);
            require(dockerPrep.contains("DRV=overlay2"), "docker info failed: " + dockerPrep);
            out.putString("boot1_docker_info", extractResultLine(dockerPrep, "VER="));

            String ociIpc = runGuestCmd(
                    live,
                    "python3 - <<'PY'\n"
                            + "import json, pathlib, shutil, subprocess, tarfile\n"
                            + "base = pathlib.Path('/tmp/w0105-oci')\n"
                            + "shutil.rmtree(base, ignore_errors=True)\n"
                            + "(base / 'rootfs').mkdir(parents=True)\n"
                            + "with tarfile.open('/mnt/w0104-fixtures/base-image-arm64.tar', 'r') as tf:\n"
                            + "    m = json.loads(tf.extractfile('manifest.json').read())\n"
                            + "    with tarfile.open(fileobj=tf.extractfile(m[0]['Layers'][0]), mode='r:*') as lf:\n"
                            + "        lf.extractall(base / 'rootfs')\n"
                            + "subprocess.check_call(['runc', 'spec'], cwd=base)\n"
                            + "cfg = json.loads((base / 'config.json').read_text())\n"
                            + "cfg['process']['terminal'] = False\n"
                            + "cfg['process']['args'] = ['/bin/sh', '-ec', 'printf \"OCI_OK;PID=%s;CG=%s;SEC=%s\\n\" \"$$\" \"$(stat -fc %t /sys/fs/cgroup)\" \"$(grep ^Seccomp: /proc/self/status | tr -dc 0-9)\"']\n"
                            + "cfg['linux']['seccomp'] = {'defaultAction': 'SCMP_ACT_ALLOW', 'architectures': ['SCMP_ARCH_AARCH64'], 'syscalls': [{'names': ['kcmp'], 'action': 'SCMP_ACT_ERRNO'}]}\n"
                            + "(base / 'config.json').write_text(json.dumps(cfg))\n"
                            + "out = subprocess.check_output(['runc', 'run', 'w0105-oci-min'], cwd=base, text=True).strip()\n"
                            + "assert 'OCI_OK;PID=1;CG=63677270;SEC=2' in out, out\n"
                            + "shutil.rmtree(base, ignore_errors=True)\n"
                            + "print('OCI_IPC_' + 'PASS')\n"
                            + "PY",
                    "__W0105_OCI__",
                    60_000L);
            require(ociIpc.contains("OCI_IPC_PASS"), "runc minimal OCI failed: " + ociIpc);

            String buildAndNet = runGuestCmd(
                    live,
                    "sh -ec '"
                            + "docker load -i /mnt/w0104-fixtures/base-image-arm64.tar >/tmp/dload.log; "
                            + "BASE_ID=$(docker image inspect alpine:3.22.2 -f \"{{.Id}}\"); "
                            + "test \"$BASE_ID\" = \"" + BASE_IMAGE_ID + "\"; "
                            + "mkdir -p /tmp/w0105-build && cd /tmp/w0105-build; "
                            + "cat >handle.sh <<\"SH\"\n"
                            + "#!/bin/sh\n"
                            + "read _req || true\n"
                            + "VOL=$(cat /data/persist.txt 2>/dev/null || echo missing)\n"
                            + "BODY=\"APP=w0105;ARCH=$(uname -m);VOL=${VOL}\"\n"
                            + "printf \"HTTP/1.0 200 OK\\r\\nContent-Length: %d\\r\\n\\r\\n%s\" \"${#BODY}\" \"$BODY\"\n"
                            + "SH\n"
                            + "chmod +x handle.sh; "
                            + "cat >Dockerfile <<\"DF\"\n"
                            + "FROM alpine:3.22.2\n"
                            + "RUN mkdir -p /app && printf \"BUILD_ARM64_RUN_OK\\n\" >/app/build.txt\n"
                            + "COPY handle.sh /app/handle.sh\n"
                            + "CMD [\"nc\", \"-ll\", \"-p\", \"8080\", \"-e\", \"/app/handle.sh\"]\n"
                            + "DF\n"
                            + "docker build --pull=false --platform linux/arm64 -t orchestella-w0105-app:v1 . >/tmp/dbuild.log; "
                            + "docker network create w0105-net >/dev/null 2>&1 || :; "
                            + "docker volume create w0105-data >/dev/null 2>&1 || :; "
                            + "docker rm -f w0105-srv >/dev/null 2>&1 || :; "
                            + "docker run -d --name w0105-srv --network w0105-net --memory=128m --pids-limit=64 "
                            + "-v w0105-data:/data -p 127.0.0.1:" + GUEST_CONTAINER_HOST_PORT + ":8080 orchestella-w0105-app:v1 >/dev/null; "
                            + "docker exec w0105-srv sh -ec \"printf 'w0105-volume-payload-gen1' >/data/persist.txt && sync\"; "
                            + "VSHA=$(docker exec w0105-srv sha256sum /data/persist.txt | cut -d\" \" -f1); "
                            + "BRIDGE_OUT=$(docker run --rm --network w0105-net alpine:3.22.2 wget -qO- http://w0105-srv:8080); "
                            + "echo \"$BRIDGE_OUT\" | grep -q \"APP=w0105\"; "
                            + "TLS_RES=$(docker run --rm alpine:3.22.2 sh -ec \"nslookup deb.debian.org >/dev/null && wget -q --spider https://deb.debian.org/debian/dists/trixie/Release && echo ONLINE || echo OFFLINE\"); "
                            + "printf \"%s%s;VSHA=%s;TLS=%s\\n\" \"WORKLOAD_\" \"OK\" \"$VSHA\" \"$TLS_RES\"'",
                    "__W0105_WORKLOAD__",
                    150_000L);
            String wlLine = extractResultLine(buildAndNet, "WORKLOAD_OK;");
            require(!wlLine.isEmpty(), "workload failed: " + buildAndNet);
            String volSha = extractField(wlLine, "VSHA=");
            require(!volSha.isEmpty(), "missing VSHA");
            out.putString("boot1_vol_sha256", volSha);
            out.putString("container_dns_tls", extractField(wlLine, "TLS="));

            String ctrFailRes = runGuestCmd(
                    live,
                    "sh -ec '"
                            + "RC=0; docker run --rm --name w0105-bad-ctr alpine:3.22.2 /nonexistent-w0105-cmd >/tmp/dbad.log 2>&1 || RC=$?; "
                            + "test \"$RC\" -ne 0; "
                            + "test -z \"$(docker ps -a -f name=w0105-bad-ctr -q)\"; "
                            + "ALIVE=$(docker inspect -f \"{{.State.Running}}\" w0105-srv); "
                            + "test \"$ALIVE\" = \"true\"; "
                            + "printf \"%s%s;RC=%s;SRV=%s\\n\" \"CTR_FAIL_\" \"EXPECTED\" \"$RC\" \"$ALIVE\"'",
                    "__W0105_CFAIL__",
                    45_000L);
            String ctrFailLine = extractResultLine(ctrFailRes, "CTR_FAIL_EXPECTED;");
            require(!ctrFailLine.isEmpty(), "container failure check failed: " + ctrFailRes);
            out.putString("boot1_ctr_fail_check", ctrFailLine);

            // Android explicit loopback port forwarding + conflict + dead port
            reportStage("full_chain_port_fwd");
            PortForwardingPresenter presenter = PortForwardingPresenter.forActiveSession(inst.id(), fwdMgr);
            presenter.addRule(Integer.toString(hostPort), Integer.toString(GUEST_CONTAINER_HOST_PORT), Protocol.TCP, "w0105-app");
            String http1 = readHttp(hostPort);
            require(http1.contains("APP=w0105") && http1.contains("VOL=w0105-volume-payload-gen1"),
                    "Android HTTP failed: " + http1);
            out.putString("boot1_android_http", http1.replace("\r\n", "|"));

            // Foreground/Background hold & live PTY detach/reattach/resize
            reportStage("full_chain_bg_reattach");
            long upBefore = readGuestUptimeMs(live);
            SystemClock.sleep(1_500L);
            OrchestellaForegroundService.LeaseSnapshot snap = OrchestellaForegroundService.leaseSnapshot();
            require(snap.activeCount() >= 1 && snap.wakeLockHeld(), "foreground lease/wakelock lost");
            long upAfter = readGuestUptimeMs(live);
            require(upAfter > upBefore, "guest uptime stalled");
            require(bridge.ping().accepted(), "bridge ping failed during keepalive");

            live.setOutputListener(null);
            String bgOut = runGuestCmd(live, "echo W0105_REATTACH_LIVE", "__W0105_REA__", 10_000L);
            require(bgOut.contains("W0105_REATTACH_LIVE"), "reattach live echo failed");
            require(bridge.resize(104, 32).accepted(), "bridge.resize failed");
            require(umlSession.resizeTerminalHost(120, 36), "resizeTerminalHost failed");
            String ttySize = runGuestCmd(live, "printf 'TTY=%s\\n' \"$(stty size </dev/tty0)\"", "__W0105_TTY__", 10_000L);
            require(ttySize.contains("TTY=36 120"), "tty resize mismatch: " + ttySize);

            // Dead port clean failure
            presenter.addRule(Integer.toString(deadHostPort), Integer.toString(GUEST_DEAD_PORT), Protocol.TCP, "w0105-dead");
            boolean deadFailed = false;
            try {
                String resp = readHttp(deadHostPort);
                deadFailed = !resp.contains("200 OK");
            } catch (IOException expected) {
                deadFailed = true;
            }
            require(deadFailed, "dead port unexpectedly succeeded");

            // Poweroff + confirmed stop + zero temp residue
            reportStage("full_chain_boot1_poweroff");
            live.sendBytes("systemctl poweroff\n".getBytes(StandardCharsets.UTF_8));
            require(umlSession.awaitPowerDownOrExit(90_000L), "boot1 poweroff timeout");
            RuntimeProcessSupervisor.StopResult stopRes = ((RuntimeOwnedSession) session).stopRuntime(STOP_GRACE_MS);
            require(stopRes == RuntimeProcessSupervisor.StopResult.CONFIRMED
                    || stopRes == RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED, "boot1 stop unconfirmed");
            out.putString("boot1_stop_result", stopRes.name());
            ExecutionSessionRegistry.unregister(inst.id(), session);
            session = null;
            verifyNoTempResidue(inst.rootVolume().getParent(), instanceRuntimeDir);
            return volSha;
        } finally {
            cleanupSessionSafely(session, store, controller, inst.id(), gen, target);
        }
    }

    private void runFullChainBoot2(
            Context target,
            InstanceLifecycle.FileStore store,
            InstanceLifecycle.Controller controller,
            Path distroInputsDir,
            Path runtimeRoot,
            InstanceLifecycle.Instance inst,
            PortForwardingManager fwdMgr,
            int hostPort,
            String expectedVolSha,
            Bundle out) throws Exception {
        reportStage("full_chain_boot2");
        String gen = InstanceLaunchGuard.begin(inst.id());
        require(gen != null, "boot2 guard busy");
        InstanceLaunchSequence.beforeLaunch(
                controller, inst, InstanceLifecycle.ConcurrencyPolicy.SINGLE_RUNNING_INSTANCE);
        OrchestellaForegroundService.start(
                target, inst.id(), "debian 13", "FULL_SMP_ARM64", BatteryPolicy.BALANCED, gen);
        Path instanceRuntimeDir = Files.createDirectories(runtimeRoot.resolve(inst.id()));
        ExecutionSession session = null;
        try {
            UmlInstanceLauncher launcher = new UmlInstanceLauncher(target, store);
            session = launcher.launch(paramsForDebian(inst, distroInputsDir, instanceRuntimeDir));
            UmlInstanceLauncher.Session umlSession = (UmlInstanceLauncher.Session) session;
            ExecutionSessionRegistry.LiveSession live = ExecutionSessionRegistry.getLiveSession(inst.id());
            require(live != null, "boot2 missing LiveSession");

            awaitPrompt(live, REBOOT_PROMPT_TIMEOUT_MS);
            authenticateBridge(session, inst.bridgeToken());
            awaitSystemdActive(live, SYSTEMD_ACTIVE_TIMEOUT_MS);
            umlSession.markShellReady();
            require(umlSession.launchTimeline().credentialsOnlyOutcome()
                    == LaunchTimeline.CredentialsOnlyOutcome.HIT, "expected HIT on boot2");
            out.putString("boot2_cred_outcome", "HIT");

            String persistRes = runGuestCmd(
                    live,
                    "sh -ec '"
                            + "test \"$(cat /proc/1/comm)\" = systemd; "
                            + "test \"$(systemctl is-active docker.service)\" = active; "
                            + "docker rm -f w0105-srv >/dev/null 2>&1 || :; "
                            + "docker run -d --name w0105-srv2 --network w0105-net --memory=128m --pids-limit=64 "
                            + "-v w0105-data:/data -p 127.0.0.1:" + GUEST_CONTAINER_HOST_PORT + ":8080 orchestella-w0105-app:v1 >/dev/null; "
                            + "VSHA2=$(docker exec w0105-srv2 sha256sum /data/persist.txt | cut -d\" \" -f1); "
                            + "printf \"%s%s%s\\n\" \"BOOT2_\" \"VSHA=\" \"$VSHA2\"'",
                    "__W0105_BOOT2__",
                    90_000L);
            require(persistRes.contains("BOOT2_VSHA=" + expectedVolSha), "boot2 vol mismatch: " + persistRes);
            String http2 = readHttp(hostPort);
            require(http2.contains("VOL=w0105-volume-payload-gen1"), "boot2 android http failed: " + http2);
            out.putString("boot2_android_http", http2.replace("\r\n", "|"));

            PortForwardingPresenter presenter = PortForwardingPresenter.forActiveSession(inst.id(), fwdMgr);
            for (PortForwardingRule r : List.copyOf(fwdMgr.listRules())) {
                presenter.deleteRule(r.id());
            }
            require(!isBound(hostPort), "hostPort bound after delete");

            StructStat st = Os.stat(inst.rootVolume().toString());
            out.putLong("ext4_logical_bytes", Files.size(inst.rootVolume()));
            out.putLong("ext4_allocated_bytes", st.st_blocks * 512L);

            session.terminate();
            RuntimeProcessSupervisor.StopResult stopRes = ((RuntimeOwnedSession) session).stopRuntime(STOP_GRACE_MS);
            require(stopRes == RuntimeProcessSupervisor.StopResult.CONFIRMED
                    || stopRes == RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED, "boot2 stop unconfirmed");
            out.putString("boot2_stop_result", stopRes.name());
            ExecutionSessionRegistry.unregister(inst.id(), session);
            session = null;
            verifyNoTempResidue(inst.rootVolume().getParent(), instanceRuntimeDir);
        } finally {
            cleanupSessionSafely(session, store, controller, inst.id(), gen, target);
        }
    }

    // =====================================================================
    // W02·04: Debian creation + Docker control plane through the real App UI.
    // The probe drives the production wizard, instance detail and feature
    // screens with UI Automator taps; the engineering probe entry
    // (IsolatedQaExecutionEntry.ensurePersistentDebianInstance) stays as the
    // diagnostic fallback path recorded in the evidence.
    // =====================================================================

    private static final String W0204_EVIDENCE_DIR = "w0204-evidence";
    private static final String W0204_STATE_FILE = "w0204-state.properties";
    private static final String W0204_DOCKER_PANEL = "guest_docker_panel";
    private static final String W0204_FEATURE_ENTRY_LABEL = "访客增强特性";
    private static final String W0204_ALPINE_DIGEST =
            "docker.io/library/alpine@sha256:24bb3511a0db7b5114a4aee033c65a8a4148f39b7b80a398e548546db967a36f";
    private static final String W0204_USERNAME = "orchdev";
    private static final String W0204_HOSTNAME = "orchestella";
    private static final long W0204_UI_TIMEOUT_MS = 45_000L;
    private static final long W0204_STATUS_POLL_TIMEOUT_MS = 900_000L;

    private static synchronized void w0204SaveState(Context target, String key, String value)
            throws IOException {
        Path evDir = w0204EvidenceDir(target);
        Path stateFile = evDir.resolve(W0204_STATE_FILE);
        Properties props = new Properties();
        if (Files.isRegularFile(stateFile)) {
            try (InputStream in = Files.newInputStream(stateFile)) {
                props.load(in);
            }
        }
        if (value == null) {
            props.remove(key);
        } else {
            props.setProperty(key, value);
        }
        Path tmp = evDir.resolve(W0204_STATE_FILE + ".tmp");
        try (OutputStream out = Files.newOutputStream(tmp)) {
            props.store(out, "w0204 cross-action state");
        }
        Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING);
    }

    private static synchronized String w0204LoadState(Context target, String key)
            throws IOException {
        Path stateFile = w0204EvidenceDir(target).resolve(W0204_STATE_FILE);
        if (!Files.isRegularFile(stateFile)) {
            return null;
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(stateFile)) {
            props.load(in);
        }
        return props.getProperty(key);
    }

    private static String w0204ResolveInstanceId(Context target, Path storeDir) throws IOException {
        String saved = w0204LoadState(target, "instance_id");
        if (saved != null && !saved.isBlank() && Files.isRegularFile(storeDir.resolve(saved + ".properties"))) {
            return saved.trim();
        }
        return w0204FindDebianOrchdevInstance(storeDir);
    }

    private static void w0204OpenDetailActivity(Context target, UiDeviceRef ui, String instanceId) {
        W0204UiDriver.wakeAndUnlockDevice(ui.device);
        target.startActivity(WorkstationRoute.instanceDetail(target, instanceId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
        W0204UiDriver.requireNode(ui.device, By.desc("概览").selected(true), W0204_UI_TIMEOUT_MS);
        W0204UiDriver.requireNode(ui.device, W0204UiDriver.button("诊断"), W0204_UI_TIMEOUT_MS);
    }

    private static UiObject2 featureEntry(UiDeviceRef ui) {
        W0204UiDriver.click(ui.device, "诊断", W0204_UI_TIMEOUT_MS);
        return W0204UiDriver.scrollTo(ui.device,
                W0204UiDriver.button(W0204_FEATURE_ENTRY_LABEL), W0204_UI_TIMEOUT_MS);
    }

    private static void requireUmlFeatureBoundary(UiDeviceRef ui) {
        // W02 does not admit a desktop. A build with the explanatory card must
        // explicitly report unsupported. Builds with only Docker have no desktop card.
        W0204UiDriver.requireNode(ui.device, By.desc(Pattern.compile("Wayland 桌面|Docker Engine")),
                W0204_UI_TIMEOUT_MS);
        if (W0204UiDriver.await(ui.device, By.desc("Wayland 桌面"), 500L) != null) {
            W0204UiDriver.requireNode(ui.device, By.descContains("当前实例不支持此组件"), W0204_UI_TIMEOUT_MS);
        }
        require(W0204UiDriver.await(ui.device, By.desc(Pattern.compile(
                "安装 labwc|启动桌面|打开桌面|启用并打开 QA 桌面|清理并重试安装|(?:Rootless )?Podman|code-server|Docker CLI"))
                .enabled(true), 500L) == null, "unverified UML feature actions exposed");
        W0204UiDriver.scrollTo(ui.device,
                By.desc("Docker Engine").hasAncestor(By.res(W0204_DOCKER_PANEL)), W0204_UI_TIMEOUT_MS);
    }

    /** UiAutomator throws StaleObjectException when a list row is recycled mid-tap; one retry settles it. */
    private UmlInstanceLauncher.Session openDetailAndStartUi(
            Context target, UiDeviceRef ui, InstanceLifecycle.FileStore store,
            String instanceId, String stagePrefix) throws Exception {
        // UiAutomator recycles list rows while the launched instance list refreshes, so a
        // UiObject2 can go stale between the click and the assertion. Retry with a longer
        // settle window on each attempt instead of failing the whole lifecycle.
        long[] settleMs = {3_000L, 6_000L, 10_000L};
        androidx.test.uiautomator.StaleObjectException lastStale = null;
        for (long settle : settleMs) {
            try {
                return w0204OpenDetailAndStartUi(target, ui, store, instanceId, stagePrefix);
            } catch (androidx.test.uiautomator.StaleObjectException stale) {
                lastStale = stale;
                // Return to the list so the next attempt reads a freshly inflated hierarchy
                // instead of clicking a row that the list adapter already recycled.
                try {
                    ui.device.pressBack();
                } catch (RuntimeException ignored) {
                    // A missing back target is not itself a reason to abort the retry.
                }
                SystemClock.sleep(settle);
            }
        }
        throw lastStale;
    }

    private void stopViaDetailUi(
            Context target, UiDeviceRef ui, InstanceLifecycle.FileStore store,
            String instanceId, String stagePrefix) throws Exception {
        long[] settleMs = {3_000L, 6_000L, 10_000L};
        androidx.test.uiautomator.StaleObjectException lastStale = null;
        for (long settle : settleMs) {
            try {
                w0204StopViaDetailUi(target, ui, store, instanceId, stagePrefix);
                return;
            } catch (androidx.test.uiautomator.StaleObjectException stale) {
                lastStale = stale;
                SystemClock.sleep(settle);
            }
        }
        throw lastStale;
    }

    private UmlInstanceLauncher.Session w0207OpenDetailAndStartUi(
            Context target, UiDeviceRef ui, InstanceLifecycle.FileStore store,
            String instanceId, String stagePrefix) throws Exception {
        UmlInstanceLauncher.Session session = openDetailAndStartUi(target, ui, store, instanceId, stagePrefix);
        // Keep the long digest lines intact on both seedless boots as well.
        InstanceLifecycle.Instance instance = store.load(instanceId);
        BridgeClient bridge = ensureBridgeReady(session, instance.bridgeToken());
        require(bridge.resize(104, 32).accepted(), "Arch bridge PTY resize failed");
        require(session.resizeTerminalHost(116, 34), "Arch host terminal resize failed");
        // runit opened stdin before dropping privileges. Do not reopen the root-owned console.
        String size = "void".equals(instance.distro().id()) ? "stty size" : "stty size </dev/tty0";
        String tty = runGuestCmd(ExecutionSessionRegistry.getLiveSession(instanceId),
                "printf 'TTY=%s\\n' \"$(" + size + ")\"", "__W0207_TTY__", 15_000L);
        require(tty.contains("TTY=34 116"), "Arch PTY size did not change: " + tty);
        return session;
    }

    private UmlInstanceLauncher.Session w0204OpenDetailAndStartUi(
            Context target,
            UiDeviceRef ui,
            InstanceLifecycle.FileStore store,
            String instanceId,
            String stagePrefix) throws Exception {
        InstanceLifecycle.Instance inst = store.load(instanceId);
        require(inst.executionIdentity().strategy().strategy()
                        == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "instance is not USER_MODE_KERNEL: " + inst.executionIdentity());
        require("full-smp-arm64".equals(inst.kernelProfile()),
                "instance kernelProfile is not full-smp-arm64: " + inst.kernelProfile());
        if ("void".equals(inst.distro().id())) {
            require(inst.hasSudo(), "Void management checks require an explicitly sudo-enabled QA account");
        }

        ExecutionSession existing = ExecutionSessionRegistry.get(instanceId);
        if (existing == null) {
            if (inst.state() != InstanceLifecycle.State.STOPPED) {
                new InstanceLifecycle.Controller(store, Clock.systemUTC())
                        .reconcileAfterHostDeath(instanceId);
                inst = store.load(instanceId);
            }
            w0204OpenDetailActivity(target, ui, instanceId);
            if (stagePrefix.startsWith("w0207_")) w0207RequireDetail(ui);
            W0204UiDriver.click(ui.device, "启动实例", W0204_UI_TIMEOUT_MS);
            reportStage(stagePrefix + "_starting");
        }

        // Fedora 45's 460 MB userspace needs ~9 minutes to land on a 4 KB device before the
        // session exists; 900 s timed out mid-provision (2026-12-01). This is a deadline,
        // not an assertion: every gate below still has to pass on its own evidence.
        long bootDeadline = SystemClock.elapsedRealtime() + W0204_FIRST_BOOT_DEADLINE_MS;
        ExecutionSession session = null;
        while (SystemClock.elapsedRealtime() < bootDeadline) {
            session = ExecutionSessionRegistry.get(instanceId);
            if (session != null) {
                break;
            }
            SystemClock.sleep(500L);
        }
        require(session instanceof UmlInstanceLauncher.Session,
                "expected UmlInstanceLauncher.Session, got "
                        + (session == null ? "null" : session.getClass().getName())
                        + "; screen=" + String.join("|", W0204UiDriver.visibleTexts(ui.device, 120)));
        UmlInstanceLauncher.Session umlSession = (UmlInstanceLauncher.Session) session;
        ExecutionSessionRegistry.LiveSession live = ExecutionSessionRegistry.getLiveSession(instanceId);
        require(live != null, "UI start missing LiveSession");
        awaitPrompt(live, 900_000L);
        if ("void".equals(inst.distro().id())) {
            String nonce = java.util.UUID.randomUUID().toString().substring(0, 8);
            String status = runGuestCmd(live, W0211Runit.command(nonce),
                    "__W0211_RUNIT__", 30_000L);
            require(W0211Runit.valid(status, nonce), "Void runit PID 1 or service receipt invalid");
        } else {
            awaitSystemdActive(live, 600_000L);
        }
        umlSession.markShellReady();
        ensureBridgeReady(umlSession, inst.bridgeToken());
        return umlSession;
    }

    private void w0204OpenFeaturesViaDetailUi(
            Context target,
            UiDeviceRef ui,
            String instanceId,
            org.json.JSONObject evidence) {
        w0204OpenDetailActivity(target, ui, instanceId);
        UiObject2 entryBtn = featureEntry(ui);
        String btnText = entryBtn.getContentDescription();
        if (evidence != null) {
            try {
                evidence.put("feature_entry_label", btnText);
            } catch (org.json.JSONException ignored) {
            }
        }
        entryBtn.click();
        requireUmlFeatureBoundary(ui);
    }

    private void w0204StopViaDetailUi(
            Context target,
            UiDeviceRef ui,
            InstanceLifecycle.FileStore store,
            String instanceId,
            String stageLabel) throws Exception {
        ExecutionSession current = ExecutionSessionRegistry.get(instanceId);
        if (current != null || store.load(instanceId).state() != InstanceLifecycle.State.STOPPED) {
            w0204OpenDetailActivity(target, ui, instanceId);
            if (stageLabel.startsWith("w0207_")) w0207RequireDetail(ui);
            // Flutter's detail action calls stopInstanceById with force=false.
            W0204UiDriver.scrollAndClick(ui.device, "停止", W0204_UI_TIMEOUT_MS);
            reportStage(stageLabel);
        }
        long stopDeadline = SystemClock.elapsedRealtime() + 180_000L;
        while (SystemClock.elapsedRealtime() < stopDeadline) {
            if (ExecutionSessionRegistry.get(instanceId) == null
                    && store.load(instanceId).state() == InstanceLifecycle.State.STOPPED) {
                break;
            }
            SystemClock.sleep(1_000L);
        }
        require(ExecutionSessionRegistry.get(instanceId) == null
                        && store.load(instanceId).state() == InstanceLifecycle.State.STOPPED,
                "UI stop did not settle to STOPPED");
    }

    /** Lists instance ids by scanning the real app instance store. */
    private static List<String> w0204ListInstanceIds(Path storeDir) throws IOException {
        List<String> ids = new ArrayList<>();
        if (!Files.isDirectory(storeDir)) return ids;
        try (var stream = Files.list(storeDir)) {
            for (Path p : stream.collect(Collectors.toList())) {
                String name = p.getFileName().toString();
                if (name.endsWith(".properties")) {
                    ids.add(name.substring(0, name.length() - ".properties".length()));
                }
            }
        }
        return ids;
    }

    private static Path w0204EvidenceDir(Context target) throws IOException {
        return Files.createDirectories(target.getFilesDir().toPath().resolve(W0204_EVIDENCE_DIR));
    }

    private void w0204WriteEvidence(Context target, String action, org.json.JSONObject payload)
            throws IOException {
        Path file = w0204EvidenceDir(target).resolve(action + ".json");
        Files.write(file, payload.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** Best-effort failure snapshot: UI texts + partial live evidence. Never masks the error. */
    private void w0204FlushFailureEvidence(Context target, Throwable failure) {
        try {
            org.json.JSONObject payload = w0204LiveEvidence == null
                    ? new org.json.JSONObject() : new org.json.JSONObject(w0204LiveEvidence.toString());
            payload.put("failure", String.valueOf(failure));
            if (action != null && action.startsWith("w0205_")) {
                w0205WriteEvidence(target, action + "-failure", payload);
            } else if (action != null && action.startsWith("w0206_")) {
                w0206WriteEvidence(target, action + "-failure", payload);
            } else if (action != null && action.startsWith("w0208_")) {
                payload.put("distro_id", w0208Distro);
                payload.put("run_token", w0208RunToken);
                payload.put("stage", stage);
                String distro = switch (w0208Distro) {
                    case "almalinux", "rocky" -> w0208Distro;
                    default -> "invalid";
                };
                w0208WriteEvidence(target, "lifecycle-" + distro + "-failure", payload);
            } else if (action != null && action.startsWith("w0209_")) {
                payload.put("distro_id", w0208Distro);
                payload.put("run_token", w0208RunToken);
                payload.put("stage", stage);
                String distro = "fedora".equals(w0208Distro) ? "fedora" : "invalid";
                w0209WriteEvidence(target, "lifecycle-" + distro + "-failure", payload);
            } else if (action != null && action.startsWith("w0210_")) {
                payload.put("distro_id", w0208Distro);
                payload.put("run_token", w0208RunToken);
                payload.put("stage", stage);
                String distro = "opensuse".equals(w0208Distro) ? "opensuse" : "invalid";
                w0210WriteEvidence(target, "lifecycle-" + distro + "-failure", payload);
            } else {
                w0204WriteEvidence(target, action + "-failure", payload);
            }
        } catch (Throwable ignored) {
        }
    }

    private static Path w0205EvidenceDir(Context target) throws IOException {
        return Files.createDirectories(target.getFilesDir().toPath().resolve(W0205_EVIDENCE_DIR));
    }

    private static void w0205WriteEvidence(Context target, String actionName, org.json.JSONObject payload)
            throws IOException {
        Path file = w0205EvidenceDir(target).resolve(actionName + ".json");
        Files.write(file, payload.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static Path w0206EvidenceDir(Context target) throws IOException {
        return Files.createDirectories(target.getFilesDir().toPath().resolve(W0206_EVIDENCE_DIR));
    }

    private static Path w0208EvidenceDir(Context target) throws IOException {
        return Files.createDirectories(target.getFilesDir().toPath().resolve(W0208_EVIDENCE_DIR));
    }

    private static void w0208WriteEvidence(Context target, String actionName, org.json.JSONObject payload)
            throws IOException {
        Path file = w0208EvidenceDir(target).resolve(actionName + ".json");
        Files.write(file, payload.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static Path w0209EvidenceDir(Context target) throws IOException {
        return Files.createDirectories(target.getFilesDir().toPath().resolve(W0209_EVIDENCE_DIR));
    }

    private static void w0209WriteEvidence(Context target, String actionName, org.json.JSONObject payload)
            throws IOException {
        Path file = w0209EvidenceDir(target).resolve(actionName + ".json");
        Files.write(file, payload.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static Path w0210EvidenceDir(Context target) throws IOException {
        return Files.createDirectories(target.getFilesDir().toPath().resolve(W0210_EVIDENCE_DIR));
    }

    private static void w0210WriteEvidence(Context target, String actionName, org.json.JSONObject payload)
            throws IOException {
        Path file = w0210EvidenceDir(target).resolve(actionName + ".json");
        Files.write(file, payload.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void w0206WriteEvidence(Context target, String actionName, org.json.JSONObject payload)
            throws IOException {
        Path file = w0206EvidenceDir(target).resolve(actionName + ".json");
        Files.write(file, payload.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static synchronized void w0205SaveState(Context target, String key, String value)
            throws IOException {
        Path evDir = w0205EvidenceDir(target);
        Path stateFile = evDir.resolve(W0205_STATE_FILE);
        Properties props = new Properties();
        if (Files.isRegularFile(stateFile)) {
            try (InputStream in = Files.newInputStream(stateFile)) {
                props.load(in);
            }
        }
        if (value == null) {
            props.remove(key);
        } else {
            props.setProperty(key, value);
        }
        Path tmp = evDir.resolve(W0205_STATE_FILE + ".tmp");
        try (OutputStream out = Files.newOutputStream(tmp)) {
            props.store(out, "w0205 cross-action state");
        }
        Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING);
    }

    private static synchronized String w0205LoadState(Context target, String key)
            throws IOException {
        Path stateFile = w0205EvidenceDir(target).resolve(W0205_STATE_FILE);
        if (!Files.isRegularFile(stateFile)) {
            return null;
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(stateFile)) {
            props.load(in);
        }
        return props.getProperty(key);
    }

    private static InstanceStrategyLauncher.LaunchParameters paramsForUbuntu(
            InstanceLifecycle.Instance inst, Path distroInputsDir, Path instanceRuntimeDir) {
        return new InstanceStrategyLauncher.LaunchParameters(
                inst.id(), inst.bridgeToken(), UBUNTU_UML_TAR, inst.rootVolume().toString(),
                instanceRuntimeDir.toString(), distroInputsDir.toString(), inst.guestPassword(),
                inst.hardwareConfig(), null, null, null, inst.hostname(),
                inst.defaultUser(), inst.hasSudo(), null, inst.kernelProfile());
    }

    private static void w0204PutShots(org.json.JSONObject payload, String key, List<Path> shots) {
        org.json.JSONArray arr = new org.json.JSONArray();
        for (Path shot : shots) {
            arr.put(shot.getFileName().toString());
        }
        try {
            payload.put(key, arr);
        } catch (org.json.JSONException ignored) {
        }
    }

    private static org.json.JSONObject w0204UiSnapshot(UiDeviceRef ui) {
        org.json.JSONObject snapshot = new org.json.JSONObject();
        try {
            org.json.JSONArray texts = new org.json.JSONArray();
            for (String text : W0204UiDriver.visibleTexts(ui.device, 120)) {
                texts.put(text);
            }
            snapshot.put("package", ui.device.getCurrentPackageName());
            snapshot.put("visible_texts", texts);
        } catch (Throwable ignored) {
        }
        return snapshot;
    }

    /** Single-slot holder so helper methods can pass the UiDevice around cleanly. */
    private static final class UiDeviceRef {
        final androidx.test.uiautomator.UiDevice device;
        UiDeviceRef(Instrumentation instrumentation) {
            this.device = W0204UiDriver.deviceFor(instrumentation);
        }
    }

    private TerminalActivity resumedTerminal;

    @Override public void callActivityOnResume(Activity activity) {
        super.callActivityOnResume(activity);
        if (activity instanceof TerminalActivity terminal) resumedTerminal = terminal;
    }

    @Override public void callActivityOnPause(Activity activity) {
        if (activity == resumedTerminal) resumedTerminal = null;
        super.callActivityOnPause(activity);
    }

    /** Android can expose ModernTerminalView as its ScrollView base class. Check the
     * attached holder on the UI thread before tapping and sending real key events. */
    private void focusTerminal(UiDeviceRef ui, ExecutionSessionRegistry.LiveSession live) {
        long deadline = SystemClock.elapsedRealtime() + W0204_UI_TIMEOUT_MS;
        boolean tapped = false;
        while (SystemClock.elapsedRealtime() < deadline) {
            android.graphics.Rect bounds = new android.graphics.Rect();
            AtomicBoolean focused = new AtomicBoolean();
            runOnMainSync(() -> {
                ModernTerminalView terminal = resumedTerminal == null ? null
                        : resumedTerminal.attachedTerminalView(live.holder());
                if (terminal != null && terminal.hasWindowFocus() && terminal.getGlobalVisibleRect(bounds)) {
                    focused.set(terminal.hasFocus());
                } else {
                    bounds.setEmpty();
                }
            });
            if (tapped && focused.get()) return;
            if (!tapped && !bounds.isEmpty()) tapped = ui.device.click(bounds.centerX(), bounds.centerY());
            SystemClock.sleep(300L);
        }
        throw new AssertionError("native terminal did not focus the expected live session");
    }

    /**
     * W02·04 action 1: real-click wizard creation of a Debian 13 full-profile
     * instance, real UI launch, real terminal typing, and instance detail
     * inspection. Shuts the instance down before the next probe.
     */
    private void runW0204WizardCreate(Context target, Bundle out) throws Exception {
        reportStage("w0204_wizard_init");
        Path filesDir = target.getFilesDir().toPath();
        Path evDir = w0204EvidenceDir(target);
        Path shotsDir = evDir.resolve("shots");
        org.json.JSONObject evidence = new org.json.JSONObject();
        w0204LiveEvidence = evidence;
        List<Path> shots = new ArrayList<>();
        UiDeviceRef ui = new UiDeviceRef(this);

        require(Files.isRegularFile(filesDir.resolve("distro-inputs").resolve(DEBIAN_TAR)),
                "w0204 wizard requires the staged Debian seed");
        Path storeDir = filesDir.resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        List<String> before = w0204ListInstanceIds(storeDir);
        evidence.put("instances_before", before.size());

        configureUmlWizard(target, ui, "debian", "Debian", evidence, shots, shotsDir);
        W0204UiDriver.click(ui.device, "确认部署", W0204_UI_TIMEOUT_MS);
        reportStage("w0204_wizard_creating");
        // Observe the new instance in the real store before addressing it by ID.
        long deadline = SystemClock.elapsedRealtime() + 900_000L;
        String createdCard = null;
        while (SystemClock.elapsedRealtime() < deadline) {
            List<String> now = w0204ListInstanceIds(storeDir);
            List<String> added = new ArrayList<>(now);
            added.removeAll(before);
            require(added.size() <= 1, "Debian wizard created multiple instances");
            if (!added.isEmpty()) {
                createdCard = added.get(0);
                break;
            }
            SystemClock.sleep(1_000L);
        }
        require(createdCard != null, "wizard creation did not produce an instance");
        evidence.put("created_instance_id", createdCard);
        shots.add(W0204UiDriver.screenshot(ui.device, shotsDir, "wizard-created"));
        InstanceLifecycle.Instance created = store.load(createdCard);
        require("debian".equals(created.distro().id()), "wizard created a non-debian instance");
        require(W0204_USERNAME.equals(created.defaultUser()),
                "wizard identity was not the ordinary user");
        require(created.executionIdentity().strategy().strategy()
                        == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "wizard created non-UML strategy: " + created.executionIdentity());
        require(created.executionIdentity().volumeFormat().format() == StorageContract.RootVolumeFormat.RAW_SPARSE,
                "wizard created unexpected volume format: " + created.executionIdentity());
        require("full-smp-arm64".equals(created.kernelProfile()),
                "wizard did not persist full-smp-arm64 kernelProfile: " + created.kernelProfile());
        require(created.hardwareConfig().cpuCores() >= UmlLaunchSpec.MIN_SMP_VCPUS,
                "wizard persisted fewer than the SMP minimum vCPUs: " + created.hardwareConfig().cpuCores());
        Path mirrorFile = storeDir.resolve(createdCard + ".mirror");
        if (Files.isRegularFile(mirrorFile)) {
            String mirrorText = new String(Files.readAllBytes(mirrorFile), StandardCharsets.UTF_8);
            require(mirrorText.contains("deb.debian.org") && !mirrorText.contains("mirrors.aliyun.com"),
                    "wizard did not persist OFFICIAL mirror source: " + mirrorText);
        }
        w0204SaveState(target, "instance_id", createdCard);
        out.putString("w0204_created_instance", createdCard);

        w0204OpenDetailActivity(target, ui, createdCard);
        W0204UiDriver.click(ui.device, "启动实例", W0204_UI_TIMEOUT_MS);
        reportStage("w0204_wizard_first_boot");
        long bootDeadline = SystemClock.elapsedRealtime() + 900_000L;
        ExecutionSession session = null;
        while (SystemClock.elapsedRealtime() < bootDeadline) {
            session = ExecutionSessionRegistry.get(createdCard);
            if (session != null) break;
            SystemClock.sleep(500L);
        }
        require(session instanceof UmlInstanceLauncher.Session,
                "UI launch did not register UmlInstanceLauncher.Session, got "
                        + (session == null ? "null" : session.getClass().getName()));
        UmlInstanceLauncher.Session umlSession = (UmlInstanceLauncher.Session) session;
        ExecutionSessionRegistry.LiveSession live =
                ExecutionSessionRegistry.getLiveSession(createdCard);
        require(live != null, "UI launch missing LiveSession");
        long t0 = SystemClock.elapsedRealtime();
        awaitPrompt(live, 900_000L);
        long promptMs = SystemClock.elapsedRealtime() - t0;
        awaitSystemdActive(live, 600_000L);
        umlSession.markShellReady();
        ensureBridgeReady(umlSession, created.bridgeToken());
        LaunchTimeline timeline = umlSession.launchTimeline();
        out.putLong("w0204_first_boot_prompt_ms", promptMs);
        evidence.put("first_boot_prompt_ms", promptMs);
        evidence.put("strategy", "USER_MODE_KERNEL");
        evidence.put("kernel_profile", created.kernelProfile());
        evidence.put("resolved_vcpus", timeline.resolvedVcpuCount());
        evidence.put("t0_to_bridge_ready_ms", timeline.elapsedMs(LaunchTimeline.Stage.BRIDGE_READY));
        evidence.put("t0_to_systemd_ready_ms", timeline.elapsedMs(LaunchTimeline.Stage.SYSTEMD_READY));
        evidence.put("cred_outcome", timeline.credentialsOnlyOutcome().name());
        evidence.put("instance_strategy",
                created.executionIdentity().strategy().strategy().name());

        evidence.put("host_page_size", android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE));
        String guestVerify = runGuestCmd(
                live,
                "sh -ec '"
                        + "UNAME_R=$(uname -r); NPROC=$(nproc); PID1=$(cat /proc/1/comm); "
                        + "GPAGE=$(getconf PAGESIZE); IUSER=$(cat /etc/orchestella/instance-user); "
                        + "test -x /usr/local/lib/orchestella/profilectl; "
                        + "test -f /usr/local/lib/orchestella/inputs.json; "
                        + "grep -q \"runtime=uml\" /var/lib/orchestella/provision/state; "
                        + "printf \"GUEST_OK;UNAME=%s;NPROC=%s;GPAGE=%s;PID1=%s;IUSER=%s\\n\" "
                        + "\"$UNAME_R\" \"$NPROC\" \"$GPAGE\" \"$PID1\" \"$IUSER\"'",
                "__W0204_GVER__",
                45_000L);
        String gLine = extractResultLine(guestVerify, "GUEST_OK;");
        require(!gLine.isEmpty(), "wizard guest baseline verify failed: " + guestVerify);
        require("systemd".equals(extractField(gLine, "PID1=")), "PID1 is not systemd: " + gLine);
        require(W0204_USERNAME.equals(extractField(gLine, "IUSER=")), "instance-user mismatch: " + gLine);
        require(Integer.parseInt(extractField(gLine, "NPROC=")) >= 2, "nproc < 2: " + gLine);
        evidence.put("guest_uname", extractField(gLine, "UNAME="));
        evidence.put("guest_nproc", extractField(gLine, "NPROC="));
        evidence.put("guest_page_size", Integer.parseInt(extractField(gLine, "GPAGE=")));

        // Real terminal typing: focus the canvas terminal and type through the
        // IME bridge; verify the echo on the same PTY via the bridge stream.
        focusTerminal(ui, live);
        final StringBuilder typedCapture = new StringBuilder();
        final CountDownLatch typedLatch = new CountDownLatch(1);
        live.setOutputListener(chunk -> {
            if (chunk == null) return;
            synchronized (typedCapture) {
                typedCapture.append(chunk);
                if (typedCapture.indexOf("W0204_UI_TERMINAL_OK") >= 0) {
                    typedLatch.countDown();
                }
            }
        });
        try {
            W0204UiDriver.typeText(this, "echo W0204_UI_TERMINAL_OK");
            ui.device.pressEnter();
            require(typedLatch.await(20_000L, TimeUnit.MILLISECONDS),
                    "typed terminal command did not echo");
        } finally {
            live.setOutputListener(null);
        }
        evidence.put("terminal_typed_echo", true);
        shots.add(W0204UiDriver.screenshot(ui.device, shotsDir, "terminal-typed"));

        w0204OpenDetailActivity(target, ui, createdCard);
        UiObject2 detailEntry = featureEntry(ui);
        evidence.put("detail_open", true);
        evidence.put("detail_feature_label", detailEntry.getContentDescription());
        evidence.put("detail_texts", w0204UiSnapshot(ui));
        shots.add(W0204UiDriver.screenshot(ui.device, shotsDir, "instance-detail"));

        // Leave STOPPED via real UI click so residual processes == 0 between actions.
        w0204StopViaDetailUi(target, ui, store, createdCard, "w0204_wizard_ui_stop");
        w0204PutShots(evidence, "shots", shots);
        w0204WriteEvidence(target, "w0204_wizard_create", evidence);
        out.putString("w0105_summary", "w0204_wizard_create_ui_ok");
    }

    /** Follow the same catalog, installer steps and deployment confirmation for every W02 distro. */
    private void configureUmlWizard(Context target, UiDeviceRef ui, String distroId, String title,
            org.json.JSONObject evidence, List<Path> shots, Path shotsDir) throws Exception {
        boolean candidate = evidence == null;
        boolean arch = "arch".equals(distroId);
        boolean ubuntu = distroId.equals("ubuntu");
        String prefix = ubuntu ? "w0205-" : "";
        W0204UiDriver.wakeAndUnlockDevice(ui.device);
        target.startActivity(new Intent(target, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
        if (arch && w0207ManualCreate) {
            reportStage("w0207_wait_for_manual_confirmation");
            W0204UiDriver.requireNode(ui.device, W0204UiDriver.button("确认部署"), 900_000L);
            w0207RequireSummary(ui);
            return;
        }
        W0204UiDriver.openCatalogue(ui.device, W0204_UI_TIMEOUT_MS);
        if (arch) {
            String entry = W0204UiDriver.scrollTo(ui.device, By.desc(Pattern.compile("配置|核对配置"))
                    .clickable(true).enabled(true).hasAncestor(By.res("distro_card_arch")), W0204_UI_TIMEOUT_MS)
                    .getContentDescription();
            W0204UiDriver.clickInPanel(ui.device, "distro_card_arch", entry, W0204_UI_TIMEOUT_MS);
            // The selected, expanded card includes the version and architecture in its label.
            W0204UiDriver.scrollTo(ui.device, By.desc(Pattern.compile("(?s)Arch Linux(?:\\s.*)?")).selected(true),
                    W0204_UI_TIMEOUT_MS);
        } else {
            W0204UiDriver.clickInPanel(ui.device, "distro_card_" + distroId, "配置", W0204_UI_TIMEOUT_MS);
            W0204UiDriver.requireNode(ui.device, By.desc(title).selected(true), W0204_UI_TIMEOUT_MS);
        }
        W0204UiDriver.scrollAndClick(ui.device, "继续配置", W0204_UI_TIMEOUT_MS);
        requireWizardStep(ui, 1);
        if (!candidate) {
            shots.add(W0204UiDriver.screenshot(ui.device, shotsDir, prefix + "wizard-open"));
            evidence.put("wizard_open_texts", w0204UiSnapshot(ui));
        }

        W0204UiDriver.click(ui.device, arch ? "分配资源" : "下一步", W0204_UI_TIMEOUT_MS);
        requireWizardStep(ui, 2);
        if (arch) {
            UiObject2 choice = W0204UiDriver.requireNode(ui.device,
                    By.desc(Pattern.compile("(?s)UML · 测试|.*（完整档 SMP）.*")), W0204_UI_TIMEOUT_MS);
            if ("UML · 测试".equals(choice.getContentDescription()) && !choice.isSelected()) {
                W0204UiDriver.click(ui.device, "UML · 测试", W0204_UI_TIMEOUT_MS);
            }
        } else if (candidate) {
            // Only candidate distros explicitly opt in. Wait for preflight to offer UML.
            UiObject2 uml = W0204UiDriver.requireNode(ui.device, W0204UiDriver.button("UML"), W0204_UI_TIMEOUT_MS);
            if (!uml.isSelected()) uml.click();
        } else {
            ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight preflight =
                    StandaloneUmlPreflightProbe.forAndroid(target,
                            UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64, distroId, false).probe();
            evidence.put("wizard_uml_preflight_status", preflight.status().name());
            evidence.put("wizard_uml_preflight_detail", preflight.detail());
            if (ubuntu) require(preflight.status() == ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
                    "Ubuntu UML preflight not READY: " + preflight.detail());
        }
        // Debian and Ubuntu must project UML and the default SMP allocation without assistance.
        W0204UiDriver.requireNode(ui.device, By.descContains("（完整档 SMP）"), W0204_UI_TIMEOUT_MS);
        UiObject2 quota = W0204UiDriver.scrollTo(ui.device,
                By.res("install_cpu_value"), W0204_UI_TIMEOUT_MS);
        String quotaLabel = quota.getContentDescription();
        if (quotaLabel == null || quotaLabel.isBlank()) quotaLabel = quota.getText();
        require(quotaLabel != null && quotaLabel.matches("[1-9]\\d* vCPU"),
                "unexpected vCPU quota semantics label: " + quotaLabel);
        int cores = Integer.parseInt(quotaLabel.split(" ")[0]);
        if (candidate && cores < UmlLaunchSpec.MIN_SMP_VCPUS) {
            W0204UiDriver.click(ui.device, "增加 vCPU", W0204_UI_TIMEOUT_MS);
        }
        W0204UiDriver.requireNode(ui.device,
                By.res("install_cpu_value").desc(
                        Pattern.compile("([" + UmlLaunchSpec.MIN_SMP_VCPUS + "-9]|[1-9]\\d+) vCPU")),
                15_000L);
        if (candidate) {
            lastWizardHardwareTexts = W0204UiDriver.visibleTexts(ui.device, 160);
        } else {
            evidence.put("uml_strategy_selected", true);
            evidence.put("hardware_texts", w0204UiSnapshot(ui));
            shots.add(W0204UiDriver.screenshot(ui.device, shotsDir, prefix + "wizard-hardware"));
        }

        W0204UiDriver.click(ui.device, arch ? "配置存储" : "下一步", W0204_UI_TIMEOUT_MS);
        requireWizardStep(ui, 3);
        W0204UiDriver.scrollAndClick(ui.device, "指定镜像", W0204_UI_TIMEOUT_MS);
        String official = DistroMirrorProvisioner.MirrorSource.OFFICIAL.displayName();
        W0204UiDriver.scrollAndClick(ui.device, official, W0204_UI_TIMEOUT_MS);
        W0204UiDriver.requireNode(ui.device, By.desc(official).selected(true), W0204_UI_TIMEOUT_MS);
        if (!candidate) {
            String host = ubuntu ? "ports.ubuntu.com" : "deb.debian.org";
            UiObject2 preview = W0204UiDriver.scrollTo(ui.device, By.descContains(host), W0204_UI_TIMEOUT_MS);
            require(W0204FlutterEvidence.matchesMirror(distroId, preview.getContentDescription()),
                    "unexpected official mirror preview for " + distroId);
            evidence.put("mirror_source_selected", "OFFICIAL");
            shots.add(W0204UiDriver.screenshot(ui.device, shotsDir,
                    ubuntu ? "w0205-wizard-network" : "wizard-network-official"));
        }

        W0204UiDriver.click(ui.device, arch ? "核对配置" : "下一步", W0204_UI_TIMEOUT_MS);
        requireWizardStep(ui, 4);
        UiObject2 username = W0204UiDriver.scrollTo(ui.device,
                By.clazz("android.widget.EditText").text("root"), W0204_UI_TIMEOUT_MS);
        if (arch) {
            typeWizardIdentity(ui, username, W0204_USERNAME);
            typeWizardIdentity(ui, W0204UiDriver.scrollTo(ui.device,
                    By.clazz("android.widget.EditText").text(W0204_HOSTNAME),
                    W0204_UI_TIMEOUT_MS), w0207Hostname());
        } else {
            username.setText(W0204_USERNAME);
            W0204UiDriver.requireNode(ui.device,
                    By.clazz("android.widget.EditText").text(W0204_USERNAME), 10_000L);
        }
        if (!candidate) {
            evidence.put("username_typed", W0204_USERNAME);
            evidence.put("username_set_via_a11y", true);
            shots.add(W0204UiDriver.screenshot(ui.device, shotsDir, prefix + "wizard-identity"));
        }
        W0204UiDriver.click(ui.device, "创建实例", W0204_UI_TIMEOUT_MS);
        if (arch) {
            W0204UiDriver.requireNode(ui.device, W0204UiDriver.button("确认部署"), W0204_UI_TIMEOUT_MS);
            w0207RequireSummary(ui);
            return;
        }
        // Check the actual summary before submitting. The earlier preview may have been superseded.
        String summary = W0204UiDriver.requireNode(ui.device,
                By.descContains("用户  " + W0204_USERNAME + " · "), W0204_UI_TIMEOUT_MS).getContentDescription();
        require(summary.startsWith(title) && summary.contains("（完整档 SMP）")
                        && summary.contains("软件源  " + official) && summary.contains("主机  " + W0204_HOSTNAME),
                "deployment summary no longer matches the selected distro, strategy, mirror or identity");
        if (!candidate) evidence.put("hostname_kept", W0204_HOSTNAME);
    }

    // Accessibility setText can update a Flutter semantics node without committing
    // its editing value. Exercise the focused input path and still verify the summary.
    private void typeWizardIdentity(UiDeviceRef ui, UiObject2 field, String value) {
        String previous = field.getText();
        field.click();
        W0204UiDriver.requireNode(ui.device,
                By.clazz("android.widget.EditText").text(previous).focused(true), 10_000L);
        // Some input methods consume Ctrl+A. Erase the known ASCII default
        // from the end, allowing each edit to reach the platform channel.
        ui.device.waitForIdle(1_000L);
        sendKeyDownUpSync(KeyEvent.KEYCODE_MOVE_END);
        for (int i = 0; i < previous.length(); i++) {
            sendKeyDownUpSync(KeyEvent.KEYCODE_DEL);
            SystemClock.sleep(120L);
        }
        for (int i = 0; i < value.length(); i++) {
            sendStringSync(value.substring(i, i + 1));
            SystemClock.sleep(120L);
        }
        W0204UiDriver.requireNode(ui.device,
                By.clazz("android.widget.EditText").text(value), 10_000L);
        if (getUiAutomation().getWindows().stream().anyMatch(window ->
                window.getType() == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD)) {
            ui.device.pressBack();
            ui.device.waitForIdle(1_000L);
        }
    }

    private static void requireWizardStep(UiDeviceRef ui, int step) {
        W0204UiDriver.requireNode(ui.device, By.descContains("新建实例 · 第 " + step + " 步，共 4 步"),
                W0204_UI_TIMEOUT_MS);
    }

    /** Best-effort session cleanup on W02·04 action exit so a failed action never leaves state=RUNNING. */
    private static void w0204BestEffortStopAndReconcile(
            Context target, InstanceLifecycle.FileStore store, String instanceId) {
        if (instanceId == null || instanceId.isBlank()) {
            return;
        }
        ExecutionSession live = ExecutionSessionRegistry.get(instanceId);
        if (live != null) {
            cleanupSessionSafely(
                    live,
                    store,
                    new InstanceLifecycle.Controller(store, Clock.systemUTC()),
                    instanceId,
                    "",
                    target);
        } else {
            reconcileStopState(
                    store,
                    new InstanceLifecycle.Controller(store, Clock.systemUTC()),
                    instanceId);
        }
    }

    /**
     * W02·04 action 2 (device online): real-click Docker Engine install and
     * start through the feature card. The online apt transaction and the
     * registry pull of the pinned ARM64 digest are performed by the product
     * path itself (profilectl), so the evidence comes from the App control
     * plane, not from the engineering probe.
     */
    private void runW0204FeatureOnline(Context target, Bundle out) throws Exception {
        reportStage("w0204_feature_init");
        Path filesDir = target.getFilesDir().toPath();
        Path evDir = w0204EvidenceDir(target);
        Path shotsDir = evDir.resolve("shots");
        org.json.JSONObject evidence = new org.json.JSONObject();
        List<Path> shots = new ArrayList<>();
        UiDeviceRef ui = new UiDeviceRef(this);

        Path storeDir = filesDir.resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        String instanceId = w0204ResolveInstanceId(target, storeDir);
        InstanceLifecycle.Instance inst = store.load(instanceId);
        out.putString("w0204_instance", instanceId);
        evidence.put("instance_id", instanceId);

        try {
            UmlInstanceLauncher.Session umlSession =
                    w0204OpenDetailAndStartUi(target, ui, store, instanceId, "w0204_feature");
        ExecutionSessionRegistry.LiveSession live =
                ExecutionSessionRegistry.getLiveSession(instanceId);
        require(live != null, "feature action missing LiveSession");
        BridgeClient bridge = ensureBridgeReady(umlSession, inst.bridgeToken());
        require(bridge.ping().accepted(), "bridge ping failed before feature install");

        w0204OpenFeaturesViaDetailUi(target, ui, instanceId, evidence);
        W0204FlutterEvidence initial = awaitDocker(ui, W0204_UI_TIMEOUT_MS, State.PLANNED, State.FAILED);
        evidence.put("initial_status", initial.rendered());
        shots.add(W0204UiDriver.screenshot(ui.device, shotsDir, "features-initial"));

        // Real click: INSTALL (product path → profilectl install → online apt).
        clickDocker(ui, initial.state() == State.FAILED ? "重试安装" : "安装");
        reportStage("w0204_feature_installing");
        W0204FlutterEvidence installed = awaitDocker(ui, W0204_STATUS_POLL_TIMEOUT_MS,
                State.INSTALLED, State.ACTIVE, State.STOPPED);
        require(!installed.version().isEmpty(), "Docker card did not render a package version");
        evidence.put("status_after_install", installed.rendered());
        shots.add(W0204UiDriver.screenshot(ui.device, shotsDir, "features-installed"));

        // Reopen with a fresh one-use route. Neither credentials nor guest commands go in extras.
        require(ui.device.pressHome(), "could not background the feature page");
        SystemClock.sleep(1_500L);
        target.startActivity(WorkstationRoute.guestFeatures(target, instanceId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
        requireUmlFeatureBoundary(ui);
        W0204FlutterEvidence resumed = awaitDocker(ui, 30_000L, State.INSTALLED, State.ACTIVE, State.STOPPED);
        require(installed.version().equals(resumed.version()), "Docker version changed after resume");
        evidence.put("bg_fg_persisted", true);

        // Real click: START (product path → start_docker_engine → registry pull).
        clickDocker(ui, "启动");
        reportStage("w0204_feature_starting");
        W0204FlutterEvidence ready = awaitDocker(ui, W0204_STATUS_POLL_TIMEOUT_MS, State.READY);
        evidence.put("status_ready", ready.rendered());
        shots.add(W0204UiDriver.screenshot(ui.device, shotsDir, "features-ready"));

        // Ready cards deliberately have no second Start button. Exercise the same authenticated
        // guest's idempotence and re-read the real UI, recording the two paths separately.
        require(ExecutionSessionRegistry.get(instanceId) == umlSession, "Docker session changed");
        BridgeClient.Result before = bridge.feature("STATUS", "docker-engine");
        require(before.accepted(), "unable to verify Docker before repeated START");
        GuestFeatureStatus running = GuestFeatureStatus.parse(before.payload());
        require("docker-engine".equals(running.profile()) && running.ready(), "Docker not ready before repeated START");
        BridgeClient.Result repeated = bridge.feature("START", "docker-engine");
        require(repeated.accepted(), "idempotent Docker START was rejected");
        GuestFeatureStatus repeatedStatus = GuestFeatureStatus.parse(repeated.payload());
        require("docker-engine".equals(repeatedStatus.profile()) && repeatedStatus.ready()
                        && running.generation().equals(repeatedStatus.generation())
                        && ExecutionSessionRegistry.get(instanceId) == umlSession,
                "idempotent Docker START changed the job, boot or ready state");
        clickDocker(ui, "刷新状态");
        awaitDocker(ui, 60_000L, State.READY);
        evidence.put("start_idempotent_path", "authenticated_bridge_then_ui_refresh");
        evidence.put("start_idempotent", true);

        // Runtime facts through the same session bridge (diagnostic depth).
        String dockerInfo = runGuestCmd(
                live,
                "docker info -f \"VER={{.ServerVersion}};DRV={{.Driver}};CG={{.CgroupVersion}}:{{.CgroupDriver}};RT={{.DefaultRuntime}}\"",
                "__W0204_DINFO__",
                45_000L);
        require(dockerInfo.contains("DRV=overlay2") && dockerInfo.contains("CG=2:"),
                "docker runtime facts degraded: " + dockerInfo);
        out.putString("w0204_docker_info", extractResultLine(dockerInfo, "VER="));
        evidence.put("docker_info", extractResultLine(dockerInfo, "VER="));

        // The FEATURE start pulled the pinned ARM64 digest from the registry:
        // RepoDigests on the local image must now carry it.
        String digestRes = runGuestCmd(
                live,
                "docker image inspect --format '{{json .RepoDigests}}' "
                        + W0204_ALPINE_DIGEST,
                "__W0204_DIG__",
                30_000L);
        require(digestRes.contains("docker.io/library/alpine@sha256:24bb3511"),
                "pinned digest not present after FEATURE registry pull: " + digestRes);
        evidence.put("registry_digest", "docker.io/library/alpine@sha256:24bb3511");

        // Cancel while the job is running, then require an actual successful restart.
        clickDocker(ui, "停止");
        awaitDocker(ui, 60_000L, State.STOPPED);
        clickDocker(ui, "启动");
        clickDocker(ui, "取消任务");
        evidence.put("cancelled_status", awaitDocker(ui, 90_000L, State.CANCELLED).rendered());
        clickDocker(ui, "启动");
        evidence.put("restarted_status", awaitDocker(ui, 300_000L, State.READY).rendered());
        evidence.put("stop_start_cancel_cycle", true);

        w0204StopViaDetailUi(target, ui, store, instanceId, "w0204_feature_ui_stop");
        out.putString("w0105_summary", "w0204_feature_online_install_start_ready");
        w0204PutShots(evidence, "shots", shots);
        w0204WriteEvidence(target, "w0204_feature_online", evidence);
        } finally {
            w0204BestEffortStopAndReconcile(target, store, instanceId);
        }
    }

    /**
     * W02·04 action 3 (device offline; the runner disables Wi-Fi first): the
     * offline signed-APT path, offline docker load, TAG-based workload suite,
     * and the accurate failed feature state when the product START is attempted
     * without network. Wi-Fi stays off until the runner re-enables it.
     */
    private void runW0204OfflineLeg(Context target, Bundle out) throws Exception {
        reportStage("w0204_offline_init");
        Path filesDir = target.getFilesDir().toPath();
        Path evDir = w0204EvidenceDir(target);
        Path shotsDir = evDir.resolve("shots");
        org.json.JSONObject evidence = new org.json.JSONObject();
        List<Path> shots = new ArrayList<>();
        UiDeviceRef ui = new UiDeviceRef(this);

        Path storeDir = filesDir.resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        String instanceId = w0204ResolveInstanceId(target, storeDir);
        InstanceLifecycle.Instance inst = store.load(instanceId);
        try {
        UmlInstanceLauncher.Session umlSession =
                w0204OpenDetailAndStartUi(target, ui, store, instanceId, "w0204_offline");
        require(umlSession.launchTimeline().credentialsOnlyOutcome()
                        == LaunchTimeline.CredentialsOnlyOutcome.HIT,
                "offline boot did not HIT credentials cache");
        ExecutionSessionRegistry.LiveSession live =
                ExecutionSessionRegistry.getLiveSession(instanceId);
        require(live != null, "offline leg missing LiveSession");
        ensureBridgeReady(umlSession, inst.bridgeToken());

        // A new boot invalidates the previous runtime proof. A stopped service has no
        // Stop action. Exercise that action below after the real offline workload.
        w0204OpenFeaturesViaDetailUi(target, ui, instanceId, evidence);
        evidence.put("instance_id", instanceId);
        W0204FlutterEvidence initial = awaitDocker(ui, W0204_UI_TIMEOUT_MS,
                State.INSTALLED, State.ACTIVE, State.STOPPED, State.READY);
        if (initial.state() == State.ACTIVE || initial.state() == State.READY) {
            clickDocker(ui, "停止");
            awaitDocker(ui, 60_000L, State.STOPPED);
        }

        // 2. Offline honesty: with Wi-Fi down, the default signed sources must
        // fail closed (no silent unauthenticated fallback), while the locally
        // pulled digest image keeps the container workload fully offline.
        String offlineAptRes = runGuestCmd(
                live,
                "sh -ec '"
                        + "if timeout -k 5 90 apt-get update -o Acquire::ForceIPv4=true -o Acquire::Retries=0 "
                        + "-o APT::Update::Error-Mode=any </dev/null >/tmp/w0204-offline-apt.log 2>&1; then "
                        + "printf \"OFFLINE_APT_%s\\n\" \"UNEXPECTED_SUCCESS\"; else "
                        + "printf \"OFFLINE_APT_%s\\n\" \"BLOCKED_AS_EXPECTED\"; fi'",
                "__W0204_OAPT__",
                120_000L);
        require(offlineAptRes.contains("OFFLINE_APT_BLOCKED_AS_EXPECTED"),
                "offline apt update unexpectedly succeeded: " + offlineAptRes);
        out.putString("w0204_offline_apt", "BLOCKED_AS_EXPECTED");
        evidence.put("offline_apt", "default signed sources fail closed without network");

        // 3. Offline docker suite against the locally pulled digest image:
        // limits, named volume write/read round trip (no registry access).
        String offlineDocker = runGuestCmd(
                live,
                "sh -ec '"
                        + "systemctl start containerd.service docker.service; "
                        + "for i in $(seq 1 30); do docker info >/dev/null 2>&1 && break; sleep 1; done; "
                        + "docker run --rm --memory=64m --pids-limit=32 " + W0204_ALPINE_DIGEST
                        + " sh -ec \"cat /sys/fs/cgroup/memory.max /sys/fs/cgroup/pids.max\" >/dev/null; "
                        + "docker volume create w0204-data >/dev/null 2>&1 || :; "
                        + "docker run --rm -v w0204-data:/data " + W0204_ALPINE_DIGEST
                        + " sh -ec \"printf 'W0204_OFFLINE_VOLUME_PAYLOAD\\n' >/data/persist.txt\"; "
                        + "VSHA=$(docker run --rm -v w0204-data:/data " + W0204_ALPINE_DIGEST
                        + " sha256sum /data/persist.txt | cut -d\" \" -f1); "
                        + "printf \"%s;VSHA=%s\\n\" \"OFFLINE_WORKLOAD_OK\" \"$VSHA\"'",
                "__W0204_ODKR__",
                240_000L);
        String wlLine = extractResultLine(offlineDocker, "OFFLINE_WORKLOAD_OK;");
        require(!wlLine.isEmpty(), "offline docker workload failed: " + offlineDocker);
        String volSha = extractField(wlLine, "VSHA=");
        require(!volSha.isEmpty(), "offline volume sha missing");
        w0204SaveState(target, "volume_sha", volSha);
        out.putString("w0204_volume_sha", volSha);
        evidence.put("offline_workload", "digest-image run+limits+volume ok (offline)");
        evidence.put("volume_sha", volSha);

        clickDocker(ui, "刷新状态");
        awaitDocker(ui, W0204_UI_TIMEOUT_MS, State.ACTIVE, State.READY);
        clickDocker(ui, "停止");
        evidence.put("offline_feature_stop", awaitDocker(ui, 60_000L, State.STOPPED).rendered());

        // The product START must now fail specifically at the network boundary.
        clickDocker(ui, "启动");
        String failedStatus = awaitDocker(ui, 240_000L, State.FAILED).rendered();
        require(failedStatus.contains("container-network-failed"),
                "offline START failed for the wrong reason: " + failedStatus);
        evidence.put("offline_failed_status", failedStatus.replace("\n", "|"));
        shots.add(W0204UiDriver.screenshot(ui.device, shotsDir, "features-offline-failed"));
        w0204StopViaDetailUi(target, ui, store, instanceId, "w0204_offline_ui_stop");
        out.putString("w0105_summary", "w0204_offline_leg_ok");
        w0204PutShots(evidence, "shots", shots);
        w0204WriteEvidence(target, "w0204_offline_leg", evidence);
        } finally {
            w0204BestEffortStopAndReconcile(target, store, instanceId);
        }
    }

    /**
     * W02·04 action 4 (device online again): recover the failed feature to
     * ready through the card, stop the instance from the App, clean the seed
     * cache W02·02-style, boot the same volume without seed, type into the real
     * terminal, re-verify Docker and the Android loopback, then stop and
     * round-trip an archive export/import (SAF adapters) with an independent
     * boot check of the restored copy.
     */
    private void runW0204RecoveryCycle(Context target, Bundle out) throws Exception {
        reportStage("w0204_recovery_init");
        Path filesDir = target.getFilesDir().toPath();
        Path evDir = w0204EvidenceDir(target);
        Path shotsDir = evDir.resolve("shots");
        Path distroInputsDir = filesDir.resolve("distro-inputs");
        org.json.JSONObject evidence = new org.json.JSONObject();
        List<Path> shots = new ArrayList<>();
        UiDeviceRef ui = new UiDeviceRef(this);

        Path storeDir = filesDir.resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        String instanceId = w0204ResolveInstanceId(target, storeDir);
        String expectedVolSha = w0204LoadState(target, "volume_sha");
        require(expectedVolSha != null && !expectedVolSha.isBlank(),
                "volume_sha missing from w0204-state.properties");
        InstanceLifecycle.Instance inst = store.load(instanceId);
        evidence.put("instance_id", instanceId);

        try {
        UmlInstanceLauncher.Session firstSession =
                w0204OpenDetailAndStartUi(target, ui, store, instanceId, "w0204_recovery");

        // profilectl reconciles a failed but installed service on a new boot.
        // Accept that path only for the same instance and the verified offline failure.
        org.json.JSONObject offline = new org.json.JSONObject(new String(Files.readAllBytes(
                w0204EvidenceDir(target).resolve("w0204_offline_leg.json")), StandardCharsets.UTF_8));
        require(instanceId.equals(offline.getString("instance_id"))
                        && expectedVolSha.equals(offline.getString("volume_sha"))
                        && offline.getString("offline_failed_status").contains("container-network-failed"),
                "recovery requires the matching offline Docker failure");
        w0204OpenFeaturesViaDetailUi(target, ui, instanceId, evidence);
        W0204FlutterEvidence retry = awaitDocker(ui, W0204_UI_TIMEOUT_MS,
                State.FAILED, State.ACTIVE, State.STOPPED);
        reportStage("w0204_recovery_feature_retry");
        evidence.put("recovery_initial_status", retry.rendered());
        if (retry.state() == State.FAILED) {
            require(retry.status().contains("container-network-failed"), "unexpected Docker failure");
            clickDocker(ui, "重试安装");
            awaitDocker(ui, 600_000L, State.INSTALLED, State.ACTIVE, State.STOPPED);
        }
        clickDocker(ui, "启动");
        String readyStatus = awaitDocker(ui, 600_000L, State.READY).rendered();
        evidence.put("feature_retry_status", readyStatus.replace("\n", "|"));

        // 2. UI stop of the whole instance from the detail screen.
        w0204StopViaDetailUi(target, ui, store, instanceId, "w0204_recovery_ui_stop");
        require(firstSession.awaitPowerDownOrExit(30_000L)
                        || ExecutionSessionRegistry.get(instanceId) == null,
                "first recovery stop did not settle");
        evidence.put("ui_stop", "STOPPED");
        out.putString("w0204_ui_stop", "CONFIRMED");

        // 3. Seed cache clean (W02·02 style): the assembled volume must boot
        // without the staged seed tarball.
        Path seedTar = distroInputsDir.resolve(DEBIAN_TAR);
        require(Files.isRegularFile(seedTar), "seed tar missing before clean");
        Files.delete(seedTar);
        require(!Files.exists(seedTar), "seed clean failed");
        evidence.put("seed_cleaned", true);

        // 4. UI start of the same volume (ASSEMBLED_REBOOT without seed).
        w0204OpenDetailActivity(target, ui, instanceId);
        W0204UiDriver.click(ui.device, "启动实例", W0204_UI_TIMEOUT_MS);
        reportStage("w0204_recovery_reboot");
        long bootDeadline = SystemClock.elapsedRealtime() + 600_000L;
        ExecutionSession bootSession = null;
        while (SystemClock.elapsedRealtime() < bootDeadline) {
            bootSession = ExecutionSessionRegistry.get(instanceId);
            if (bootSession != null) break;
            SystemClock.sleep(500L);
        }
        require(bootSession instanceof UmlInstanceLauncher.Session,
                "UI reboot did not register UmlInstanceLauncher.Session");
        UmlInstanceLauncher.Session umlSession = (UmlInstanceLauncher.Session) bootSession;
        ExecutionSessionRegistry.LiveSession bootLive =
                ExecutionSessionRegistry.getLiveSession(instanceId);
        require(bootLive != null, "reboot missing LiveSession");
        long t0 = SystemClock.elapsedRealtime();
        awaitPrompt(bootLive, 900_000L);
        long promptMs = SystemClock.elapsedRealtime() - t0;
        awaitSystemdActive(bootLive, 600_000L);
        umlSession.markShellReady();
        ensureBridgeReady(umlSession, inst.bridgeToken());
        out.putLong("w0204_reboot_prompt_ms", promptMs);
        evidence.put("reboot_prompt_ms", promptMs);
        require(umlSession.launchTimeline().credentialsOnlyOutcome()
                        == LaunchTimeline.CredentialsOnlyOutcome.HIT,
                "reboot without seed must HIT credentials cache");
        out.putString("w0204_reboot_cred_outcome", "HIT");
        evidence.put("reboot_cred_outcome", "HIT");

        // 5. Real terminal typing again, then verify Docker and the volume
        // payload survived on the same root disk.
        focusTerminal(ui, bootLive);
        final StringBuilder cap2 = new StringBuilder();
        final CountDownLatch latch2 = new CountDownLatch(1);
        bootLive.setOutputListener(chunk -> {
            if (chunk == null) return;
            synchronized (cap2) {
                cap2.append(chunk);
                if (cap2.indexOf("W0204_REBOOT_ECHO") >= 0) {
                    latch2.countDown();
                }
            }
        });
        try {
            W0204UiDriver.typeText(this, "echo W0204_REBOOT_ECHO");
            ui.device.pressEnter();
            require(latch2.await(20_000L, TimeUnit.MILLISECONDS), "reboot terminal echo failed");
        } finally {
            bootLive.setOutputListener(null);
        }
        evidence.put("reboot_terminal_typed", true);
        String restartCheck = runGuestCmd(
                bootLive,
                "sh -ec '"
                        + "test \"$(cat /proc/1/comm)\" = systemd; "
                        + "test \"$(systemctl is-active docker.service)\" = active; "
                        + "VSHA=$(docker run --rm -v w0204-data:/data " + W0204_ALPINE_DIGEST + " sha256sum /data/persist.txt | cut -d\" \" -f1); "
                        + "printf \"REBOOT_OK;VSHA=%s\\n\" \"$VSHA\"'",
                "__W0204_RB__",
                90_000L);
        String rbLine = extractResultLine(restartCheck, "REBOOT_OK;");
        require(!rbLine.isEmpty(), "reboot check failed: " + restartCheck);
        String rebootVolSha = extractField(rbLine, "VSHA=");
        require(rebootVolSha.equals(expectedVolSha),
                "volume payload changed across reboot: " + rebootVolSha);
        evidence.put("reboot_volume_sha", rebootVolSha);

        // 6. Android explicit loopback again (port rule persisted per instance).
        int hostPort = pickFreeUserPort(instanceId);
        PortForwardingManager fwdMgr =
                PortForwardingManager.forInstance(instanceId, filesDir.resolve("network"));
        clearRules(fwdMgr);
        PortForwardingPresenter presenter = PortForwardingPresenter.forActiveSession(instanceId, fwdMgr);
        // Handler script lives on the guest filesystem and is bind-mounted
        // into the container, so the server runs from the locally pulled
        // digest image without any registry access.
        String handler = runGuestCmd(
                bootLive,
                "rm -rf /tmp/w0204-http.sh && cat >/tmp/w0204-http.sh <<'SH'\n"
                        + "#!/bin/sh\n"
                        + "read _r || true\n"
                        + "printf 'HTTP/1.0 200 OK\\r\\nContent-Length: 12\\r\\n\\r\\nW0204_REBOOT'\n"
                        + "SH\n"
                        + "chmod +x /tmp/w0204-http.sh && test -f /tmp/w0204-http.sh && printf '%s%s\\n' 'HTTP_HANDLER_' 'OK'",
                "__W0204_H__",
                15_000L);
        require(handler.contains("HTTP_HANDLER_OK"), "guest http handler write failed: " + handler);
        String srv = runGuestCmd(
                bootLive,
                "sh -ec '"
                        + "docker rm -f w0204-srv >/dev/null 2>&1 || :; "
                        + "docker run -d --name w0204-srv -p 127.0.0.1:" + GUEST_CONTAINER_HOST_PORT + ":8080 "
                        + "-v /tmp/w0204-http.sh:/tmp/h.sh:ro " + W0204_ALPINE_DIGEST
                        + " nc -ll -p 8080 -e /tmp/h.sh >/dev/null; "
                        + "for i in $(seq 1 15); do docker inspect -f \"{{.State.Running}}\" w0204-srv | grep -q true && break; sleep 1; done; "
                        + "printf \"%s%s\\n\" \"HTTP_SRV_\" \"UP\"'",
                "__W0204_SRV__",
                90_000L);
        require(srv.contains("HTTP_SRV_UP"), "reboot http server failed: " + srv);
        presenter.addRule(Integer.toString(hostPort), Integer.toString(GUEST_CONTAINER_HOST_PORT), Protocol.TCP, "w0204-app");
        String http = readHttpWithRetry(hostPort, 15_000L);
        require(http.contains("HTTP/1.0 200 OK"), "android loopback failed after reboot: " + http);
        evidence.put("reboot_android_http", "200");
        clearRules(fwdMgr);

        // 7. Write an ordinary-user home sentinel, then UI stop before SAF archive round-trip.
        String homeSentinelRes = runGuestCmd(
                bootLive,
                "sh -ec 'printf \"%s\\n\" \"W0204_HOME_SENTINEL\" >/home/" + W0204_USERNAME
                        + "/w0204-home-persist.txt && chown " + W0204_USERNAME + ":" + W0204_USERNAME
                        + " /home/" + W0204_USERNAME + "/w0204-home-persist.txt && chmod 0644 /home/"
                        + W0204_USERNAME + "/w0204-home-persist.txt && printf \"%s%s\\n\" \"HOME_SENTINEL_\" \"WRITTEN\"'",
                "__W0204_HSW__",
                15_000L);
        require(homeSentinelRes.contains("HOME_SENTINEL_WRITTEN"),
                "failed to write home sentinel before export: " + homeSentinelRes);
        w0204StopViaDetailUi(target, ui, store, instanceId, "w0204_recovery_second_ui_stop");
        require(umlSession.awaitPowerDownOrExit(30_000L)
                        || ExecutionSessionRegistry.get(instanceId) == null,
                "reboot stop unconfirmed");
        evidence.put("second_stop_result", "CONFIRMED");

        // 8. SAF adapter archive round trip (disk-streamed) + independent boot of the copy.
        Path rootsDir = filesDir.resolve("w0204-restore");
        deleteTreeBestEffort(rootsDir);
        Files.createDirectories(rootsDir.resolve("roots"));
        Path restoredVolume = rootsDir.resolve("roots").resolve("restored-" + UUID.randomUUID() + ".raw");
        Path archiveZip = rootsDir.resolve("export-" + UUID.randomUUID() + ".zip");
        InstanceLifecycle.Instance restored;
        try {
            try (OutputStream archiveOut = new java.io.BufferedOutputStream(Files.newOutputStream(archiveZip))) {
                controller.exportToArchive(instanceId, archiveOut);
            }
            try (InputStream archiveIn = new java.io.BufferedInputStream(Files.newInputStream(archiveZip))) {
                restored = controller.importFromArchive(archiveIn, restoredVolume, null);
            }
        } finally {
            Files.deleteIfExists(archiveZip);
        }
        InstanceLifecycle.Instance reloadedMain = store.load(instanceId);
        require(restored.executionIdentity().equals(reloadedMain.executionIdentity()),
                "archive round trip altered execution identity");
        require(java.util.Objects.equals(restored.kernelProfile(), reloadedMain.kernelProfile()),
                "archive round trip altered kernelProfile");
        evidence.put("archive_round_trip", "identity_preserved");
        // Diagnostic boot of the restored copy to prove the exported disk runs.
        Path rtDir = Files.createDirectories(rootsDir.resolve("runtime").resolve(restored.id()));
        String rgen = InstanceLaunchGuard.begin(restored.id());
        require(rgen != null, "restore guard busy");
        InstanceLaunchSequence.beforeLaunch(
                controller, restored, InstanceLifecycle.ConcurrencyPolicy.SINGLE_RUNNING_INSTANCE);
        OrchestellaForegroundService.start(
                target, restored.id(), "debian 13 restore", "FULL_SMP_ARM64", BatteryPolicy.BALANCED, rgen);
        ExecutionSession rSession = null;
        try {
            rSession = new UmlInstanceLauncher(target, store).launch(
                    paramsForDebian(restored, distroInputsDir, rtDir));
            require(rSession instanceof UmlInstanceLauncher.Session,
                    "restored copy did not launch under UmlInstanceLauncher");
            UmlInstanceLauncher.Session rUml = (UmlInstanceLauncher.Session) rSession;
            ExecutionSessionRegistry.LiveSession rLive =
                    ExecutionSessionRegistry.getLiveSession(restored.id());
            require(rLive != null, "restore boot missing live");
            awaitPrompt(rLive, 900_000L);
            authenticateBridge(rSession, restored.bridgeToken());
            awaitSystemdActive(rLive, 600_000L);
            rSession.markShellReady();
            String restoreCheck = runGuestCmd(
                    rLive,
                    "sh -ec '"
                            + "test \"$(systemctl is-active docker.service)\" = active; "
                            + "HOME_VAL=$(cat /home/" + W0204_USERNAME + "/w0204-home-persist.txt); "
                            + "HOME_OWN=$(stat -c \"%U:%G\" /home/" + W0204_USERNAME + "/w0204-home-persist.txt); "
                            + "VSHA=$(docker run --rm -v w0204-data:/data " + W0204_ALPINE_DIGEST + " sha256sum /data/persist.txt | cut -d\" \" -f1); "
                            + "printf \"RESTORE_OK;HOME=%s;OWN=%s;VSHA=%s\\n\" \"$HOME_VAL\" \"$HOME_OWN\" \"$VSHA\"'",
                    "__W0204_RSTR__",
                    120_000L);
            String rsLine = extractResultLine(restoreCheck, "RESTORE_OK;");
            require(!rsLine.isEmpty(), "restore check failed: " + restoreCheck);
            require("W0204_HOME_SENTINEL".equals(extractField(rsLine, "HOME=")),
                    "restored /home sentinel mismatch: " + rsLine);
            require((W0204_USERNAME + ":" + W0204_USERNAME).equals(extractField(rsLine, "OWN=")),
                    "restored /home ownership mismatch: " + rsLine);
            require(extractField(rsLine, "VSHA=").equals(expectedVolSha),
                    "restored volume payload mismatch");
            evidence.put("restore_home_preserved", true);
            evidence.put("restore_volume_sha", extractField(rsLine, "VSHA="));
            rLive.sendBytes("systemctl poweroff\n".getBytes(StandardCharsets.UTF_8));
            require(rUml.awaitPowerDownOrExit(90_000L), "restore poweroff timeout");
            RuntimeProcessSupervisor.StopResult rStop =
                    ((RuntimeOwnedSession) rSession).stopRuntime(STOP_GRACE_MS);
            require(rStop == RuntimeProcessSupervisor.StopResult.CONFIRMED
                    || rStop == RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED,
                    "restore stop unconfirmed");
            ExecutionSessionRegistry.unregister(restored.id(), rSession);
            rSession = null;
        } finally {
            cleanupSessionSafely(rSession, store, controller, restored.id(), rgen, target);
        }
        controller.delete(restored.id());
        deleteTreeBestEffort(rootsDir);
        evidence.put("restore_cleanup", true);

        // 9. Final zero-state on the main instance (kept, stopped, clean).
        assertZeroState(instanceId, null);
        evidence.put("main_instance_left_stopped", store.load(instanceId).state().name());
        out.putString("w0105_summary", "w0204_recovery_cycle_ok");
        w0204PutShots(evidence, "shots", shots);
        w0204WriteEvidence(target, "w0204_recovery_cycle", evidence);
        } finally {
            w0204BestEffortStopAndReconcile(target, store, instanceId);
        }
    }

    /** Finds the single wizard-created Debian instance (ordinary user orchdev). */
    private static String w0204FindDebianOrchdevInstance(Path storeDir) throws IOException {
        String found = null;
        for (String id : w0204ListInstanceIds(storeDir)) {
            InstanceLifecycle.Instance inst =
                    new InstanceLifecycle.FileStore(storeDir).load(id);
            if ("debian".equals(inst.distro().id()) && W0204_USERNAME.equals(inst.defaultUser())) {
                if (found != null) {
                    throw new IOException("multiple orchdev debian instances");
                }
                found = id;
            }
        }
        require(found != null, "no wizard-created debian orchdev instance found");
        return found;
    }

    /** Finds the single wizard-created Ubuntu orchdev instance. */
    private static String w0205FindUbuntuOrchdevInstance(Path storeDir) throws IOException {
        String found = null;
        for (String id : w0204ListInstanceIds(storeDir)) {
            InstanceLifecycle.Instance inst = new InstanceLifecycle.FileStore(storeDir).load(id);
            if ("ubuntu".equals(inst.distro().id())
                    && W0204_USERNAME.equals(inst.defaultUser())
                    && inst.executionIdentity().strategy().strategy()
                            == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL) {
                if (found != null) {
                    throw new IOException("multiple orchdev ubuntu instances");
                }
                found = id;
            }
        }
        require(found != null, "no wizard-created ubuntu orchdev instance found");
        return found;
    }

    private static String w0205ResolveInstanceId(Context target, Path storeDir) throws IOException {
        String saved = w0205LoadState(target, "instance_id");
        if (saved != null && !saved.isBlank() && Files.isRegularFile(storeDir.resolve(saved + ".properties"))) {
            return saved.trim();
        }
        return w0205FindUbuntuOrchdevInstance(storeDir);
    }

    /**
     * W02·05 action 1: real-click wizard creation of Ubuntu 24.04 LTS ARM64 full-profile,
     * real UI launch, native systemd PID 1 / Bridge auth / IME terminal echo, loopback HTTP,
     * DNS/TLS, strict signed online APT (installs curl with deps), negative unsigned/wrong-arch
     * APT checks, and UI graceful stop.
     */
    private void runW0205UbuntuWizardCreate(Context target, Bundle out) throws Exception {
        reportStage("w0205_wizard_init");
        Path filesDir = target.getFilesDir().toPath();
        Path evDir = w0205EvidenceDir(target);
        Path shotsDir = evDir.resolve("shots");
        org.json.JSONObject evidence = new org.json.JSONObject();
        w0204LiveEvidence = evidence;
        List<Path> shots = new ArrayList<>();
        UiDeviceRef ui = new UiDeviceRef(this);

        Path stagedUbuntu = filesDir.resolve("distro-inputs").resolve(UBUNTU_UML_TAR);
        require(Files.isRegularFile(stagedUbuntu),
                "w0205 requires staged Ubuntu UML rootfs: " + stagedUbuntu);
        Path storeDir = filesDir.resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        List<String> before = w0204ListInstanceIds(storeDir);
        evidence.put("instances_before", before.size());

        configureUmlWizard(target, ui, "ubuntu", "Ubuntu", evidence, shots, shotsDir);
        long tCreateStart = SystemClock.elapsedRealtime();
        W0204UiDriver.click(ui.device, "确认部署", W0204_UI_TIMEOUT_MS);
        reportStage("w0205_wizard_creating");

        long createDeadline = SystemClock.elapsedRealtime() + 900_000L;
        String createdId = null;
        while (SystemClock.elapsedRealtime() < createDeadline) {
            List<String> now = w0204ListInstanceIds(storeDir);
            List<String> added = new ArrayList<>(now);
            added.removeAll(before);
            require(added.size() <= 1, "Ubuntu wizard created multiple instances");
            if (!added.isEmpty()) {
                createdId = added.get(0);
                break;
            }
            SystemClock.sleep(1_000L);
        }
        long wizardCreateMs = SystemClock.elapsedRealtime() - tCreateStart;
        require(createdId != null, "Ubuntu wizard did not create an instance");
        evidence.put("created_instance_id", createdId);
        evidence.put("seed_verify_and_wizard_create_ms", wizardCreateMs);
        shots.add(W0204UiDriver.screenshot(ui.device, shotsDir, "w0205-wizard-created"));

        InstanceLifecycle.Instance created = store.load(createdId);
        require("ubuntu".equals(created.distro().id()),
                "expected ubuntu distro id, got " + created.distro().id());
        require("24.04".equals(created.distro().version()),
                "expected 24.04 version, got " + created.distro().version());
        require(W0204_USERNAME.equals(created.defaultUser()),
                "expected orchdev user, got " + created.defaultUser());
        require(created.hasSudo(), "expected sudo enabled");
        require(created.executionIdentity().strategy().strategy()
                        == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "expected USER_MODE_KERNEL: " + created.executionIdentity());
        require(created.executionIdentity().volumeFormat().format()
                        == StorageContract.RootVolumeFormat.RAW_SPARSE,
                "expected RAW_SPARSE: " + created.executionIdentity());
        require("full-smp-arm64".equals(created.kernelProfile()),
                "expected full-smp-arm64: " + created.kernelProfile());
        require(created.hardwareConfig().cpuCores() >= UmlLaunchSpec.MIN_SMP_VCPUS,
                "wizard persisted fewer than the SMP minimum vCPUs: " + created.hardwareConfig().cpuCores());

        Path mirrorFile = storeDir.resolve(createdId + ".mirror");
        require(Files.isRegularFile(mirrorFile), "missing persisted .mirror file");
        String mirrorText = new String(Files.readAllBytes(mirrorFile), StandardCharsets.UTF_8);
        require(mirrorText.contains("ports.ubuntu.com")
                        && mirrorText.contains("signed-by=/usr/share/keyrings/ubuntu-archive-keyring.gpg")
                        && !mirrorText.contains("deb.debian.org")
                        && !mirrorText.contains("mirrors.aliyun.com")
                        && !mirrorText.contains("trusted=yes"),
                "unexpected persisted Ubuntu .mirror file: " + mirrorText);
        evidence.put("persisted_mirror_source", mirrorText.trim());
        w0205SaveState(target, "instance_id", createdId);
        out.putString("w0205_created_instance", createdId);

        try {
            w0204OpenDetailActivity(target, ui, createdId);
            UiObject2 launchBtn = W0204UiDriver.requireNode(ui.device,
                    W0204UiDriver.button("启动实例"), W0204_UI_TIMEOUT_MS);
            long tLaunch = SystemClock.elapsedRealtime();
            launchBtn.click();
            reportStage("w0205_ubuntu_first_boot");

            long bootDeadline = SystemClock.elapsedRealtime() + 900_000L;
            ExecutionSession session = null;
            while (SystemClock.elapsedRealtime() < bootDeadline) {
                session = ExecutionSessionRegistry.get(createdId);
                if (session != null) break;
                SystemClock.sleep(500L);
            }
            require(session instanceof UmlInstanceLauncher.Session,
                    "UI launch did not register UmlInstanceLauncher.Session");
            UmlInstanceLauncher.Session umlSession = (UmlInstanceLauncher.Session) session;
            ExecutionSessionRegistry.LiveSession live = ExecutionSessionRegistry.getLiveSession(createdId);
            require(live != null, "UI launch missing LiveSession");
            awaitPrompt(live, 900_000L);
            long firstBootPromptMs = SystemClock.elapsedRealtime() - tLaunch;
            awaitSystemdActive(live, 600_000L);
            umlSession.markShellReady();
            ensureBridgeReady(umlSession, created.bridgeToken());

            LaunchTimeline timeline = umlSession.launchTimeline();
            long assetsMs = timeline.elapsedMs(LaunchTimeline.Stage.ASSETS_VERIFIED);
            long umlStartedMs = timeline.elapsedMs(LaunchTimeline.Stage.UML_STARTED);
            long bridgeReadyMs = timeline.elapsedMs(LaunchTimeline.Stage.BRIDGE_READY);
            long systemdReadyMs = timeline.elapsedMs(LaunchTimeline.Stage.SYSTEMD_READY);
            long bootPhaseMs = umlStartedMs >= 0L ? Math.max(0L, firstBootPromptMs - umlStartedMs) : -1L;
            evidence.put("first_boot_prompt_ms", firstBootPromptMs);
            evidence.put("assets_verified_ms", assetsMs);
            evidence.put("provision_and_uml_start_ms", umlStartedMs);
            evidence.put("uml_boot_to_prompt_ms", bootPhaseMs);
            evidence.put("t0_to_bridge_ready_ms", bridgeReadyMs);
            evidence.put("t0_to_systemd_ready_ms", systemdReadyMs);
            evidence.put("cred_outcome", timeline.credentialsOnlyOutcome().name());
            evidence.put("requested_vcpus", created.hardwareConfig().cpuCores());
            evidence.put("resolved_vcpus", timeline.resolvedVcpuCount());
            evidence.put("host_page_size", android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE));
            out.putLong("w0205_first_boot_prompt_ms", firstBootPromptMs);

            // Guest baseline: PID 1, systemd units, ARM64 ELF, usrmerge, UID/GID, permissions, DEB822 backup, machine-id.
            String baseCheck = runGuestCmd(
                    live,
                    "sh -ec '"
                            + "UNAME_R=$(uname -r); ARCH=$(uname -m); NPROC=$(nproc); PID1=$(cat /proc/1/comm); "
                            + "GPAGE=$(getconf PAGESIZE); SYSRUN=$(systemctl is-system-running || true); "
                            + "MU=$(systemctl is-active multi-user.target); "
                            + "DBUS=$(systemctl is-active dbus.service); "
                            + "AGENT=$(systemctl is-active orchestella-guest-agent.service); "
                            + "FAILED=$(systemctl --failed --no-legend --plain | tr \"\\n\" \";\"); "
                            + "MID=$(cat /etc/machine-id); test -n \"$MID\"; "
                            + "OSID=$(. /etc/os-release && printf \"%s:%s:%s\" \"$ID\" \"$VERSION_ID\" \"$VERSION_CODENAME\"); "
                            + "test -L /bin && test -L /lib && test -L /sbin; "
                            + "test \"$(stat -c %a /var/lib/orchestella/features)\" = 700; "
                            + "test -f /var/lib/orchestella/apt-backup/ubuntu.sources; "
                            + "test ! -e /etc/apt/sources.list.d/ubuntu.sources; "
                            + "UIDG=$(id -u " + W0204_USERNAME + "):$(id -g " + W0204_USERNAME + "); "
                            + "HOWN=$(stat -c %U:%G /home/" + W0204_USERNAME + "); "
                            + "PWD_USER=$(su -s /bin/sh " + W0204_USERNAME + " -c \"cd && pwd && sudo -n id -u\" | tr \"\\n\" \":\"); "
                            + "ELF_INIT=$(od -An -tx1 -N20 /lib/systemd/systemd | tr -d \" \\n\"); "
                            + "printf \"UBU_BASE;UNAME=%s;ARCH=%s;NPROC=%s;PID1=%s;GPAGE=%s;SYSRUN=%s;MU=%s;DBUS=%s;AGENT=%s;OS=%s;UIDG=%s;HOWN=%s;MID=%s;ELF=%s;FAIL=%s;PWDU=%s\\n\" "
                            + "\"$UNAME_R\" \"$ARCH\" \"$NPROC\" \"$PID1\" \"$GPAGE\" \"$SYSRUN\" \"$MU\" \"$DBUS\" \"$AGENT\" \"$OSID\" \"$UIDG\" \"$HOWN\" \"$MID\" \"$ELF_INIT\" \"$FAILED\" \"$PWD_USER\"'",
                    "__W0205_BASE__",
                    45_000L);
            String baseLine = extractResultLine(baseCheck, "UBU_BASE;");
            require(!baseLine.isEmpty(), "Ubuntu guest baseline check failed: " + baseCheck);
            require("aarch64".equals(extractField(baseLine, "ARCH=")), "guest arch != aarch64: " + baseLine);
            require("systemd".equals(extractField(baseLine, "PID1=")), "PID1 != systemd: " + baseLine);
            require("active".equals(extractField(baseLine, "MU=")), "multi-user.target not active: " + baseLine);
            require("active".equals(extractField(baseLine, "DBUS=")), "dbus.service not active: " + baseLine);
            require("active".equals(extractField(baseLine, "AGENT=")), "guest-agent not active: " + baseLine);
            require("ubuntu:24.04:noble".equals(extractField(baseLine, "OS=")), "os-release mismatch: " + baseLine);
            require((W0204_USERNAME + ":" + W0204_USERNAME).equals(extractField(baseLine, "HOWN=")),
                    "home ownership mismatch: " + baseLine);
            require(Integer.parseInt(extractField(baseLine, "NPROC=")) == created.hardwareConfig().cpuCores(),
                    "guest nproc != requested vcpu: " + baseLine);
            String elfHex = extractField(baseLine, "ELF=");
            require(elfHex.startsWith("7f454c46020101") && elfHex.endsWith("b700"),
                    "systemd binary is not ELF64 LE AArch64: " + elfHex);
            String machineIdBeforeReboot = extractField(baseLine, "MID=");
            w0205SaveState(target, "machine_id", machineIdBeforeReboot);
            evidence.put("guest_uname", extractField(baseLine, "UNAME="));
            evidence.put("guest_arch", extractField(baseLine, "ARCH="));
            evidence.put("guest_nproc", Integer.parseInt(extractField(baseLine, "NPROC=")));
            evidence.put("guest_page_size", Integer.parseInt(extractField(baseLine, "GPAGE=")));
            evidence.put("systemd_running_state", extractField(baseLine, "SYSRUN="));
            evidence.put("systemd_failed_units", extractField(baseLine, "FAIL="));
            evidence.put("os_release", extractField(baseLine, "OS="));
            evidence.put("orchdev_uid_gid", extractField(baseLine, "UIDG="));
            evidence.put("machine_id_len", machineIdBeforeReboot.length());

            // Bridge live ping & fail-closed rejection check.
            BridgeClient liveBridge = umlSession.bridgeClient();
            require(liveBridge != null && liveBridge.isReady() && liveBridge.ping().accepted(),
                    "valid bridge client not ready or ping failed");
            BridgeClient rejectCheckClient = new BridgeClient(
                    new ByteArrayInputStream("ORCHESTELLA/ERR auth-failed\n".getBytes(StandardCharsets.UTF_8)),
                    new ByteArrayOutputStream());
            BridgeClient.Result badAuthRes = rejectCheckClient.handshake("0".repeat(64));
            require(!badAuthRes.accepted(), "BridgeClient must reject auth-failed response");
            evidence.put("bridge_auth_verified", true);

            // Real IME typing on ModernTerminalView.
            focusTerminal(ui, live);
            final StringBuilder typedCap = new StringBuilder();
            final CountDownLatch typedLatch = new CountDownLatch(1);
            live.setOutputListener(chunk -> {
                if (chunk == null) return;
                synchronized (typedCap) {
                    typedCap.append(chunk);
                    if (typedCap.indexOf("W0205_UBUNTU_UI_PTY_OK") >= 0) {
                        typedLatch.countDown();
                    }
                }
            });
            try {
                W0204UiDriver.typeText(this, "echo W0205_UBUNTU_UI_PTY_OK");
                ui.device.pressEnter();
                require(typedLatch.await(20_000L, TimeUnit.MILLISECONDS),
                        "Ubuntu UI terminal typed echo failed");
            } finally {
                live.setOutputListener(null);
            }
            evidence.put("terminal_typed_echo", true);
            shots.add(W0204UiDriver.screenshot(ui.device, shotsDir, "w0205-terminal-echo"));

            // Explicit Android loopback HTTP 200 via guest busybox nc + PortForwardingPresenter.
            int hostPort = pickFreeUserPort(createdId);
            PortForwardingManager fwdMgr =
                    PortForwardingManager.forInstance(createdId, filesDir.resolve("network"));
            clearRules(fwdMgr);
            PortForwardingPresenter presenter = PortForwardingPresenter.forActiveSession(createdId, fwdMgr);
            String loopPrep = runGuestCmd(
                    live,
                    "cat >/tmp/w0205-http.sh <<'SH'\n"
                            + "#!/bin/sh\n"
                            + "read _r || true\n"
                            + "printf 'HTTP/1.0 200 OK\\r\\nContent-Length: 12\\r\\n\\r\\nW0205_UBUNTU'\n"
                            + "SH\n"
                            + "chmod +x /tmp/w0205-http.sh && "
                            + "nohup /usr/lib/orchestella/busybox nc -ll -s 127.0.0.1 -p "
                            + GUEST_CONTAINER_HOST_PORT + " -e /tmp/w0205-http.sh >/dev/null 2>&1 & "
                            + "echo LOOP_SRV_OK",
                    "__W0205_LOOP__",
                    20_000L);
            require(loopPrep.contains("LOOP_SRV_OK"), "guest loopback server failed: " + loopPrep);
            presenter.addRule(
                    Integer.toString(hostPort),
                    Integer.toString(GUEST_CONTAINER_HOST_PORT),
                    Protocol.TCP,
                    "w0205-loop");
            String loopHttp = readHttpWithRetry(hostPort, 15_000L);
            require(loopHttp.contains("HTTP/1.0 200 OK") && loopHttp.contains("W0205_UBUNTU"),
                    "explicit Android loopback failed: " + loopHttp);
            evidence.put("explicit_loopback_http", "200");
            clearRules(fwdMgr);

            // Signed official Ubuntu APT refresh + install curl (multi-dependency) + DNS/TLS test.
            reportStage("w0205_signed_apt_install");
            String aptRes = runGuestCmd(
                    live,
                    "sh -ec '"
                            + "if command -v curl >/dev/null 2>&1; then echo PREINSTALLED_CURL; exit 1; fi; "
                            + "su -s /bin/sh " + W0204_USERNAME + " -c \""
                            + "sudo apt-get update "
                            + "-o Acquire::AllowInsecureRepositories=false "
                            + "-o Acquire::AllowDowngradeToInsecureRepositories=false "
                            + "-o APT::Update::Error-Mode=any && "
                            + "sudo DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "
                            + "-o APT::Get::AllowUnauthenticated=false "
                            + "-o Acquire::AllowInsecureRepositories=false "
                            + "-o Acquire::AllowDowngradeToInsecureRepositories=false "
                            + W0205_APT_TEST_PACKAGE + "\" </dev/null; "
                            + "CVER=$(dpkg-query -W -f=\\${Version} " + W0205_APT_TEST_PACKAGE + "); "
                            + "CARCH=$(dpkg-query -W -f=\\${Architecture} " + W0205_APT_TEST_PACKAGE + "); "
                            + "LCVER=$(dpkg-query -W -f=\\${Version} libcurl4t64); "
                            + "CAND_SRC=$(apt-cache policy " + W0205_APT_TEST_PACKAGE + " | grep -E \"ports\\.ubuntu\\.com|ubuntu-ports\" | head -n 1 | xargs); "
                            + "test -n \"$CAND_SRC\"; "
                            + "curl --version | head -n 1 >/tmp/w0205-curl.ver; "
                            + "curl -fsSI https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/SHA256SUMS | head -n 1 >/tmp/w0205-tls.hdr; "
                            + "printf \"APT_OK;CVER=%s;CARCH=%s;LCVER=%s;SRC=%s;TLS=%s\\n\" "
                            + "\"$CVER\" \"$CARCH\" \"$LCVER\" \"$CAND_SRC\" \"$(tr -d \\\"\\r\\n\\\" </tmp/w0205-tls.hdr)\"' </dev/null",
                    "__W0205_APT__",
                    600_000L);
            String aptLine = extractResultLine(aptRes, "APT_OK;");
            require(!aptLine.isEmpty(), "Ubuntu signed APT install failed: " + aptRes);
            String curlVer = extractField(aptLine, "CVER=");
            String curlArch = extractField(aptLine, "CARCH=");
            String libcurlVer = extractField(aptLine, "LCVER=");
            String aptSrc = extractField(aptLine, "SRC=");
            String tlsHdr = extractField(aptLine, "TLS=");
            require("arm64".equals(curlArch), "curl architecture != arm64: " + aptLine);
            require(aptSrc.contains("ubuntu-ports"), "APT origin not Ubuntu official ports repo: " + aptSrc);
            require(tlsHdr.contains("200"), "HTTPS TLS check did not return 200: " + tlsHdr);
            w0205SaveState(target, "curl_version", curlVer);
            evidence.put("apt_installed_package", W0205_APT_TEST_PACKAGE);
            evidence.put("apt_installed_version", curlVer);
            evidence.put("apt_installed_arch", curlArch);
            evidence.put("apt_dep_libcurl4t64_version", libcurlVer);
            evidence.put("apt_origin", aptSrc);
            evidence.put("dns_and_tls_check", tlsHdr);

            // Negative APT sandbox checks: unsigned repo & wrong arch rejected without touching /etc/apt.
            String negAptRes = runGuestCmd(
                    live,
                    "sh -ec '"
                            + "mkdir -p /tmp/w0205-apt-neg/lists/partial; "
                            + "printf \"deb http://127.0.0.1:1/unsigned noble main\\n\" >/tmp/w0205-apt-neg/unsigned.list; "
                            + "printf \"Package: fake\\nVersion: 1.0\\nArchitecture: amd64\\n\" >/tmp/w0205-apt-neg/Release; "
                            + "U_RC=0; apt-get update "
                            + "-o Dir::Etc::sourcelist=/tmp/w0205-apt-neg/unsigned.list "
                            + "-o Dir::Etc::sourceparts=- "
                            + "-o Dir::State::lists=/tmp/w0205-apt-neg/lists "
                            + "-o Acquire::AllowInsecureRepositories=false "
                            + "-o APT::Update::Error-Mode=any >/tmp/w0205-apt-neg/u.log 2>&1 || U_RC=$?; "
                            + "A_RC=0; apt-get install -y --simulate "
                            + "-o APT::Architecture=amd64 "
                            + "-o APT::Architectures=amd64 "
                            + "-o APT::Get::AllowUnauthenticated=false "
                            + "curl:amd64 >/tmp/w0205-apt-neg/a.log 2>&1 || A_RC=$?; "
                            + "rm -rf /tmp/w0205-apt-neg; "
                            + "test \"$U_RC\" -ne 0 && test \"$A_RC\" -ne 0; "
                            + "printf \"NEG_APT_OK;U_RC=%s;A_RC=%s\\n\" \"$U_RC\" \"$A_RC\"' </dev/null",
                    "__W0205_NEGAPT__",
                    45_000L);
            String negLine = extractResultLine(negAptRes, "NEG_APT_OK;");
            require(!negLine.isEmpty(), "negative APT rejection check failed: " + negAptRes);
            evidence.put("unsigned_apt_rejected_rc", extractField(negLine, "U_RC="));
            evidence.put("wrong_arch_apt_rejected_rc", extractField(negLine, "A_RC="));

            // Write persistent ordinary-user home file before UI graceful stop.
            String persistPayload = "W0205_UBUNTU_PERSIST_OK_" + curlVer;
            String expectedPersistSha = sha256Bytes((persistPayload + "\n").getBytes(StandardCharsets.UTF_8));
            String writePersist = runGuestCmd(
                    live,
                    "sh -ec 'printf \"%s\\n\" \"" + persistPayload + "\" >/home/" + W0204_USERNAME
                            + "/w0205-persist.txt && chown " + W0204_USERNAME + ":" + W0204_USERNAME
                            + " /home/" + W0204_USERNAME + "/w0205-persist.txt && chmod 0644 /home/"
                            + W0204_USERNAME + "/w0205-persist.txt && echo PERSIST_WRITTEN'",
                    "__W0205_PW__",
                    15_000L);
            require(writePersist.contains("PERSIST_WRITTEN"), "failed writing Ubuntu persist file");
            w0205SaveState(target, "persist_sha", expectedPersistSha);

            // Open detail UI, verify honest capability projection (no unverified container/desktop button enabled), then stop.
            w0204OpenDetailActivity(target, ui, createdId);
            W0204UiDriver.requireNode(ui.device, W0204UiDriver.button("续接原生终端"), W0204_UI_TIMEOUT_MS);
            require(W0204UiDriver.await(ui.device, W0204UiDriver.button("桌面"), 500L) == null,
                    "Ubuntu UML detail exposed an unverified desktop");
            featureEntry(ui).click();
            requireUmlFeatureBoundary(ui);
            W0204FlutterEvidence unsupported = awaitDocker(ui, W0204_UI_TIMEOUT_MS, State.UNSUPPORTED);
            require(W0204UiDriver.await(ui.device, By.clickable(true).enabled(true)
                    .hasAncestor(By.res(W0204_DOCKER_PANEL)), 500L) == null,
                    "unsupported Ubuntu UML Docker panel exposed actions");
            evidence.put("docker_projection", unsupported.status());
            evidence.put("honest_feature_projection_disabled", true);
            shots.add(W0204UiDriver.screenshot(ui.device, shotsDir, "w0205-instance-detail"));

            w0204StopViaDetailUi(target, ui, store, createdId, "w0205_wizard_ui_stop");
            evidence.put("stop_result", "CONFIRMED");
            out.putString("w0205_stop_result", "CONFIRMED");
            w0204PutShots(evidence, "shots", shots);
            w0205WriteEvidence(target, "w0205_ubuntu_wizard_create", evidence);
            out.putString("w0105_summary", "w0205_ubuntu_wizard_create_ui_ok");
        } finally {
            w0204BestEffortStopAndReconcile(target, store, createdId);
        }
    }

    private static final String W0207_PROBE_DIR = "/var/tmp/orchestella-w0207";
    /** Rendered distro card title from the UI3-03 brand table (manifest name is longer). */
    private static final String W0207_DISTRO_CARD = "Arch Linux";
    private static final List<String> W0207_STATE_FIELDS = List.of(
            "RUN_TOKEN", "MACHINE_ID_SHA256", "GUEST_KERNEL", "SYSTEMD_VERSION", "INSTANCE_UID", "SUDO_PRESENT",
            "DOWNLOAD_USER", "SIGNATURE_POLICY", "PACKAGE_VERSION", "PACMAN_VERSION", "PERSIST_SHA256",
            "TREE_SHA256", "PACKAGE_SET_SHA256", "PLAN_SHA256", "SIGNED_PLAN_COUNT", "SYNC_CORE_DB_SHA256",
            "SYNC_DB_SHA256", "PACKAGE_SIGNATURE_VERIFIED", "PENDING_UPGRADES", "SYSTEM_CONFIG_UNCHANGED",
            "MIRRORLIST_SHA256", "MIRRORLIST_REFRESH");

    private static final String W0208_PROBE_DIR = "/var/tmp/orchestella-w0208";
    private static final String W0208_EVIDENCE_DIR = "w0208-evidence";
    private static final String W0208_GUEST_SCRIPT = "rpm-guest.sh";
    private static final String W0208_QA_PACKAGE = "io.github.nyzeep.orchestella.qa.w0208";
    private static final List<String> W0208_STATE_FIELDS = List.of(
            "MACHINE_ID_SHA256", "SYSTEMD_VERSION", "RPMDB_SHA256", "RPM_COUNT",
            "TREE_VERSION", "CROND_ACTIVE", "CROND_ENABLED", "PERSIST_SHA256");

    private static final long W0204_FIRST_BOOT_DEADLINE_MS = 1_800_000L;

    /** Visible hardware-step texts, kept so a flavor mismatch explains itself. */
    private static volatile java.util.List<String> lastWizardHardwareTexts = java.util.List.of();

    private static final String W0209_PROBE_DIR = "/var/tmp/orchestella-w0209";
    private static final String W0209_EVIDENCE_DIR = "w0209-evidence";
    private static final String W0209_GUEST_SCRIPT = "fedora-guest.sh";
    private static final String W0209_QA_PACKAGE = "io.github.nyzeep.orchestella.qa.w0209";
    /**
     * Fedora state fields that must survive the seedless restart and the SAF round trip unchanged.
     * BOOT_ID has to change across a restart (proved by BOOT_ID_SHA256), and UPTIME_SECONDS /
     * DISK_AVAIL_MB drift every boot, so they sit outside the equality set exactly like
     * {@link #W0208_STATE_FIELDS} leaves out the volatile W02·08 observations.
     */
    private static final List<String> W0209_STATE_FIELDS = List.of(
            "MACHINE_ID_SHA256", "RPMDB_SHA256", "RPM_COUNT", "TREE_NEVRA", "TREE_QF_SHA256",
            "TREE_HEADER_SHA256", "TREE_VERIFY_CLEAN", "DNF_CACHE_BYTES", "DNF_CACHE_ENTRIES",
            "AGENT_ACTIVE", "AGENT_ENABLED");

    private static final String W0210_PROBE_DIR = "/var/tmp/orchestella-w0210";
    private static final String W0210_EVIDENCE_DIR = "w0210-evidence";
    private static final String W0210_GUEST_SCRIPT = "opensuse-guest.sh";
    private static final String W0210_QA_PACKAGE = "io.github.nyzeep.orchestella.qa.w0210";
    private static final String W0211_QA_PACKAGE = "io.github.nyzeep.orchestella.qa.w0211";
    private static final List<String> W0210_STATE_FIELDS = List.of(
            "MACHINE_ID_SHA256", "RPMDB_SHA256", "PKG_NAME", "PKG_NEVRA",
            "PKG_QF_SHA256", "PKG_HEADER_SHA256", "PKG_EXEC_OK", "PKG_VERIFY_CLEAN",
            "USER_DATA_SHA256", "FSTAB_VALID_FOR_EXT4");

    /** Rendered distro card title from the UI3-03 brand table (manifest name is longer). */
    private static String w0208DisplayName(String distroId) {
        return switch (distroId) {
            case "almalinux" -> "AlmaLinux";
            case "rocky" -> "Rocky Linux";
            case "fedora" -> "Fedora";
            case "opensuse" -> "openSUSE";
            default -> throw new IllegalArgumentException("unsupported W02.08/W02.09/W02.10 distro: " + distroId);
        };
    }

    /** One guest-script step: its name, success marker, budget and any extra assertions. */
    private static final class GuestStep {
        final String name;
        final String marker;
        final long timeoutMs;
        final boolean recordsStage;
        final String stageName;
        /** Evidence key for the measured step duration, or {@code null} to skip timing. */
        final String timingKey;
        final GuestStepVerifier verifier;

        GuestStep(
                String name,
                String marker,
                long timeoutMs,
                boolean recordsStage,
                String stageName,
                String timingKey,
                GuestStepVerifier verifier) {
            this.name = name;
            this.marker = marker;
            this.timeoutMs = timeoutMs;
            this.recordsStage = recordsStage;
            this.stageName = stageName;
            this.timingKey = timingKey;
            this.verifier = verifier;
        }
    }

    @FunctionalInterface
    private interface GuestStepVerifier {
        void verify(org.json.JSONObject fields, RpmStepContext context) throws Exception;
    }

    /** Per-run facts a step verifier needs but that only exist once the instance has booted. */
    private static final class RpmStepContext {
        final String distroId;
        final String expectedOsId;
        final String version;
        final String display;
        final int resolvedVcpus;

        RpmStepContext(String distroId, String expectedOsId, String version, String display, int resolvedVcpus) {
            this.distroId = distroId;
            this.expectedOsId = expectedOsId;
            this.version = version;
            this.display = display;
            this.resolvedVcpus = resolvedVcpus;
        }
    }

    /**
     * Everything that differs between the RPM-9.9, Fedora 45, and openSUSE Leap 16.1 full-profile
     * lifecycles. {@link #runRpmLifecycle(Context, Bundle, RpmLifecycleProfile, String)} is one
     * orchestrator over this descriptor, so all three waves share the wizard, boot, Bridge/PTY,
     * signed-package, SELinux, seed-eviction, restart and SAF machinery without a forked copy.
     */
    private record RpmLifecycleProfile(
            String actionName,
            String qaPackage,
            String evidenceDir,
            String inputsDir,
            String guestScriptName,
            String probeDir,
            String markerPrefix,
            String tag,
            String label,
            String stagePrefix,
            String displayName,
            /** Rendered card title on the Distros tab (matches {@code Oe3DistroIcons.displayName}). */
            String distroCard,
            /** Expected {@code ID=} value from the guest's {@code /etc/os-release}. */
            String expectedOsId,
            List<GuestStep> preStopSteps,
            String comparisonStep,
            List<String> stateFields,
            /** Evidence key for the pre-stop comparison state, or {@code null} to omit it. */
            String preStopStateKey,
            /** Evidence key for the post-restart state block. */
            String rebootStateKey,
            String successSummary,
            /** Fedora/openSUSE emit() keeps ?&=; W02·08's strips them, so only W02·09/W02·10 opt in. */
            boolean acceptsUrlValues,
            boolean capturesScreenshots,
            String safLabel,
            /** Optional verifier applied to post-restart and SAF-restored state snapshots. */
            GuestStepVerifier postRestartStateVerifier,
            /** Whether BOOT_ID_SHA256 must change across pre-stop -> reboot -> SAF restore. */
            boolean requiresFreshBootId) {
    }

    /** W02·08 keeps its exact strings, evidence naming and stage names; only almalinux/rocky pass. */
    private static RpmLifecycleProfile w0208Profile(String distroId) {
        if (!"almalinux".equals(distroId) && !"rocky".equals(distroId)) {
            throw new IllegalArgumentException("unsupported W02.08 distro: " + distroId);
        }
        String display = w0208DisplayName(distroId);
        return new RpmLifecycleProfile(
                "w0208_rpm_lifecycle", W0208_QA_PACKAGE, W0208_EVIDENCE_DIR, "w0208-inputs",
                W0208_GUEST_SCRIPT, W0208_PROBE_DIR, "ORC_W0208_", "W0208", "W02.08", "w0208_",
                display, display, distroId,
                List.of(
                        new GuestStep("baseline", "ORC_W0208_BASELINE_OK", 120_000L, true,
                                "w0208_baseline", null, W0105FullValidationProbe::verifyW0208Baseline),
                        new GuestStep("selinux", "ORC_W0208_SELINUX_OK", 120_000L, true,
                                "w0208_selinux", null, W0105FullValidationProbe::verifySelinuxReported),
                        new GuestStep("packages", "ORC_W0208_PACKAGES_OK", 1_800_000L, true,
                                "w0208_dnf_install", null, W0105FullValidationProbe::verifyW0208Packages)),
                "packages", W0208_STATE_FIELDS, null, "seedless_reboot",
                "w0208_rpm_lifecycle_ok", false, false, "w0208", null, false);
    }

    /**
     * W02·09 Fedora 45. The DNF5 step keeps W02·08's 30-minute headroom: the guest script runs a
     * cold makecache + download + install + verify + clean against real Fedora mirrors, which needs
     * well over the 900 s floor it documents, and the 157 MB seed makes first boot slow too. The
     * pre-stop state is the restart/SAF baseline; it is evidence but not a stage, because the runner
     * pins ACTION_NAMES to exactly (baseline, dnf5, selinux, state, state) = restart + SAF.
     */
    private static final RpmLifecycleProfile W0209_FEDORA = new RpmLifecycleProfile(
            "w0209_fedora_lifecycle", W0209_QA_PACKAGE, W0209_EVIDENCE_DIR, "w0209-inputs",
            W0209_GUEST_SCRIPT, W0209_PROBE_DIR, "ORC_W0209_", "W0209", "W02.09", "w0209_",
            "Fedora", "Fedora", "fedora",
            List.of(
                    new GuestStep("baseline", "ORC_W0209_BASELINE_OK", 180_000L, true,
                            "w0209_baseline", null, W0105FullValidationProbe::verifyW0209Baseline),
                    new GuestStep("dnf5", "ORC_W0209_DNF5_OK", 1_800_000L, true,
                            "w0209_dnf5", "dnf5_step_ms", W0105FullValidationProbe::verifyW0209Dnf5),
                    new GuestStep("selinux", "ORC_W0209_SELINUX_OK", 120_000L, true,
                            "w0209_selinux", null, W0105FullValidationProbe::verifyW0209Selinux),
                    new GuestStep("state", "ORC_W0209_STATE_OK", 180_000L, false,
                            "w0209_state_before_stop", null, W0105FullValidationProbe::verifyW0209State)),
            "state", W0209_STATE_FIELDS, "state_before_stop", "state_after_restart",
            "w0209_fedora_lifecycle_ok", true, true, "w0209",
            W0105FullValidationProbe::verifyW0209State, true);

    /**
     * W02·10 openSUSE Leap 16.1. Shares the full-profile RPM lifecycle orchestrator with W02·09:
     * the Distros card title is {@code "openSUSE"} (UI3-03 brand table) while {@code /etc/os-release}
     * reports {@code ID="opensuse-leap"}, and the runner pins ACTION_NAMES to exactly
     * {@code (baseline, zypper, selinux, state, state)} (pre-stop state is evidence, not a stage).
     */
    private static final RpmLifecycleProfile W0210_OPENSUSE = new RpmLifecycleProfile(
            "w0210_opensuse_lifecycle", W0210_QA_PACKAGE, W0210_EVIDENCE_DIR, "w0210-inputs",
            W0210_GUEST_SCRIPT, W0210_PROBE_DIR, "ORC_W0210_", "W0210", "W02.10", "w0210_",
            "openSUSE Leap", "openSUSE", "opensuse-leap",
            List.of(
                    new GuestStep("baseline", "ORC_W0210_BASELINE_OK", 180_000L, true,
                            "w0210_baseline", null, W0105FullValidationProbe::verifyW0210Baseline),
                    new GuestStep("zypper", "ORC_W0210_ZYPPER_OK", 1_800_000L, true,
                            "w0210_zypper", "zypper_step_ms", W0105FullValidationProbe::verifyW0210Zypper),
                    new GuestStep("selinux", "ORC_W0210_SELINUX_OK", 120_000L, true,
                            "w0210_selinux", null, W0105FullValidationProbe::verifyW0209Selinux),
                    new GuestStep("state", "ORC_W0210_STATE_OK", 180_000L, false,
                            "w0210_state_before_stop", null, W0105FullValidationProbe::verifyW0210State)),
            "state", W0210_STATE_FIELDS, "state_before_stop", "state_after_restart",
            "w0210_opensuse_lifecycle_ok", true, true, "w0210",
            W0105FullValidationProbe::verifyW0210State, true);

    private static void verifyW0208Baseline(org.json.JSONObject fields, RpmStepContext ctx)
            throws Exception {
        verifySharedBaseline(fields, ctx);
        require("1".equals(fields.getString("DNF_CONF_GPGCHECK")), "DNF gpgcheck is not enforced");
    }

    private static void verifyW0209Baseline(org.json.JSONObject fields, RpmStepContext ctx)
            throws Exception {
        verifySharedBaseline(fields, ctx);
        require("/usr/lib/systemd/systemd".equals(fields.getString("INIT_TARGET")),
                "Fedora /sbin/init does not resolve to the native systemd");
        require("1".equals(fields.getString("NATIVE_INIT")),
                "Fedora PID 1 is not the native systemd executable");
        require("running".equals(fields.getString("SYSTEM_STATE")),
                "Fedora systemd did not settle to running");
        require("enabled".equals(fields.getString("AGENT_ENABLED")), "guest agent is not enabled");
        require("ext4".equals(fields.getString("ROOT_FSTYPE")), "Fedora root is not ext4");
        require("1".equals(fields.getString("ROOT_UID0_COUNT")),
                "Fedora rootfs has extra uid-0 accounts");
        require("0".equals(fields.getString("UID_GID_ANOMALY_COUNT")),
                "Fedora rootfs carries uid/gid orphans");
    }

    private static void verifyW0210Baseline(org.json.JSONObject fields, RpmStepContext ctx)
            throws Exception {
        verifySharedBaseline(fields, ctx);
        require("/usr/lib/systemd/systemd".equals(fields.getString("INIT_TARGET")),
                "openSUSE Leap /sbin/init does not resolve to the native systemd");
        require("1".equals(fields.getString("NATIVE_INIT")),
                "openSUSE Leap PID 1 is not the native systemd executable");
        require(Set.of("running", "degraded").contains(fields.getString("SYSTEM_STATE")),
                "openSUSE Leap systemd did not settle: " + fields.optString("SYSTEM_STATE"));
        require("enabled".equals(fields.getString("AGENT_ENABLED")), "guest agent is not enabled");
        require("ext4".equals(fields.getString("ROOT_FSTYPE")), "openSUSE Leap root is not ext4");
        require("1".equals(fields.getString("FSTAB_VALID_FOR_EXT4")),
                "openSUSE Leap /etc/fstab is not valid for ext4");
        require("1".equals(fields.getString("CORE_ELF_OK")),
                "openSUSE Leap core ELF/glibc/rpm/zypper probe failed");
        require("1".equals(fields.getString("ROOT_UID0_COUNT")),
                "openSUSE Leap rootfs has extra uid-0 accounts");
        require("0".equals(fields.getString("UID_GID_ANOMALY_COUNT")),
                "openSUSE Leap rootfs carries uid/gid orphans");
    }

    /** Assertions that hold for the W02·08 RPM-9.9, W02·09 Fedora, and W02·10 openSUSE baseline steps. */
    private static void verifySharedBaseline(org.json.JSONObject fields, RpmStepContext ctx)
            throws Exception {
        require(ctx.expectedOsId.equals(fields.getString("OS_ID")), "guest is not " + ctx.display);
        require(ctx.version.equals(fields.getString("VERSION_ID")),
                "guest version is not " + ctx.version);
        require("systemd".equals(fields.getString("PID1_COMM")), "guest PID 1 is not systemd");
        require("/usr/lib/systemd/systemd".equals(fields.getString("PID1_EXE")),
                "guest PID 1 does not use the native systemd executable");
        require(fields.getInt("GUEST_NPROC") == ctx.resolvedVcpus, "guest vCPU count mismatch");
        require(fields.getInt("GUEST_PAGE_SIZE") == 16384, "full-smp-arm64 guest page size mismatch");
        require(fields.getLong("GUEST_MEMTOTAL_KIB") > 0, "guest memory observation missing");
        require("active".equals(fields.getString("MULTI_USER_ACTIVE")), "multi-user.target inactive");
        require("active".equals(fields.getString("AGENT_ACTIVE")), "guest agent inactive");
        require("1".equals(fields.getString("ROOT_SHELL_LOCKED")), "guest root shell is not locked");
        require(W0204_USERNAME.equals(fields.getString("INSTANCE_USER")), "instance user missing");
        require(Integer.parseInt(fields.getString("INSTANCE_USER_UID")) >= 1000,
                "unexpected UID for the instance account");
    }

    private static void verifySelinuxReported(org.json.JSONObject fields, RpmStepContext ctx) {
        require(fields.has("GETENFORCE") && fields.has("LSM_LIST"),
                "SELinux probe produced no verdict");
    }

    private static void verifyW0209Selinux(org.json.JSONObject fields, RpmStepContext ctx)
            throws Exception {
        verifySelinuxReported(fields, ctx);
        String policyPkg = fields.getString("POLICY_PKG");
        require(!policyPkg.toLowerCase(Locale.ROOT).contains("notinstalled"),
                "POLICY_PKG contains rpm not-installed output: " + policyPkg);
        String expectedPresent = "absent".equals(policyPkg) ? "0" : "1";
        require(expectedPresent.equals(fields.getString("SELINUX_POLICY_PRESENT")),
                "SELINUX_POLICY_PRESENT=" + fields.optString("SELINUX_POLICY_PRESENT")
                        + " does not match POLICY_PKG=" + policyPkg);
    }

    private static void verifyW0208Packages(org.json.JSONObject fields, RpmStepContext ctx)
            throws Exception {
        require("1".equals(fields.getString("PKG_CHECKSIG_OK")),
                "dnf download was not signature-verified");
        require("1".equals(fields.getString("TREE_RUNS_OK")),
                "the installed leaf package does not run: " + fields.optString("PKG_LEAF"));
        require("1".equals(fields.getString("RPM_VERIFY_CLEAN")),
                "rpm -V reported drift for " + fields.optString("PKG_LEAF"));
        require("active".equals(fields.getString("CROND_ACTIVE")), "crond is not active");
        require("enabled".equals(fields.getString("CROND_ENABLED")), "crond is not enabled");
        require(Integer.parseInt(fields.getString("CROND_PID")) > 0, "crond has no main PID");
        require("0".equals(fields.getString("DNF_CACHE_ENTRIES")), "dnf cache was not cleaned");
        require(fields.getString("PERSIST_SHA256").matches("[0-9a-f]{64}"),
                "persisted marker digest missing");
    }

    private static void verifyW0209Dnf5(org.json.JSONObject fields, RpmStepContext ctx)
            throws Exception {
        String resolved = fields.getString("DNF5_RESOLVED");
        require(resolved.startsWith("/") && resolved.endsWith("/dnf5"),
                "the guest `dnf` does not resolve to a dnf5 binary: " + resolved);
        String dnf5Version = fields.getString("DNF5_VERSION");
        require(dnf5Version.matches("[0-9]+(\\.[0-9A-Za-z.]+)*"),
                "DNF5_VERSION is not a version string: " + dnf5Version);
        String treeRepo = fields.getString("TREE_REPO");
        require(Set.of("fedora", "fedora-cisco-openh264", "updates").contains(treeRepo),
                "TREE_REPO is not a recognized Fedora repository id: " + treeRepo);
        require("1".equals(fields.getString("RPMKEYS_OK")),
                "downloaded RPMs were not signature-verified");
        require(fields.getInt("DOWNLOAD_RPM_COUNT") > 0, "dnf downloaded no RPM");
        require("1".equals(fields.getString("RPM_TRANSACTION_VERIFIED")),
                "the installed NEVRA does not match the resolved candidate");
        require("1".equals(fields.getString("TREE_RUNS_OK")), "installed tree does not run");
        require("1".equals(fields.getString("RPM_VERIFY_CLEAN")), "rpm -V tree reported drift");
        require("0".equals(fields.getString("DNF_CACHE_ENTRIES")), "dnf cache was not cleaned");
        require(fields.getString("RPMDB_SHA256").matches("[0-9a-f]{64}"),
                "rpm database digest missing after the transaction");
    }

    private static void verifyW0209State(org.json.JSONObject fields, RpmStepContext ctx)
            throws Exception {
        for (String field : List.of(
                "MACHINE_ID_SHA256", "RPMDB_SHA256", "TREE_QF_SHA256", "TREE_HEADER_SHA256")) {
            require(fields.getString(field).matches("[0-9a-f]{64}"),
                    "state block lacks the " + field + " digest");
        }
        // The transaction leaf is chosen at run time (Fedora already ships `tree`), so the
        // shape is asserted instead of one hardcoded package name.
        String stateNevra = fields.optString("TREE_NEVRA");
        require(stateNevra.matches("[a-z0-9][a-z0-9._+-]*-[0-9]+:[^ ]+\\.aarch64"),
                "state block lacks a well-formed installed package NEVRA: " + stateNevra);
        String bootId = fields.getString("BOOT_ID");
        require(!bootId.isBlank()
                        && sha256Bytes(bootId.getBytes(StandardCharsets.UTF_8))
                                .equals(fields.getString("BOOT_ID_SHA256")),
                "BOOT_ID does not hash to its recorded digest");
        require("1".equals(fields.getString("TREE_VERIFY_CLEAN")), "rpm database reports drift");
        require("active".equals(fields.getString("AGENT_ACTIVE")), "guest agent is inactive");
        require(fields.getString("DNF_CACHE_BYTES").matches("[0-9]{1,15}"),
                "state block lacks the dnf cache byte count");
        require(Integer.parseInt(fields.getString("DISK_AVAIL_MB")) > 0,
                "state block lacks free space evidence");
        require(!fields.getString("UPTIME_SECONDS").isBlank(), "state block lacks uptime evidence");
    }

    private static void verifyW0210Zypper(org.json.JSONObject fields, RpmStepContext ctx)
            throws Exception {
        String resolved = fields.getString("ZYPPER_RESOLVED");
        require(resolved.startsWith("/") && resolved.endsWith("/zypper"),
                "the guest `zypper` does not resolve to a zypper binary: " + resolved);
        String zypperVersion = fields.getString("ZYPPER_VERSION");
        require(zypperVersion.matches("[0-9]+(\\.[0-9A-Za-z.]+)*"),
                "ZYPPER_VERSION is not a version string: " + zypperVersion);
        String zypperNevra = fields.getString("ZYPPER_RPM_NEVRA");
        require(zypperNevra.matches("zypper-[0-9]+:[^ ]+\\.aarch64"),
                "ZYPPER_RPM_NEVRA is malformed: " + zypperNevra);
        require("1".equals(fields.getString("ZYPP_GPGCHECK_EFFECTIVE")),
                "zypp global gpgcheck is not enabled");
        require("1".equals(fields.getString("ALL_ENABLED_GPGCHECK")),
                "enabled openSUSE repository disables gpgcheck");
        require("ok".equals(fields.getString("REPO_URL_CHECK")),
                "openSUSE repository URL validation failed");
        require("1".equals(fields.getString("RPMKEYS_OK")),
                "downloaded RPMs were not signature-verified");
        require(fields.getInt("DOWNLOAD_RPM_COUNT") > 0, "zypper downloaded no RPM");
        String pkgName = fields.getString("PKG_NAME");
        String pkgNevra = fields.getString("PKG_NEVRA");
        require(!pkgName.isBlank()
                        && pkgNevra.matches("[a-z0-9][a-z0-9._+-]*-[0-9]+:[^ ]+\\.(?:aarch64|noarch)")
                        && pkgNevra.startsWith(pkgName + "-"),
                "installed openSUSE leaf package NEVRA is malformed: " + pkgNevra);
        require("1".equals(fields.getString("PKG_EXEC_OK")),
                "installed openSUSE leaf package does not run: " + pkgName);
        require("1".equals(fields.getString("PKG_VERIFY_CLEAN")),
                "rpm -V reported drift for " + pkgName);
        require("0".equals(fields.getString("ZYPPER_CACHE_RPM_COUNT")),
                "zypper cache was not cleaned");
        require(fields.getString("RPMDB_SHA256").matches("[0-9a-f]{64}"),
                "rpm database digest missing after the zypper transaction");
        require(fields.getString("USER_DATA_SHA256").matches("[0-9a-f]{64}"),
                "user persistence marker digest missing after the zypper transaction");
    }

    private static void verifyW0210State(org.json.JSONObject fields, RpmStepContext ctx)
            throws Exception {
        for (String field : List.of(
                "MACHINE_ID_SHA256", "RPMDB_SHA256", "PKG_QF_SHA256",
                "PKG_HEADER_SHA256", "USER_DATA_SHA256")) {
            require(fields.getString(field).matches("[0-9a-f]{64}"),
                    "state block lacks the " + field + " digest");
        }
        String pkgName = fields.getString("PKG_NAME");
        String pkgNevra = fields.getString("PKG_NEVRA");
        require(!pkgName.isBlank()
                        && pkgNevra.matches("[a-z0-9][a-z0-9._+-]*-[0-9]+:[^ ]+\\.(?:aarch64|noarch)")
                        && pkgNevra.startsWith(pkgName + "-"),
                "state block lacks a well-formed installed package NEVRA: " + pkgNevra);
        String bootId = fields.getString("BOOT_ID");
        require(!bootId.isBlank()
                        && sha256Bytes(bootId.getBytes(StandardCharsets.UTF_8))
                                .equals(fields.getString("BOOT_ID_SHA256")),
                "BOOT_ID does not hash to its recorded digest");
        require("1".equals(fields.getString("PKG_EXEC_OK")), "installed leaf package failed to execute");
        require("1".equals(fields.getString("PKG_VERIFY_CLEAN")), "rpm database reports drift");
        require("1".equals(fields.getString("FSTAB_VALID_FOR_EXT4")), "ext4 fstab validation failed");
        require("active".equals(fields.getString("AGENT_ACTIVE")), "guest agent is inactive");
        require(Set.of("running", "degraded").contains(fields.getString("SYSTEM_STATE")),
                "openSUSE Leap systemd state is not settled: " + fields.optString("SYSTEM_STATE"));
        require(Integer.parseInt(fields.getString("DISK_AVAIL_MB")) > 0,
                "state block lacks free space evidence");
        require(Long.parseLong(fields.getString("MEM_AVAILABLE_KIB")) > 0,
                "state block lacks available memory evidence");
        require(!fields.getString("UPTIME_SECONDS").isBlank(), "state block lacks uptime evidence");
    }

    private void runW0207ArchLifecycle(Context target, Bundle out) throws Exception {
        String targetPkg = target.getPackageName();
        boolean recoverySeed = "w0211_arch_recovery_seed".equals(action);
        if (recoverySeed) require(W0211_QA_PACKAGE.equals(targetPkg) && "https".equals(w0207CacheMode),
                "recovery requires a new W0211 online guest");
        require("io.github.nyzeep.orchestella.qa.w0207".equals(targetPkg)
                        || W0211_QA_PACKAGE.equals(targetPkg),
                "W02.07 is restricted to the dedicated QA package");
        require(android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) == 4096,
                "W02.07 requires a 4 KB host");
        require(w0207RunToken.matches("[0-9a-f]{32}"), "W02.07 invalid run token");
        require(("https".equals(w0207CacheMode) && "none".equals(w0207CacheDigest))
                        || (List.of("packages", "offline").contains(w0207CacheMode)
                        && w0207CacheDigest.matches("[0-9a-f]{64}")), "W02.07 invalid cache arguments");
        Path files = target.getFilesDir().toPath();
        Path storeDir = files.resolve("instances");
        Path inputs = files.resolve("w0207-inputs").resolve(w0207RunToken);
        Path evidenceFile = Files.createDirectories(files.resolve("w0207-evidence")).resolve(w0207RunToken + ".json");
        require(Files.notExists(evidenceFile), "W02.07 run token already used");
        org.json.JSONObject evidence = new org.json.JSONObject();
        evidence.put("verified", false);
        evidence.put("run_token", w0207RunToken);
        evidence.put("qa_package", targetPkg);
        evidence.put("hostname", w0207Hostname());
        evidence.put("manual_create", w0207ManualCreate);
        evidence.put("guest_script_sha256", sha256File(inputs.resolve("arch-guest.sh")));
        evidence.put("sandbox_probe_sha256", sha256File(inputs.resolve("sandbox-probe")));
        evidence.put("snapshot_id", "2026-10");
        evidence.put("host_page_size", 4096);
        UmlDistroCapabilityCatalog.DistroGateVerdict gate = UmlDistroCapabilityCatalog.evaluate(
                "arch", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        Path seed = files.resolve("distro-inputs").resolve(gate.expectedFileName());
        require(Files.isRegularFile(seed, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        && Files.size(seed) == gate.expectedSizeBytes() && gate.expectedSha256().equals(sha256File(seed)),
                "the verified Arch QA seed has not been staged");
        evidence.put("seed_sha256", gate.expectedSha256());
        evidence.put("seed_size_bytes", gate.expectedSizeBytes());
        Path hiddenSeed = inputs.resolve("hidden-seed");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        UiDeviceRef ui = new UiDeviceRef(this);
        String originalId = null;
        String restoredId = null;
        try {
            reportStage("w0207_arch_wizard");
            long createStart = SystemClock.elapsedRealtime();
            List<String> existingIds = w0204ListInstanceIds(storeDir);
            String created = w0207CreateArchViaWizard(target, ui, storeDir);
            InstanceLifecycle.Instance original = store.load(created);
            require(!existingIds.contains(created) && w0207Hostname().equals(original.hostname()),
                    "Arch wizard returned an unrelated instance");
            require("arch".equals(original.distro().id()) && "rolling".equals(original.distro().version()),
                    "wizard selected the wrong Arch flavor");
            require("full-smp-arm64".equals(original.kernelProfile())
                            && original.hardwareConfig().cpuCores() >= UmlLaunchSpec.MIN_SMP_VCPUS
                            && !original.isProvisioned() && ExecutionSessionRegistry.get(created) == null
                            && (original.state() == InstanceLifecycle.State.CREATED
                                    || original.state() == InstanceLifecycle.State.STOPPED)
                            && original.executionIdentity().strategy().strategy() == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
                            && original.executionIdentity().volumeFormat().format() == StorageContract.RootVolumeFormat.RAW_SPARSE,
                    "wizard did not configure full-profile RAW_SPARSE");
            require(W0204_USERNAME.equals(original.defaultUser()) && !original.hasSudo(),
                    "wizard did not create the ordinary user with Arch's initial permission set");
            originalId = created;
            evidence.put("wizard_create_ms", SystemClock.elapsedRealtime() - createStart);

            long bootStart = SystemClock.elapsedRealtime();
            UmlInstanceLauncher.Session session = w0207OpenDetailAndStartUi(target, ui, store, originalId, "w0207_first_boot");
            require(session.launchTimeline().credentialsOnlyOutcome() == LaunchTimeline.CredentialsOnlyOutcome.FIRST_PROVISION,
                    "Arch expected a newly provisioned root");
            evidence.put("first_boot", "FIRST_PROVISION");
            ExecutionSessionRegistry.LiveSession live = ExecutionSessionRegistry.getLiveSession(originalId);
            evidence.put("first_boot_ms", SystemClock.elapsedRealtime() - bootStart);
            evidence.put("rootfs_logical_bytes", Files.size(original.rootVolume()));
            evidence.put("rootfs_allocated_bytes", android.system.Os.stat(original.rootVolume().toString()).st_blocks * 512L);
            evidence.put("authenticated_bridge_pty", "34 116");
            w0207StageGuestFile(live, inputs.resolve("sandbox-probe"));
            w0207StageGuestFile(live, inputs.resolve("arch-guest.sh"));

            reportStage("w0207_kernel_sandbox");
            org.json.JSONObject kernel = w0207RunGuestCheck(live, "kernel", "ORC_W0207_KERNEL_OK", 30_000L, evidence);
            require(kernel.getInt("LANDLOCK_ABI") > 0 && kernel.getInt("LANDLOCK_ALLOW") == 1
                            && kernel.getInt("LANDLOCK_DENY_ERRNO") == 13 && kernel.getInt("SECCOMP_MODE") == 2
                            && kernel.getInt("SECCOMP_DENY_ERRNO") == 1,
                    "Arch guest did not enforce the Landlock or seccomp test policy");

            if (recoverySeed) {
                // A stopped disposable guest, never a passing upgrade receipt.
                evidence.put("recovery_instance", created);
                w0207Stop(target, ui, store, original, session, "seed_stop", evidence);
                out.putString("w0105_summary", "w0211_recovery_seed_stopped");
                return;
            }
            reportStage("w0207_pacman_full_upgrade");
            if (!"https".equals(w0207CacheMode)) {
                Path cache = inputs.resolve("cache");
                require(Files.isDirectory(cache, java.nio.file.LinkOption.NOFOLLOW_LINKS), "Arch cache missing");
                String mounted = runGuestCmd(live, "mkdir /run/w0207-cache && /usr/lib/orchestella/busybox mount"
                                + " -t hostfs -o " + shellQuote("ro,nosuid,nodev,noexec," + cache.toAbsolutePath())
                                + " none /run/w0207-cache && printf '%s%s\\n' 'W0207_' 'MOUNTED'",
                        "__W0207_CACHE__", 30_000L);
                require(mounted.contains("W0207_MOUNTED"), "Arch read-only cache mount failed");
            }
            evidence.put("package_stage", "FAILED");
            org.json.JSONObject upgraded;
            try (AutoCloseable ignored = session.archPowerGuard().reserveUpgrade()) {
                upgraded = w0207RunGuestCheck(live, "packages", "ORC_W0207_PACKAGES_OK", 9_000_000L, evidence);
            }
            require(upgraded.getInt("UPGRADE_COUNT") > 0 && upgraded.getInt("PACKAGE_SIGNATURE_VERIFIED") == 1
                            && upgraded.getInt("SIGNED_PLAN_COUNT") >= upgraded.getInt("UPGRADE_COUNT")
                            && upgraded.getInt("PENDING_UPGRADES") == 0
                            && "alpm".equals(upgraded.getString("DOWNLOAD_USER"))
                            && "alpm".equals(upgraded.getString("PACMAN_DOWNLOAD_TEMP_OWNER"))
                            && "root".equals(upgraded.getString("PACMAN_CACHE_OWNER"))
                            && "0".equals(upgraded.getString("SUDO_PRESENT"))
                            && upgraded.getInt("PACMAN_DOWNLOAD_CACHE_FILES") > 0
                            && upgraded.getInt("PACMAN_DOWNLOAD_CACHE_ROOT_OWNED")
                                    == upgraded.getInt("PACMAN_DOWNLOAD_CACHE_FILES")
                            && upgraded.getInt("PACMAN_INSTALL_CACHE_FILES") > 0
                            && upgraded.getInt("PACMAN_INSTALL_CACHE_ROOT_OWNED")
                                    == upgraded.getInt("PACMAN_INSTALL_CACHE_FILES")
                            && upgraded.getInt("PACMAN_INSTALL_UPGRADE_ATTEMPTS") == 1
                            && upgraded.getInt("PACMAN_DOWNLOAD_LANDLOCK_COUNT") > 0
                            && upgraded.getInt("PACMAN_DOWNLOAD_SECCOMP_COUNT") > 0
                            && upgraded.getInt("PACMAN_INSTALL_LANDLOCK_COUNT") > 0
                            && upgraded.getInt("PACMAN_INSTALL_SECCOMP_COUNT") > 0,
                    "pacman did not report a signed upgrade and both sandbox restrictions");
            evidence.put("package_stage", "VERIFIED");
            w0207Stop(target, ui, store, original, session, "upgrade_stop", evidence);

            Files.move(seed, hiddenSeed);
            require(Files.notExists(seed), "Arch seed is still present");
            reportStage("w0207_seedless_reboot");
            UmlInstanceLauncher.Session rebooted = w0207OpenDetailAndStartUi(target, ui, store, originalId, "w0207_reboot");
            require(rebooted.launchTimeline().credentialsOnlyOutcome() == LaunchTimeline.CredentialsOnlyOutcome.HIT,
                    "Arch seedless reboot did not reuse the assembled root");
            evidence.put("reboot_cred_outcome", "HIT");
            org.json.JSONObject reboot = w0207RunGuestCheck(ExecutionSessionRegistry.getLiveSession(originalId),
                    "seedless_reboot", "ORC_W0207_STATE_OK", 180_000L, evidence);
            w0207RequireSameGuestState(upgraded, reboot);
            w0207Stop(target, ui, store, original, rebooted, "reboot_stop", evidence);

            reportStage("w0207_saf_export_import");
            InstanceLifecycle.Instance stoppedOriginal = store.load(originalId);
            List<String> beforeRestore = w0204ListInstanceIds(storeDir);
            InstanceLifecycle.Instance restored = w0207RestoreThroughSaf(target, stoppedOriginal, store, evidence);
            require(!beforeRestore.contains(restored.id()) && !Files.isSameFile(original.rootVolume(), restored.rootVolume())
                            && w0207Hostname().equals(restored.hostname()) && !restored.hasSudo()
                            && restored.state() == InstanceLifecycle.State.STOPPED
                            && restored.isProvisionedFor(gate.expectedSha256())
                            && Files.size(restored.rootVolume()) == Files.size(stoppedOriginal.rootVolume())
                            && originalId.equals(restored.extraMetadata().get(InstanceStorageManager.META_IMPORT_SOURCE_INSTANCE_ID))
                            && evidence.getString("saf_root_volume_sha256").equals(
                                    restored.extraMetadata().get(InstanceStorageManager.META_IMPORT_SOURCE_VOLUME_SHA256)),
                    "Arch SAF did not restore the exported root to a new stopped instance");
            restoredId = restored.id();
            evidence.put("saf_independent_root", true);
            evidence.put("restore_identity", new org.json.JSONObject()
                    .put("distro", restored.distro().id() + ":" + restored.distro().version())
                    .put("kernel_profile", restored.kernelProfile())
                    .put("default_user", restored.defaultUser())
                    .put("volume_format", restored.executionIdentity().volumeFormat().format().name())
                    .put("strategy", restored.executionIdentity().strategy().toString()));
            // DistroReference has no equals override; compare the durable fields by value.
            require(!originalId.equals(restoredId)
                            && stoppedOriginal.distro().id().equals(restored.distro().id())
                            && stoppedOriginal.distro().version().equals(restored.distro().version())
                            && stoppedOriginal.kernelProfile().equals(restored.kernelProfile())
                            && stoppedOriginal.defaultUser().equals(restored.defaultUser())
                            && stoppedOriginal.executionIdentity().volumeFormat().format()
                                    == restored.executionIdentity().volumeFormat().format()
                            && stoppedOriginal.executionIdentity().strategy().toString()
                                    .equals(restored.executionIdentity().strategy().toString()),
                    "Arch SAF restore changed the instance metadata: " + evidence.getJSONObject("restore_identity"));
            require(Files.notExists(seed), "Arch seed reappeared before restore");
            UmlInstanceLauncher.Session restoredSession = w0207OpenDetailAndStartUi(target, ui, store, restoredId, "w0207_restored");
            require(restoredSession.launchTimeline().credentialsOnlyOutcome() == LaunchTimeline.CredentialsOnlyOutcome.HIT,
                    "Arch SAF restore did not boot independently from its imported root");
            evidence.put("restore_cred_outcome", "HIT");
            org.json.JSONObject restoredState = w0207RunGuestCheck(ExecutionSessionRegistry.getLiveSession(restoredId),
                    "saf_seedless_restore", "ORC_W0207_STATE_OK", 180_000L, evidence);
            w0207RequireSameGuestState(upgraded, restoredState);
            w0207RequireSameGuestState(reboot, restoredState);
            w0207Stop(target, ui, store, restored, restoredSession, "saf_stop", evidence);
            require(Files.notExists(seed), "Arch restore fetched a new seed");
        } finally {
            try {
                w0207FailureStop(target, ui, store, restoredId, evidence);
                w0207FailureStop(target, ui, store, originalId, evidence);
            } finally {
                try {
                    if (Files.exists(hiddenSeed)) Files.move(hiddenSeed, seed);
                } finally {
                    Files.write(evidenceFile, (evidence.toString(2) + "\n").getBytes(StandardCharsets.UTF_8),
                            StandardOpenOption.CREATE_NEW);
                }
            }
        }
        require(gate.expectedSha256().equals(sha256File(seed)), "Arch seed restoration failed");
        evidence.put("seed_restored", true);
        evidence.put("verified", true);
        Files.write(evidenceFile, (evidence.toString(2) + "\n").getBytes(StandardCharsets.UTF_8));
        out.putString("w0105_summary", "w0207_arch_lifecycle_ok");
    }

    /** Exercise a wizard-created disposable instance, never a caller-supplied volume or command. */
    private void runDistroSample(Context target, Bundle out) throws Exception {
        String token = w0208RunToken;
        require(W0211_QA_PACKAGE.equals(target.getPackageName()) && token.matches("[0-9a-f]{32}")
                        && android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) == 4096
                        && List.of("first", "online", "reboot", "restore").contains(variant)
                        && ("w0211_ubuntu_sample".equals(action)
                                ? List.of("24.04", "26.04.1").contains(w0208Distro)
                                : List.of("void", "fedora").contains(w0208Distro)),
                "invalid isolated distribution sample");
        boolean resolute = w0208Distro.equals("26.04.1");
        DistroManifest manifest = switch (w0208Distro) {
            case "void" -> io.github.nyzeep.orchestella.runtime.distro.OfficialVoidCatalog.musl();
            case "fedora" -> io.github.nyzeep.orchestella.runtime.distro.OfficialFedoraCatalog.fedoraUmlFull();
            default -> resolute ? OfficialUbuntuCatalog.ubuntu2604CloudImg() : OfficialUbuntuCatalog.ubuntuUmlFull();
        };
        String distro = manifest.id();
        String label = "w0211-" + distro;
        String stage = "w0211_" + distro + "_";
        Path files = target.getFilesDir().toPath();
        Path root = files.resolve(label).resolve(token);
        Path fixture = root.resolve("check.sh");
        Path record = root.resolve(variant + "-" + iteration + ".json");
        require(Files.notExists(record) && Files.isRegularFile(fixture, java.nio.file.LinkOption.NOFOLLOW_LINKS),
                "missing QA fixture or duplicate receipt");
        Path storeDir = files.resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        String hostname = "w0211-" + token.substring(0, 12);
        List<String> matches = new ArrayList<>();
        for (String id : w0204ListInstanceIds(storeDir)) {
            if (hostname.equals(store.load(id).hostname())) matches.add(id);
        }
        require(matches.size() == 1, "requires exactly one new QA guest");
        InstanceLifecycle.Instance instance = store.load(matches.get(0));
        boolean first = "first".equals(variant);
        require(distro.equals(instance.distro().id()) && manifest.version().equals(instance.distro().version())
                        && W0204_USERNAME.equals(instance.defaultUser()) && "full-smp-arm64".equals(instance.kernelProfile())
                        && instance.executionIdentity().strategy().strategy() == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
                        && ExecutionSessionRegistry.get(instance.id()) == null
                        && (instance.state() == InstanceLifecycle.State.STOPPED || instance.state() == InstanceLifecycle.State.CREATED)
                        && (first ? !instance.isProvisioned() : instance.isProvisionedFor(manifest.sha256())),
                "wrong QA instance, profile, state or seed");
        org.json.JSONObject evidence = new org.json.JSONObject().put("version", manifest.version())
                .put("distro", distro).put("fixture_sha256", sha256File(fixture)).put("seed_sha256", manifest.sha256())
                .put("sample", variant).put("verified", false);
        UiDeviceRef ui = new UiDeviceRef(this);
        try {
            if (first && "ubuntu".equals(distro)) {
                String mirror = new String(Files.readAllBytes(storeDir.resolve(instance.id() + ".mirror")),
                        StandardCharsets.UTF_8);
                require(mirror.contains(resolute ? "Suites: resolute" : " noble ")
                                && mirror.contains(resolute ? "Signed-By:" : "signed-by=")
                                && !mirror.contains(resolute ? "noble" : "resolute"), "wrong Ubuntu suite");
                evidence.put("mirror", mirror);
            }
            if (first) {
                require(manifest.sha256().equals(sha256File(files.resolve("distro-inputs")
                        .resolve(manifest.rootfsFileName()))), "wrong staged input");
            } else if ("restore".equals(variant)) {
                InstanceLifecycle.Instance copy = restoreThroughSaf(target, instance, files.resolve("root-volumes"),
                        store, evidence, label);
                require(!copy.id().equals(instance.id()) && !Files.isSameFile(copy.rootVolume(), instance.rootVolume())
                                && copy.isProvisionedFor(manifest.sha256()) && hostname.equals(copy.hostname())
                                && distro.equals(copy.distro().id()) && manifest.version().equals(copy.distro().version())
                                && evidence.getString("saf_root_volume_sha256").equals(sha256File(copy.rootVolume())),
                        "restored QA root or identity mismatch");
                instance = copy;
            }
            long start = SystemClock.elapsedRealtime();
            UmlInstanceLauncher.Session session = w0207OpenDetailAndStartUi(
                    target, ui, store, instance.id(), stage + variant);
            var guest = instance;
            W0211Sample.run(() -> {
                evidence.put("ready_ms", SystemClock.elapsedRealtime() - start);
                evidence.put("root_allocated_bytes", android.system.Os.stat(guest.rootVolume().toString()).st_blocks * 512L);
                evidence.put("boot", session.launchTimeline().credentialsOnlyOutcome().name());
                require(evidence.getString("boot").equals(first ? "FIRST_PROVISION" : "HIT")
                                && store.load(guest.id()).isProvisionedFor(manifest.sha256()), "wrong provisioning path");
                ExecutionSessionRegistry.LiveSession live = ExecutionSessionRegistry.getLiveSession(guest.id());
                String guestDir = "/var/tmp/orchestella-w0211-" + token;
                stageGuestFile(live, fixture, guestDir, "W0211", distro);
                String suite = "ubuntu".equals(distro) ? (resolute ? "resolute" : "noble") : distro;
                if ("void".equals(distro) && "online".equals(variant) && w0211UpdateXbps) {
                    suite += " update-xbps";
                }
                org.json.JSONObject fields = runGuestCheck(live, guestDir,
                        "check.sh " + token + " " + suite, "W0211", distro,
                        variant, "ORC_W0211_" + distro.toUpperCase(java.util.Locale.ROOT) + "_OK", 900_000L, evidence, null);
                require(token.equals(fields.getString("RUN_TOKEN")), "wrong sample token");
                if ("void".equals(distro)) {
                    require(W0204_USERNAME.equals(fields.getString("CONSOLE_USER")),
                            "Void QA did not start as the configured user");
                }
            }, () -> {
                stopViaDetailUi(target, ui, store, guest.id(), stage + "stop");
                assertZeroState(guest.id(), guest.rootVolume());
                var stop = session.supervisor().lastEvidence();
                require(stop != null && !stop.forced() && stop.exitCode() == 0 && stop.reaped()
                                && stop.rootReleased() && stop.resourcesReleased() && stop.channelsReleased()
                                && stop.result() != UmlRuntimeSupervisor.StopResult.UNCONFIRMED, "unclean QA shutdown");
                evidence.put("shutdown", stop.result().name()).put("exit_code", stop.exitCode());
            });
            evidence.put("verified", true);
            out.putString("w0105_summary", stage + variant + "_ok");
        } finally {
            w0204BestEffortStopAndReconcile(target, store, instance.id());
            Files.write(record, evidence.toString(2).getBytes(StandardCharsets.UTF_8),
                    java.nio.file.StandardOpenOption.CREATE_NEW);
        }
    }

    /** Separate bounded boots of only the new, instrumented W0211 disposable copy. */
    private void runArchRecoverySample(Context target, Bundle out) throws Exception {
        require(W0211_QA_PACKAGE.equals(target.getPackageName()) && w0207RunToken.matches("[0-9a-f]{32}")
                        && List.of("interrupt", "abrupt", "fault", "restored", "audit", "workstation", "inspect",
                                "resume", "diagnose").contains(variant),
                "invalid W0211 recovery sample");
        Path files = target.getFilesDir().toPath();
        Path inputs = files.resolve("w0207-inputs").resolve(w0207RunToken);
        Path dir = files.resolve("w0207-evidence");
        org.json.JSONObject seed = new org.json.JSONObject(new String(
                Files.readAllBytes(dir.resolve(w0207RunToken + ".json")), StandardCharsets.UTF_8));
        require("CONFIRMED".equals(seed.getString("seed_stop")) && !seed.getBoolean("verified")
                        && w0207RunToken.equals(seed.getString("run_token"))
                        && W0211_QA_PACKAGE.equals(seed.getString("qa_package")),
                "requires a stopped W0211 recovery seed");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(files.resolve("instances"));
        String id = seed.getString("recovery_instance");
        InstanceLifecycle.Instance instance = store.load(id);
        require("arch".equals(instance.distro().id()) && w0207Hostname().equals(instance.hostname())
                        && instance.state() == InstanceLifecycle.State.STOPPED && ExecutionSessionRegistry.get(id) == null
                        && instance.isProvisionedFor(seed.getString("seed_sha256"))
                        && !instance.hasSudo() && "full-smp-arm64".equals(instance.kernelProfile())
                        && instance.executionIdentity().strategy().strategy() == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "not the stopped Arch recovery seed");
        Path fixture = inputs.resolve("recovery-check.sh");
        String originalSha = seed.getString("guest_script_sha256");
        require(originalSha.equals(sha256File(inputs.resolve("arch-guest.sh"))), "Arch guest script changed");
        Path receipt = dir.resolve(w0207RunToken + "-" + variant + "-" + iteration + ".json");
        require(Files.notExists(receipt), "duplicate recovery run");
        org.json.JSONObject evidence = new org.json.JSONObject().put("sample", variant)
                .put("run_token", w0207RunToken).put("guest_script_sha256", originalSha)
                .put("fixture_sha256", sha256File(fixture)).put("verified", false);
        UiDeviceRef ui = new UiDeviceRef(this);
        try {
            UmlInstanceLauncher.Session session = w0207OpenDetailAndStartUi(target, ui, store, id, "w0207_" + variant);
            require(session.launchTimeline().credentialsOnlyOutcome() == LaunchTimeline.CredentialsOnlyOutcome.HIT,
                    "expected reuse of disposable root");
            ExecutionSessionRegistry.LiveSession live = ExecutionSessionRegistry.getLiveSession(id);
            w0207StageGuestFile(live, fixture);
            reportStage("w0211_arch_" + variant);
            org.json.JSONObject fields = runGuestCheck(live, W0207_PROBE_DIR,
                    "recovery-check.sh " + w0207RunToken + " " + originalSha, "W0207", "Arch recovery",
                    variant, "ORC_R15_SAMPLE_OK", 1_800_000L, evidence, null);
            require("0".equals(fields.getString("W0207_RC")) && w0207RunToken.equals(fields.getString("RUN_TOKEN")),
                    "guest sample failed");
            w0207Stop(target, ui, store, instance, session, "sample_stop", evidence);
            evidence.put("verified", true);
            out.putString("w0105_summary", "w0211_recovery_sample_ok");
        } finally {
            try {
                w0207FailureStop(target, ui, store, id, evidence);
            } finally {
                Files.write(receipt, (evidence.toString(2) + "\n").getBytes(StandardCharsets.UTF_8),
                        StandardOpenOption.CREATE_NEW);
            }
        }
    }

    private String w0207Hostname() {
        return "w0207-arch-" + w0207RunToken.substring(0, 12);
    }

    private void w0207RequireDetail(UiDeviceRef ui) {
        W0204UiDriver.requireNode(ui.device, By.descContains(w0207Hostname() + " · "), W0204_UI_TIMEOUT_MS);
    }

    private void w0207RequireSummary(UiDeviceRef ui) {
        String summary = W0204UiDriver.requireNode(ui.device, By.descContains("用户  " + W0204_USERNAME + " · "),
                W0204_UI_TIMEOUT_MS).getContentDescription();
        require(summary.startsWith(W0207_DISTRO_CARD) && summary.contains("（完整档 SMP）")
                        && summary.contains("软件源  " + DistroMirrorProvisioner.MirrorSource.OFFICIAL.displayName())
                        && summary.contains("用户  " + W0204_USERNAME + " · 关闭 sudo")
                        && summary.lines().anyMatch(("主机  " + w0207Hostname())::equals)
                        && summary.contains("仅终端") && summary.contains("不额外升级"),
                "Arch deployment summary must match the fresh QA hostname, official mirror and ordinary account");
    }

    // A failed packages check must not fall through to terminate/unregister
    // or turn an unconfirmed guest exit into STOPPED in the instance store.
    private void w0207FailureStop(Context target, UiDeviceRef ui, InstanceLifecycle.FileStore store,
            String id, org.json.JSONObject evidence) throws Exception {
        if (id == null) return;
        ExecutionSession owner = ExecutionSessionRegistry.get(id);
        if (owner == null) return;
        evidence.put("failure_stop", "UNCONFIRMED");
        if (!(owner instanceof UmlInstanceLauncher.Session session) || session.archPowerGuard() == null) return;
        try {
            w0207Stop(target, ui, store, store.load(id), session, "failure_stop", evidence);
        } catch (Exception failed) {
            evidence.put("failure_stop_error", failed.getClass().getSimpleName());
        }
    }

    private void w0207Stop(Context target, UiDeviceRef ui, InstanceLifecycle.FileStore store,
            InstanceLifecycle.Instance instance, UmlInstanceLauncher.Session session, String key,
            org.json.JSONObject evidence) throws Exception {
        require(ExecutionSessionRegistry.get(instance.id()) == session && session.supervisor().isRuntimeAlive(),
                "Arch session ended before UI stop");
        stopViaDetailUi(target, ui, store, instance.id(), "w0207_" + key);
        assertZeroState(instance.id(), instance.rootVolume());
        UmlRuntimeSupervisor.StopEvidence stop = session.supervisor().lastEvidence();
        require(stop != null, "Arch shutdown evidence missing: " + key);
        evidence.put(key + "_exit_code", stop.exitCode());
        evidence.put(key + "_forced", stop.forced());
        require(stop.result() != UmlRuntimeSupervisor.StopResult.UNCONFIRMED
                        && !stop.forced() && stop.exitCode() == 0 && stop.reaped() && stop.channelsReleased()
                        && stop.resourcesReleased() && stop.rootReleased(), "Arch unclean shutdown: " + key);
        evidence.put(key, "CONFIRMED");
    }

    private String w0207CreateArchViaWizard(Context target, UiDeviceRef ui, Path storeDir) throws Exception {
        return createDistroViaWizard(target, ui, storeDir, "arch", W0207_DISTRO_CARD, "Arch");
    }

    /**
     * Shared RPM full-profile lifecycle driven by a {@link RpmLifecycleProfile}: wizard creation,
     * first boot, Bridge/PTY auth, the profile's guest steps (signed package transaction + SELinux
     * reporting), seed eviction + same-disk restart, and the SAF export/import restore. W02·08
     * (AlmaLinux/Rocky Linux 9.9) and W02·09 (Fedora 45) both run through this one orchestrator;
     * every per-distro string, marker and budget lives in the profile. The guest script is pushed
     * through the console (base64) exactly like W02·07's Arch fixture.
     */
    private void runRpmLifecycle(Context target, Bundle out, RpmLifecycleProfile profile, String distroId)
            throws Exception {
        String display = profile.displayName();
        String targetPkg = target.getPackageName();
        require(profile.qaPackage().equals(targetPkg) || W0211_QA_PACKAGE.equals(targetPkg),
                profile.label() + " is restricted to the dedicated QA package");
        require(w0208RunToken.matches("[0-9a-f]{32}"), profile.label() + " requires a 32-hex run token");
        long hostPageSize = android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE);
        require(hostPageSize == 4096, profile.label() + " requires a 4 KB host");
        Path files = target.getFilesDir().toPath();
        Path storeDir = files.resolve("instances");
        Path evidenceDir = Files.createDirectories(files.resolve(profile.evidenceDir()));
        Path evidenceFile = evidenceDir.resolve("lifecycle-" + distroId + ".json");
        Path shotsDir = evidenceDir.resolve("shots");
        List<Path> screenshots = new ArrayList<>();
        org.json.JSONObject evidence = new org.json.JSONObject();
        evidence.put("verified", false);
        evidence.put("host_page_size", hostPageSize);
        evidence.put("distro_id", distroId);
        evidence.put("run_token", w0208RunToken);
        w0204LiveEvidence = evidence;
        evidence.put("skip_saf", w0208SkipSaf);
        org.json.JSONArray stages = new org.json.JSONArray();
        evidence.put("stages", stages);

        UmlDistroCapabilityCatalog.DistroGateVerdict gate = UmlDistroCapabilityCatalog.evaluate(
                distroId, UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        require(gate.canRunInQa(true), display + " is not admitted as a QA candidate on full-smp-arm64");
        require(gate.allowsHostPageSize(4096), display + " requires a 4 KB host page size");
        evidence.put("distro_version", gate.version());
        evidence.put("gate_status", gate.status().name());
        Path seed = files.resolve("distro-inputs").resolve(gate.expectedFileName());
        Path hiddenSeed = files.resolve(profile.inputsDir())
                .resolve(".seed-stash-" + gate.expectedFileName());
        if (!Files.exists(seed, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(hiddenSeed, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(seed.getParent());
            moveAtomicallyOrFallback(hiddenSeed, seed);
        }
        require(Files.isRegularFile(seed, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        && Files.size(seed) == gate.expectedSizeBytes(),
                "the verified " + display + " QA seed has not been staged");
        String seedSha256 = UmlKernelAssets.sha256Hex(seed.toFile());
        require(gate.expectedSha256().equals(seedSha256), display + " QA seed SHA-256 mismatch");
        evidence.put("seed_sha256", seedSha256);
        evidence.put("seed_size_bytes", Files.size(seed));
        Path guestScript = files.resolve(profile.inputsDir()).resolve(profile.guestScriptName());
        require(Files.isRegularFile(guestScript, java.nio.file.LinkOption.NOFOLLOW_LINKS),
                "the " + profile.label() + " guest script has not been staged");
        evidence.put("guest_script_sha256", UmlKernelAssets.sha256Hex(guestScript.toFile()));
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        UiDeviceRef ui = new UiDeviceRef(this);
        String originalId = null;
        String restoredId = null;
        boolean seedStashed = false;
        // Published by name to the lifecycle evidence in the finally block below.
        org.json.JSONObject compared = null;
        org.json.JSONObject rebootState = null;
        org.json.JSONObject safState = null;
        try {
            reportStage(profile.stagePrefix() + distroId + "_wizard");
            long createStart = SystemClock.elapsedRealtime();
            originalId = createDistroViaWizard(target, ui, storeDir, distroId, profile.distroCard(), display);
            InstanceLifecycle.Instance original = store.load(originalId);
            require(distroId.equals(original.distro().id()) && gate.version().equals(original.distro().version()),
                    "wizard selected the wrong " + display + " flavor: created " + original.distro().id()
                            + "/" + original.distro().version() + " (expected " + distroId + "/" + gate.version()
                            + "), kernelProfile=" + original.kernelProfile()
                            + ", sudo=" + original.hasSudo()
                            + ", hardware=" + String.join("|", lastWizardHardwareTexts));
            require("full-smp-arm64".equals(original.kernelProfile())
                            && original.executionIdentity().volumeFormat().format() == StorageContract.RootVolumeFormat.RAW_SPARSE,
                    "wizard did not configure full-profile RAW_SPARSE");
            require(W0204_USERNAME.equals(original.defaultUser()),
                    "wizard did not create the ordinary instance user");
            evidence.put("wizard_create_ms", SystemClock.elapsedRealtime() - createStart);
            evidence.put("configured_ram_mib", original.hardwareConfig().ramMegabytes());
            captureLifecycleScreenshot(profile, ui, shotsDir, screenshots, "wizard");

            long bootStart = SystemClock.elapsedRealtime();
            UmlInstanceLauncher.Session session = openDetailAndStartUi(target, ui, store, originalId,
                    profile.stagePrefix() + "first_boot");
            ExecutionSessionRegistry.LiveSession live = ExecutionSessionRegistry.getLiveSession(originalId);
            require(live != null, display + " boot missing LiveSession");
            Integer resolvedVcpus = session.launchTimeline().resolvedVcpuCount();
            require(resolvedVcpus != null && resolvedVcpus >= 2,
                    display + " full profile needs at least two vCPUs");
            evidence.put("resolved_vcpus", resolvedVcpus);
            evidence.put("first_boot_ms", SystemClock.elapsedRealtime() - bootStart);
            evidence.put("rootfs_logical_bytes", Files.size(original.rootVolume()));
            evidence.put("rootfs_allocated_bytes",
                    android.system.Os.stat(original.rootVolume().toString()).st_blocks * 512L);
            BridgeClient bridge = ensureBridgeReady(session, original.bridgeToken());
            require(bridge.ping().accepted(), display + " authenticated bridge ping failed");
            evidence.put("bridge_ready", true);
            require(bridge.resize(104, 32).accepted(), display + " Bridge PTY resize failed");
            require(session.resizeTerminalHost(116, 34), display + " host PTY resize failed");
            // The session's own terminal is the authoritative PTY; /dev/tty0 and
            // /dev/console are console aliases whose winsize is not always propagated
            // (Fedora 45 leaves tty0 at the default while the agent PTY resizes).
            String tty = runGuestCmd(live,
                    "printf 'PTY_SELF=%s\\n' \"$(stty size 2>/dev/null)\" ;"
                            + " printf 'PTY_TTY0=%s\\n' \"$(stty size </dev/tty0 2>/dev/null)\" ;"
                            + " printf 'PTY_CONS=%s\\n' \"$(stty size </dev/console 2>/dev/null)\"",
                    "__" + profile.tag() + "_TTY__", 15_000L);
            String cleanTty = ANSI_ESCAPE_PATTERN.matcher(tty).replaceAll("");
            List<String> ptySizes = new ArrayList<>();
            Matcher anySize = PTY_ANY_SIZE_PATTERN.matcher(cleanTty);
            while (anySize.find()) {
                ptySizes.add(anySize.group());
            }
            evidence.put("pty_sizes", String.join(",", ptySizes));
            Matcher targetSize = PTY_TARGET_SIZE_PATTERN.matcher(cleanTty);
            String ptySource = targetSize.find() ? targetSize.group(1) : "";
            require(!ptySource.isEmpty(), display + " guest PTY size did not change: "
                    + evidence.optString("pty_sizes"));
            evidence.put("pty_source", ptySource);
            evidence.put("pty_guest_verified", true);
            captureLifecycleScreenshot(profile, ui, shotsDir, screenshots, "provision");
            captureLifecycleScreenshot(profile, ui, shotsDir, screenshots, "pty");
            stageGuestFile(live, guestScript, profile.probeDir(), profile.tag(), profile.label());

            RpmStepContext ctx = new RpmStepContext(
                    distroId, profile.expectedOsId(), gate.version(), display, resolvedVcpus);
            for (GuestStep step : profile.preStopSteps()) {
                reportStage(step.stageName);
                long stepStart = SystemClock.elapsedRealtime();
                org.json.JSONObject fields = runGuestCheck(live, profile.probeDir(),
                        profile.guestScriptName(), profile.tag(), display, step.name, step.marker,
                        step.timeoutMs, evidence, step.recordsStage ? stages : null,
                        profile.acceptsUrlValues());
                if (step.timingKey != null) {
                    evidence.put(step.timingKey, SystemClock.elapsedRealtime() - stepStart);
                }
                if (step.verifier != null) {
                    step.verifier.verify(fields, ctx);
                }
                if (step.name.equals(profile.comparisonStep())) {
                    compared = fields;
                }
            }
            require(compared != null, display + " comparison step produced no state");
            if (profile.preStopStateKey() != null) {
                evidence.put(profile.preStopStateKey(), compared);
            }
            evidence.put("package_stage", "VERIFIED");

            stopViaDetailUi(target, ui, store, originalId, profile.stagePrefix() + "install_stop");
            assertZeroState(originalId, original.rootVolume());
            evidence.put("install_stop", "CONFIRMED");
            captureLifecycleScreenshot(profile, ui, shotsDir, screenshots, "install-stop");

            Files.createDirectories(hiddenSeed.getParent());
            moveAtomicallyOrFallback(seed, hiddenSeed);
            seedStashed = true;
            UmlKernelAssets.StagedSeedStatus seedStatusAfterEviction =
                    UmlKernelAssets.probeStagedDistroSeed(files, gate).status();
            require(seedStatusAfterEviction == UmlKernelAssets.StagedSeedStatus.NOT_STAGED,
                    display + " seed was still visible after cache eviction");
            evidence.put("staged_seed_status_after_eviction", seedStatusAfterEviction.name());
            evidence.put("seed_cache_reclaimed", true);
            reportStage(profile.stagePrefix() + "seedless_reboot");
            UmlInstanceLauncher.Session rebooted = openDetailAndStartUi(target, ui, store, originalId,
                    profile.stagePrefix() + "reboot");
            LaunchTimeline.CredentialsOnlyOutcome rebootOutcome =
                    rebooted.launchTimeline().credentialsOnlyOutcome();
            require(rebootOutcome == LaunchTimeline.CredentialsOnlyOutcome.HIT,
                    display + " seedless reboot did not reuse the assembled root");
            evidence.put("reboot_credentials_outcome", rebootOutcome.name());
            org.json.JSONObject reboot = runGuestCheck(ExecutionSessionRegistry.getLiveSession(originalId),
                    profile.probeDir(), profile.guestScriptName(), profile.tag(), display,
                    "state", profile.markerPrefix() + "STATE_OK", 180_000L, new org.json.JSONObject(),
                    stages, profile.acceptsUrlValues());
            if (profile.postRestartStateVerifier() != null) {
                profile.postRestartStateVerifier().verify(reboot, ctx);
            }
            requireSameGuestState(compared, reboot, profile.stateFields(), display + " reboot");
            if (profile.requiresFreshBootId()) {
                require(!compared.getString("BOOT_ID_SHA256").equals(reboot.getString("BOOT_ID_SHA256")),
                        display + " reboot did not produce a fresh BOOT_ID_SHA256");
            }
            rebootState = reboot;
            evidence.put(profile.rebootStateKey(), reboot);
            stopViaDetailUi(target, ui, store, originalId, profile.stagePrefix() + "reboot_stop");
            assertZeroState(originalId, original.rootVolume());
            evidence.put("reboot_stop", "CONFIRMED");
            captureLifecycleScreenshot(profile, ui, shotsDir, screenshots, "restart");

            if (w0208SkipSaf) {
                evidence.put("saf", "SKIPPED");
                evidence.put("degraded_reason", "saf_skipped");
            } else {
                reportStage(profile.stagePrefix() + "saf_export_import");
                InstanceLifecycle.Instance stoppedOriginal = store.load(originalId);
                InstanceLifecycle.Instance restored =
                        restoreThroughSaf(target, stoppedOriginal, storeDir, store, evidence, profile.safLabel());
                restoredId = restored.id();
                evidence.put("restore_identity", new org.json.JSONObject()
                        .put("distro", restored.distro().id() + ":" + restored.distro().version())
                        .put("kernel_profile", restored.kernelProfile())
                        .put("default_user", restored.defaultUser())
                        .put("volume_format", restored.executionIdentity().volumeFormat().format().name())
                        .put("strategy", restored.executionIdentity().strategy().toString()));
                // DistroReference has no equals override; compare the durable fields by value.
                require(!originalId.equals(restoredId)
                                && stoppedOriginal.distro().id().equals(restored.distro().id())
                                && stoppedOriginal.distro().version().equals(restored.distro().version())
                                && stoppedOriginal.kernelProfile().equals(restored.kernelProfile())
                                && stoppedOriginal.defaultUser().equals(restored.defaultUser())
                                && stoppedOriginal.executionIdentity().volumeFormat().format()
                                        == restored.executionIdentity().volumeFormat().format()
                                && restored.isProvisionedFor(seedSha256)
                                && stoppedOriginal.executionIdentity().strategy().toString()
                                        .equals(restored.executionIdentity().strategy().toString()),
                        display + " SAF restore changed the instance metadata: "
                                + evidence.getJSONObject("restore_identity"));
                captureLifecycleScreenshot(profile, ui, shotsDir, screenshots, "export");
                UmlInstanceLauncher.Session restoredSession = openDetailAndStartUi(target, ui, store, restoredId,
                        profile.stagePrefix() + "restored");
                LaunchTimeline.CredentialsOnlyOutcome safOutcome =
                        restoredSession.launchTimeline().credentialsOnlyOutcome();
                require(safOutcome == LaunchTimeline.CredentialsOnlyOutcome.HIT,
                        display + " SAF restore did not boot independently from its imported root");
                evidence.put("saf_credentials_outcome", safOutcome.name());
                org.json.JSONObject restoredState = runGuestCheck(
                        ExecutionSessionRegistry.getLiveSession(restoredId), profile.probeDir(),
                        profile.guestScriptName(), profile.tag(), display, "state",
                        profile.markerPrefix() + "STATE_OK", 180_000L, new org.json.JSONObject(),
                        stages, profile.acceptsUrlValues());
                if (profile.postRestartStateVerifier() != null) {
                    profile.postRestartStateVerifier().verify(restoredState, ctx);
                }
                requireSameGuestState(compared, restoredState, profile.stateFields(), display + " SAF restore");
                if (profile.requiresFreshBootId()) {
                    String restoredBootId = restoredState.getString("BOOT_ID_SHA256");
                    require(!compared.getString("BOOT_ID_SHA256").equals(restoredBootId)
                                    && !reboot.getString("BOOT_ID_SHA256").equals(restoredBootId),
                            display + " SAF restore did not produce a fresh BOOT_ID_SHA256");
                }
                safState = restoredState;
                stopViaDetailUi(target, ui, store, restoredId, profile.stagePrefix() + "restored_stop");
                assertZeroState(restoredId, restored.rootVolume());
                evidence.put("saf_restored_state", restoredState);
                evidence.put("saf_stop", "CONFIRMED");
                evidence.put("saf", "RESTORED");
                captureLifecycleScreenshot(profile, ui, shotsDir, screenshots, "import");
            }
            evidence.put("verified", !w0208SkipSaf);
            out.putString("w0105_summary", profile.successSummary());
        } catch (Throwable failure) {
            evidence.put("failure", sanitizeDetail(
                    failure.getClass().getSimpleName() + ": " + failure.getMessage()));
            throw failure;
        } finally {
            try {
                if (restoredId != null) w0204BestEffortStopAndReconcile(target, store, restoredId);
                if (originalId != null) w0204BestEffortStopAndReconcile(target, store, originalId);
            } finally {
                if (seedStashed
                        && Files.isRegularFile(hiddenSeed, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        && !Files.exists(seed, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        Files.createDirectories(seed.getParent());
                        moveAtomicallyOrFallback(hiddenSeed, seed);
                    } catch (IOException ignored) {
                        // Preserved at hiddenSeed; the next lifecycle run restores it at startup.
                    }
                }
                evidence.put("stage", stage);
                // The runner grades these three blocks by name; publish them from the same
                // objects the probe compared so a partially-scoped put cannot drop them.
                if (compared != null && profile.preStopStateKey() != null) {
                    evidence.put(profile.preStopStateKey(), compared);
                }
                if (rebootState != null) {
                    evidence.put(profile.rebootStateKey(), rebootState);
                }
                if (safState != null) {
                    evidence.put("saf_restored_state", safState);
                }
                if (profile.capturesScreenshots()) {
                    w0204PutShots(evidence, "screenshots", screenshots);
                }
                Files.write(evidenceFile, (evidence.toString(2) + "\n").getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    private static void moveAtomicallyOrFallback(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Best-effort milestone screenshot for a profile that wants them; never fails the lifecycle. */
    private static void captureLifecycleScreenshot(RpmLifecycleProfile profile, UiDeviceRef ui,
            Path shotsDir, List<Path> shots, String label) {
        if (!profile.capturesScreenshots()) {
            return;
        }
        Path shot = W0204UiDriver.screenshot(ui.device, shotsDir, profile.safLabel() + "-" + label);
        if (shot != null) {
            shots.add(shot);
        }
    }

    /**
     * Drives the production creation wizard for a QA-candidate distro card and returns the new id.
     * {@code label} only shapes diagnostics so a failure names the distro under test.
     */
    private String createDistroViaWizard(
            Context target, UiDeviceRef ui, Path storeDir, String distroId, String distroCard, String label)
            throws Exception {
        List<String> before = w0204ListInstanceIds(storeDir);
        configureUmlWizard(target, ui, distroId, distroCard, null, null, null);
        W0204UiDriver.click(ui.device, "确认部署", W0204_UI_TIMEOUT_MS);
        long deadline = SystemClock.elapsedRealtime() + 480_000L;
        while (SystemClock.elapsedRealtime() < deadline) {
            List<String> added = w0204ListInstanceIds(storeDir);
            added.removeAll(before);
            require(added.size() <= 1, label + " wizard created multiple instances");
            if (!added.isEmpty()) return added.get(0);
            SystemClock.sleep(1_000L);
        }
        throw new IOException(label + " wizard did not create an instance");
    }

    private void w0207StageGuestFile(ExecutionSessionRegistry.LiveSession live, Path source) throws Exception {
        stageGuestFile(live, source, W0207_PROBE_DIR, "W0207", "W02.07");
        // Never accept a marker copied from the console's command echo.
        String verified = runGuestCmd(live, "echo '" + sha256File(source) + "  " + W0207_PROBE_DIR + "/"
                        + source.getFileName() + "' | sha256sum -c --status && printf '%s%s\\n' 'W0207_' 'CHECKED'",
                "__W0207_CHECK_FILE__", 15_000L);
        require(verified.contains("W0207_CHECKED"), "Arch guest input digest mismatch");
    }

    private static final long MAX_GUEST_FIXTURE_BYTES = 131_072L;

    /**
     * Copies one bounded fixture to {@code probeDir} through the console and compares digests
     * guest-side. {@code tag} changes the console markers; {@code label} only shapes diagnostics.
     */
    private void stageGuestFile(
            ExecutionSessionRegistry.LiveSession live, Path source, String probeDir, String tag, String label)
            throws Exception {
        String path = probeDir + "/" + source.getFileName();
        long size = Files.isRegularFile(source) ? Files.size(source) : -1L;
        require(size > 0 && size <= MAX_GUEST_FIXTURE_BYTES,
                "invalid " + label + " guest fixture (" + size + " B, limit " + MAX_GUEST_FIXTURE_BYTES + " B)");
        byte[] bytes = Files.readAllBytes(source);
        String expectedDigest = sha256Bytes(bytes);
        String base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP);
        runGuestCmd(live, "umask 077; mkdir -p " + probeDir + " && : > " + path + ".b64",
                "__" + tag + "_UPLOAD_OPEN__", 15_000L);
        for (int offset = 0; offset < base64.length(); offset += 512) {
            String chunk = base64.substring(offset, Math.min(offset + 512, base64.length()));
            runGuestCmd(live, "printf '%s' '" + chunk + "' >> " + path + ".b64",
                    "__" + tag + "_UPLOAD_CHUNK_" + offset + "__", 15_000L);
        }
        // The console wraps at the PTY width, so the guest compares digests and prints only a marker.
        String decoded = runGuestCmd(live, "base64 -d " + path + ".b64 > " + path + " && chmod 0700 " + path
                        + " && rm -f " + path + ".b64 && [ \"$(sha256sum " + path + " | cut -d' ' -f1)\" = "
                        + expectedDigest + " ] && printf '" + tag + "_FIXTURE_MATCH\\n'",
                "__" + tag + "_UPLOAD_FINISH__", 30_000L);
        if (!decoded.contains(tag + "_FIXTURE_MATCH")) {
            String diagnostic = runGuestCmd(live, "printf 'FIXTURE_BYTES=%s\\nFIXTURE_SHA16=%s\\n' \"$(wc -c < "
                            + path + ")\" \"$(sha256sum " + path + " | cut -c1-16)\"",
                    "__" + tag + "_UPLOAD_DIAG__", 15_000L);
            String summary = diagnostic.lines().map(String::strip)
                    .filter(line -> line.startsWith("FIXTURE_")).collect(Collectors.joining(" "));
            require(false, "guest fixture digest mismatch for " + source.getFileName() + " (" + summary
                    + ", expected " + bytes.length + " bytes)");
        }
    }

    private org.json.JSONObject w0207RunGuestCheck(ExecutionSessionRegistry.LiveSession live, String action,
            String expectedMarker, long timeout, org.json.JSONObject receipt) throws Exception {
        String script = "arch-guest.sh " + w0207RunToken + " " + w0207CacheMode + " " + w0207CacheDigest;
        org.json.JSONObject fields = runGuestCheck(live, W0207_PROBE_DIR, script, "W0207", "Arch",
                action, expectedMarker, timeout, receipt, null);
        require(w0207RunToken.equals(fields.getString("RUN_TOKEN")), "Arch guest run token mismatch");
        require("0".equals(fields.getString("W0207_RC")), "Arch guest command did not exit cleanly");
        return fields;
    }

    /**
     * Runs one guest action and folds its {@code KEY=VALUE} contract into {@code receipt}.
     * {@code stages} (optional) records the success marker for the host-side summary.
     */
    private org.json.JSONObject runGuestCheck(ExecutionSessionRegistry.LiveSession live, String probeDir,
            String scriptName, String tag, String label, String action, String expectedMarker, long timeout,
            org.json.JSONObject receipt, org.json.JSONArray stages) throws Exception {
        return runGuestCheck(live, probeDir, scriptName, tag, label, action, expectedMarker, timeout,
                receipt, stages, false);
    }

    /**
     * As above, but {@code acceptsUrlValues} widens the field pattern so Fedora's metalink/baseurl
     * evidence (which keeps {@code ?}=&amp;@%) is not silently dropped from the lifecycle JSON.
     */
    private org.json.JSONObject runGuestCheck(ExecutionSessionRegistry.LiveSession live, String probeDir,
            String scriptName, String tag, String label, String action, String expectedMarker, long timeout,
            org.json.JSONObject receipt, org.json.JSONArray stages, boolean acceptsUrlValues) throws Exception {
        String script = "sh " + probeDir + "/" + scriptName + " " + action + " </dev/null";
        if ("W0207".equals(tag)) script += "; printf '\\nW0207_RC=%s\\n' \"$?\"";
        boolean voidUser = "W0211".equals(tag) && "void".equals(label);
        String identity = voidUser ? "[ \"$(id -un)\" = orchdev ] && [ \"$(id -u)\" -ge 1000 ]"
                : "[ \"$(id -u)\" = 0 ]";
        String captured = runGuestCmd(live,
                "if " + identity + "; then " + script + "; else echo 'ORC_" + tag
                        + "_FAILURE=unexpected QA console identity'; fi",
                "__" + tag + "_" + action.toUpperCase(java.util.Locale.ROOT) + "__", timeout);
        List<String> lines = ANSI_ESCAPE_PATTERN.matcher(captured).replaceAll("").lines().map(String::strip)
                .collect(Collectors.toList());
        Pattern fieldPattern = acceptsUrlValues ? GUEST_FIELD_URL_PATTERN : GUEST_FIELD_PATTERN;
        receipt.put(action + "_trace", captured.length() <= 2000 ? captured : captured.substring(captured.length() - 2000));
        org.json.JSONObject fields = new org.json.JSONObject();
        for (String line : lines) {
            if (fieldPattern.matcher(line).matches()) {
                int separator = line.indexOf('=');
                fields.put(line.substring(0, separator), line.substring(separator + 1));
            }
        }
        receipt.put(action, fields);
        if (!lines.contains(expectedMarker)) {
            String detail = lines.stream().filter(line -> line.startsWith("ORC_" + tag + "_")
                            || line.startsWith("error:") || line.startsWith("warning:") || line.startsWith("sh:")
                            || line.startsWith("sandbox-probe"))
                    .map(W0105FullValidationProbe::sanitizeDetail).collect(Collectors.joining(" | "));
            if (detail.isEmpty()) {
                // Keep the raw tail so an unexpected shell or console state is attributable.
                detail = sanitizeDetail(String.join(" / ", lines.subList(
                        Math.max(0, lines.size() - 6), lines.size())));
            }
            throw new IOException(label + " guest " + action + " failed: " + detail);
        }
        if (stages != null) {
            stages.put(new org.json.JSONObject().put("name", action).put("marker", expectedMarker).put("ok", true));
        }
        return fields;
    }

    private static void w0207RequireSameGuestState(org.json.JSONObject baseline, org.json.JSONObject current)
            throws org.json.JSONException {
        requireSameGuestState(baseline, current, W0207_STATE_FIELDS, "Arch");
        require(!baseline.getString("BOOT_ID_SHA256").equals(current.getString("BOOT_ID_SHA256")),
                "Arch boot ID did not change");
    }

    private static void requireSameGuestState(org.json.JSONObject baseline, org.json.JSONObject current,
            List<String> fields, String label) throws org.json.JSONException {
        for (String field : fields) {
            require(baseline.getString(field).equals(current.getString(field)), label + " persistence check failed for " + field);
        }
    }

    private static InstanceLifecycle.Instance w0207RestoreThroughSaf(Context target, InstanceLifecycle.Instance original,
            InstanceLifecycle.FileStore store, org.json.JSONObject evidence) throws Exception {
        Path volumes = target.getFilesDir().toPath().resolve("root-volumes");
        return restoreThroughSaf(target, original, volumes, store, evidence, "w0207");
    }

    private static InstanceLifecycle.Instance restoreThroughSaf(Context target, InstanceLifecycle.Instance original,
            Path storeDir, InstanceLifecycle.FileStore store, org.json.JSONObject evidence, String label)
            throws Exception {
        android.content.ContentResolver resolver = target.getContentResolver();
        android.content.ContentValues document = new android.content.ContentValues();
        document.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                "orchestella-" + label + "-" + UUID.randomUUID() + ".zip");
        document.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/zip");
        document.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
        android.net.Uri uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, document);
        require(uri != null, "unable to create Android content URI for the " + label + " QA backup");
        Clock clock = Clock.systemUTC();
        try {
            long started = SystemClock.elapsedRealtime();
            StorageContract.InstanceExportMetadata exported =
                    new AndroidSafExportAdapter(target, clock).exportToDocumentUri(original, uri);
            evidence.put("saf_export_ms", SystemClock.elapsedRealtime() - started);
            started = SystemClock.elapsedRealtime();
            InstanceLifecycle.Instance restored = new AndroidSafImportAdapter(target, clock).importArchiveToStorage(
                    uri, storeDir, new InstanceLifecycle.Controller(store, clock));
            evidence.put("saf_import_ms", SystemClock.elapsedRealtime() - started);
            evidence.put("saf_transport", "ANDROID_CONTENT_RESOLVER_DOWNLOADS");
            evidence.put("saf_root_volume_sha256", exported.sha256RootVolume());
            evidence.put("saf_restored_logical_bytes", Files.size(restored.rootVolume()));
            return restored;
        } finally {
            resolver.delete(uri, null, null);
        }
    }

    /**
     * W02·05 action 2: clean the Ubuntu rootfs seed tarball, reboot the same assembled
     * ext4 volume from App UI (ASSEMBLED_REBOOT / HIT), verify curl + apt/dpkg DB +
     * user file + machine-id + terminal echo, UI stop, then SAF disk-streamed export/import
     * to a new QA instance and independent seedless boot check of the restored copy.
     */
    private void runW0205UbuntuRebootAndSaf(Context target, Bundle out) throws Exception {
        reportStage("w0205_reboot_saf_init");
        Path filesDir = target.getFilesDir().toPath();
        Path distroInputsDir = filesDir.resolve("distro-inputs");
        Path storeDir = filesDir.resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        String instanceId = w0205ResolveInstanceId(target, storeDir);
        String expectedCurlVer = w0205LoadState(target, "curl_version");
        String expectedPersistSha = w0205LoadState(target, "persist_sha");
        String expectedMachineId = w0205LoadState(target, "machine_id");
        require(expectedCurlVer != null && expectedPersistSha != null && expectedMachineId != null,
                "missing w0205 state from wizard_create");

        org.json.JSONObject evidence = new org.json.JSONObject();
        w0204LiveEvidence = evidence;
        evidence.put("instance_id", instanceId);
        UiDeviceRef ui = new UiDeviceRef(this);

        // 1. Delete Ubuntu seed tarball before UI reboot.
        Path seedTar = distroInputsDir.resolve(UBUNTU_UML_TAR);
        if (Files.isRegularFile(seedTar)) {
            Files.delete(seedTar);
        }
        require(!Files.exists(seedTar), "Ubuntu seed tar still exists before seedless reboot");
        evidence.put("seed_cleaned", true);

        try {
            // 2. Real UI start without seed (ASSEMBLED_REBOOT / HIT).
            long tBoot = SystemClock.elapsedRealtime();
            UmlInstanceLauncher.Session umlSession =
                    w0204OpenDetailAndStartUi(target, ui, store, instanceId, "w0205_seedless_reboot");
            long rebootPromptMs = SystemClock.elapsedRealtime() - tBoot;
            ExecutionSessionRegistry.LiveSession live = ExecutionSessionRegistry.getLiveSession(instanceId);
            require(live != null, "seedless reboot missing LiveSession");
            require(umlSession.launchTimeline().credentialsOnlyOutcome()
                            == LaunchTimeline.CredentialsOnlyOutcome.HIT,
                    "expected credentialsOnly HIT on seedless reboot, got "
                            + umlSession.launchTimeline().credentialsOnlyOutcome());
            evidence.put("reboot_prompt_ms", rebootPromptMs);
            evidence.put("reboot_cred_outcome", "HIT");
            out.putLong("w0205_reboot_prompt_ms", rebootPromptMs);

            // Terminal echo after seedless reboot.
            focusTerminal(ui, live);
            final StringBuilder cap = new StringBuilder();
            final CountDownLatch latch = new CountDownLatch(1);
            live.setOutputListener(chunk -> {
                if (chunk == null) return;
                synchronized (cap) {
                    cap.append(chunk);
                    if (cap.indexOf("W0205_UBUNTU_REBOOT_ECHO") >= 0) {
                        latch.countDown();
                    }
                }
            });
            try {
                W0204UiDriver.typeText(this, "echo W0205_UBUNTU_REBOOT_ECHO");
                ui.device.pressEnter();
                require(latch.await(20_000L, TimeUnit.MILLISECONDS),
                        "seedless reboot terminal echo failed");
            } finally {
                live.setOutputListener(null);
            }
            evidence.put("reboot_terminal_echo", true);

            String rbCheck = runGuestCmd(
                    live,
                    "sh -ec '"
                            + "test \"$(cat /proc/1/comm)\" = systemd; "
                            + "test \"$(cat /etc/machine-id)\" = \"" + expectedMachineId + "\"; "
                            + "CVER=$(dpkg-query -W -f=\\${Version} " + W0205_APT_TEST_PACKAGE + "); "
                            + "test \"$CVER\" = \"" + expectedCurlVer + "\"; "
                            + "curl --version >/dev/null; "
                            + "AUDIT=$(dpkg --audit); test -z \"$AUDIT\"; "
                            + "PSHA=$(sha256sum /home/" + W0204_USERNAME + "/w0205-persist.txt | cut -d\" \" -f1); "
                            + "POWN=$(stat -c %U:%G /home/" + W0204_USERNAME + "/w0205-persist.txt); "
                            + "printf \"RB_OK;CVER=%s;PSHA=%s;POWN=%s\\n\" \"$CVER\" \"$PSHA\" \"$POWN\"'",
                    "__W0205_RB__",
                    45_000L);
            String rbLine = extractResultLine(rbCheck, "RB_OK;");
            require(!rbLine.isEmpty(), "Ubuntu reboot persistence check failed: " + rbCheck);
            require(expectedPersistSha.equals(extractField(rbLine, "PSHA=")),
                    "persist file sha mismatch after reboot: " + rbLine);
            require((W0204_USERNAME + ":" + W0204_USERNAME).equals(extractField(rbLine, "POWN=")),
                    "persist file ownership mismatch after reboot: " + rbLine);
            evidence.put("reboot_curl_version", extractField(rbLine, "CVER="));
            evidence.put("reboot_persist_sha", extractField(rbLine, "PSHA="));
            evidence.put("reboot_dpkg_audit_clean", true);

            w0204StopViaDetailUi(target, ui, store, instanceId, "w0205_reboot_ui_stop");
            evidence.put("reboot_stop_result", "CONFIRMED");

            // 3. SAF disk-streamed export & import into new QA instance + seedless boot verify.
            Path restoreRoot = filesDir.resolve("w0205-restore");
            deleteTreeBestEffort(restoreRoot);
            Files.createDirectories(restoreRoot.resolve("roots"));
            Path restoredVol = restoreRoot.resolve("roots").resolve("restored-" + UUID.randomUUID() + ".raw");
            Path archiveZip = restoreRoot.resolve("ubuntu-export-" + UUID.randomUUID() + ".zip");
            InstanceLifecycle.Instance restored;
            try {
                try (OutputStream archiveOut = new java.io.BufferedOutputStream(Files.newOutputStream(archiveZip))) {
                    controller.exportToArchive(instanceId, archiveOut);
                }
                try (InputStream archiveIn = new java.io.BufferedInputStream(Files.newInputStream(archiveZip))) {
                    restored = controller.importFromArchive(archiveIn, restoredVol, null);
                }
            } finally {
                Files.deleteIfExists(archiveZip);
            }
            InstanceLifecycle.Instance mainInst = store.load(instanceId);
            require("ubuntu".equals(restored.distro().id()), "restored distro != ubuntu");
            require("24.04".equals(restored.distro().version()), "restored version != 24.04");
            require(restored.executionIdentity().equals(mainInst.executionIdentity()),
                    "SAF export/import altered executionIdentity");
            require(java.util.Objects.equals(restored.kernelProfile(), mainInst.kernelProfile()),
                    "SAF export/import altered kernelProfile");
            require(W0204_USERNAME.equals(restored.defaultUser()), "SAF export/import altered defaultUser");
            require(restored.hasSudo() == mainInst.hasSudo(), "SAF export/import altered hasSudo");
            evidence.put("saf_metadata_preserved", true);

            Path rtDir = Files.createDirectories(restoreRoot.resolve("runtime").resolve(restored.id()));
            String rgen = InstanceLaunchGuard.begin(restored.id());
            require(rgen != null, "restore guard busy");
            InstanceLaunchSequence.beforeLaunch(
                    controller, restored, InstanceLifecycle.ConcurrencyPolicy.SINGLE_RUNNING_INSTANCE);
            OrchestellaForegroundService.start(
                    target, restored.id(), "ubuntu 24.04 restore", "FULL_SMP_ARM64", BatteryPolicy.BALANCED, rgen);
            ExecutionSession rSession = null;
            try {
                rSession = new UmlInstanceLauncher(target, store).launch(
                        paramsForUbuntu(restored, distroInputsDir, rtDir));
                require(rSession instanceof UmlInstanceLauncher.Session,
                        "restored Ubuntu copy did not launch under UmlInstanceLauncher");
                UmlInstanceLauncher.Session rUml = (UmlInstanceLauncher.Session) rSession;
                ExecutionSessionRegistry.LiveSession rLive =
                        ExecutionSessionRegistry.getLiveSession(restored.id());
                require(rLive != null, "restored Ubuntu boot missing LiveSession");
                awaitPrompt(rLive, 900_000L);
                authenticateBridge(rSession, restored.bridgeToken());
                awaitSystemdActive(rLive, 600_000L);
                rSession.markShellReady();
                String rCheck = runGuestCmd(
                        rLive,
                        "sh -ec '"
                                + "test \"$(cat /proc/1/comm)\" = systemd; "
                                + "CVER=$(dpkg-query -W -f=\\${Version} " + W0205_APT_TEST_PACKAGE + "); "
                                + "test \"$CVER\" = \"" + expectedCurlVer + "\"; "
                                + "PSHA=$(sha256sum /home/" + W0204_USERNAME + "/w0205-persist.txt | cut -d\" \" -f1); "
                                + "POWN=$(stat -c %U:%G /home/" + W0204_USERNAME + "/w0205-persist.txt); "
                                + "PERM=$(stat -c %a /var/lib/orchestella/features); "
                                + "printf \"SAF_OK;CVER=%s;PSHA=%s;POWN=%s;PERM=%s\\n\" \"$CVER\" \"$PSHA\" \"$POWN\" \"$PERM\"'",
                        "__W0205_SAF__",
                        60_000L);
                String safLine = extractResultLine(rCheck, "SAF_OK;");
                require(!safLine.isEmpty(), "SAF restored Ubuntu boot verification failed: " + rCheck);
                require(expectedPersistSha.equals(extractField(safLine, "PSHA=")),
                        "SAF restored persist sha mismatch: " + safLine);
                require((W0204_USERNAME + ":" + W0204_USERNAME).equals(extractField(safLine, "POWN=")),
                        "SAF restored persist owner mismatch: " + safLine);
                require("700".equals(extractField(safLine, "PERM=")),
                        "SAF restored features dir perm mismatch: " + safLine);
                evidence.put("saf_restored_boot_verified", true);
                rLive.sendBytes("systemctl poweroff\n".getBytes(StandardCharsets.UTF_8));
                require(rUml.awaitPowerDownOrExit(90_000L), "restored Ubuntu poweroff timeout");
                RuntimeProcessSupervisor.StopResult rStop =
                        ((RuntimeOwnedSession) rSession).stopRuntime(STOP_GRACE_MS);
                require(rStop == RuntimeProcessSupervisor.StopResult.CONFIRMED
                        || rStop == RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED,
                        "restored Ubuntu stop unconfirmed");
                ExecutionSessionRegistry.unregister(restored.id(), rSession);
                rSession = null;
            } finally {
                cleanupSessionSafely(rSession, store, controller, restored.id(), rgen, target);
            }
            controller.delete(restored.id());
            deleteTreeBestEffort(restoreRoot);
            assertZeroState(instanceId, null);
            evidence.put("main_instance_left_stopped", store.load(instanceId).state().name());
            w0205WriteEvidence(target, "w0205_ubuntu_reboot_and_saf", evidence);
            out.putString("w0105_summary", "w0205_ubuntu_reboot_and_saf_ok");
        } finally {
            w0204BestEffortStopAndReconcile(target, store, instanceId);
        }
    }

    /**
     * W02·05 action 3: verifies Ubuntu UML negative/boundary states (truncated seed,
     * tampered SHA-256, FAST_UP_ARM64 refusal, interrupted/ENOSPC non-destructive preserve,
     * legacy QEMU Ubuntu schema compatibility, and honest feature projection).
     */
    private void runW0205UbuntuFaultStates(Context target, Bundle out) throws Exception {
        reportStage("w0205_fault_states_init");
        Path filesDir = target.getFilesDir().toPath();
        Path probeRoot = filesDir.resolve("w0205-faults");
        deleteTreeBestEffort(probeRoot);
        Files.createDirectories(probeRoot);
        org.json.JSONObject evidence = new org.json.JSONObject();
        w0204LiveEvidence = evidence;

        try {
            // 1. Seed size mismatch & checksum mismatch in DistroCreatabilityProjection.
            Path fakeFiles = Files.createDirectories(probeRoot.resolve("proj-files"));
            Path inputsDir = Files.createDirectories(fakeFiles.resolve("distro-inputs"));
            DistroManifest ubuUml = OfficialUbuntuCatalog.ubuntuUmlFull();
            Path staged = inputsDir.resolve(ubuUml.rootfsFileName());
            Files.write(staged, new byte[] {1, 2, 3, 4});
            DistroCreatabilityProjection.CreatableDistroStatus sizeMismatch =
                    DistroCreatabilityProjection.evaluateForStrategy(
                            FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                            "ubuntu",
                            fakeFiles,
                            true,
                            true,
                            DistroCatalogRegistry.getInstance(),
                            UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
            require(sizeMismatch.getVerificationState()
                            == DistroCreatabilityProjection.VerificationState.SIZE_MISMATCH,
                    "expected SIZE_MISMATCH for truncated Ubuntu seed, got " + sizeMismatch.getVerificationState());
            evidence.put("truncated_seed_state", sizeMismatch.getVerificationState().name());

            // 2. FAST_UP_ARM64 refusal & provisioner checksum/ENOSPC/interrupted preservation.
            UmlDistroCapabilityCatalog.DistroGateVerdict fastVerdict =
                    UmlDistroCapabilityCatalog.evaluate(
                            "ubuntu", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
            require(!fastVerdict.isCreatable()
                            && fastVerdict.missingRequirements().contains(
                                    UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_CGROUP_PIDS),
                    "expected FAST_UP_ARM64 refusal for Ubuntu");
            evidence.put("fast_profile_refusal", fastVerdict.summary());

            UmlRootReservationRegistry registry = UmlRootReservationRegistry.defaultRegistry();
            UmlInstanceRootfsProvisioner.ToolchainStager stager = stageDir -> {
                try (InputStream initramfs = PackagedAssetStreams.openResource(target, "initramfs.cpio.gz")) {
                    require(initramfs != null, "initramfs missing");
                    CpioNewcToolExtractor.extractSelected(
                            initramfs,
                            stageDir,
                            Set.of("sbin/mkfs.ext4", "etc/mke2fs.conf", "bin/busybox", "opt/droidlayer/guest-agent"),
                            Set.of("sbin/mkfs.ext4", "bin/busybox", "opt/droidlayer/guest-agent"));
                }
            };
            String kernelFull = NativeExecutableStore.ensure(target, "libuml_kernel_full.so");
            String stubFull = NativeExecutableStore.ensure(target, "libuml_stub_full.so");
            Path runtimeDir = Files.createDirectories(probeRoot.resolve("rt"));
            byte[] badGz = "CORRUPT_UBUNTU_GZ".getBytes(StandardCharsets.UTF_8);
            Path badSeed = probeRoot.resolve(UBUNTU_UML_TAR);
            Files.write(badSeed, badGz);
            String badSha = sha256Bytes(badGz);

            // Tampered SHA mismatch
            UmlInstanceRootfsProvisioner prov = new UmlInstanceRootfsProvisioner(
                    new UmlNativePtyBridge(), registry, stager,
                    new StorageContract.DefaultStorageSpaceChecker(), Clock.systemUTC());
            boolean shaRefused = false;
            try {
                prov.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "w0205-badsha", "g1", probeRoot.resolve("badsha.raw"),
                        StorageContract.MIN_ROOT_VOLUME_BYTES, "qa-uml-ubuntu",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "ubuntu", "24.04", badSeed, null, null, "0".repeat(64), badGz.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW, null, kernelFull, stubFull,
                        runtimeDir, new Object(), (id, gen) -> true, null,
                        60_000L, 2_000L, 2_000L, 2_000L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64));
            } catch (UmlInstanceRootfsProvisioner.ProvisionException expected) {
                shaRefused = UmlInstanceRootfsProvisioner.REASON_CHECKSUM_MISMATCH.equals(expected.reason());
            }
            require(shaRefused, "tampered Ubuntu seed SHA-256 was not rejected");

            // Host ENOSPC preserves existing volume
            Path existingVol = probeRoot.resolve("existing-ubu.raw");
            Files.write(existingVol, "PRESERVE_EXISTING_UBUNTU".getBytes(StandardCharsets.UTF_8));
            String existingBefore = sha256File(existingVol);
            UmlInstanceRootfsProvisioner enospcProv = new UmlInstanceRootfsProvisioner(
                    new UmlNativePtyBridge(), registry, stager, path -> 512L, Clock.systemUTC());
            boolean enospcRefused = false;
            try {
                enospcProv.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "w0205-enospc", "g2", existingVol,
                        StorageContract.MIN_ROOT_VOLUME_BYTES, "qa-uml-ubuntu",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "ubuntu", "24.04", badSeed, null, null, badSha, badGz.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.REPLACE_EXPLICIT, "mig",
                        kernelFull, stubFull, runtimeDir, new Object(), (id, gen) -> true, null,
                        60_000L, 2_000L, 2_000L, 2_000L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64));
            } catch (StorageContract.InsufficientStorageException expected) {
                enospcRefused = true;
            }
            require(enospcRefused && existingBefore.equals(sha256File(existingVol)),
                    "ENOSPC check mutated or failed to preserve existing volume");

            // Interrupted provisioning (bad tar.gz stream) preserves existing volume and sweeps .part
            boolean interruptedRefused = false;
            try {
                prov.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "w0205-interrupted", "g3", existingVol,
                        StorageContract.MIN_ROOT_VOLUME_BYTES, "qa-uml-ubuntu",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "ubuntu", "24.04", badSeed, null, null, badSha, badGz.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.REPLACE_EXPLICIT, "mig",
                        kernelFull, stubFull, runtimeDir, new Object(), (id, gen) -> true, null,
                        60_000L, 2_000L, 2_000L, 2_000L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64));
            } catch (UmlInstanceRootfsProvisioner.ProvisionException expected) {
                interruptedRefused = true;
            }
            require(interruptedRefused && existingBefore.equals(sha256File(existingVol)),
                    "interrupted Ubuntu provision failed to preserve existing volume");

            // 3. Legacy QEMU Ubuntu compatibility & OfficialUbuntuCatalog.ubuntu() base catalog preserved.
            DistroManifest qemuBase = OfficialUbuntuCatalog.ubuntu();
            require("ubuntu-base-24.04.5-base-arm64.tar.gz".equals(qemuBase.rootfsFileName()),
                    "QEMU OfficialUbuntuCatalog.ubuntu() drifted");
            Path legacyStoreDir = Files.createDirectories(probeRoot.resolve("legacy-ubu-qemu"));
            String legacyUbuId = UUID.randomUUID().toString();
            Path legacyVol = probeRoot.resolve("legacy-ubu-qemu.raw");
            Files.write(legacyVol, "LEGACY_UBU_QEMU".getBytes(StandardCharsets.UTF_8));
            Files.write(
                    legacyStoreDir.resolve(legacyUbuId + ".properties"),
                    ("id=" + legacyUbuId + "\n"
                            + "distroId=ubuntu\n"
                            + "distroVersion=24.04\n"
                            + "rootVolume=" + legacyVol.toAbsolutePath() + "\n"
                            + "bridgeToken=" + "a".repeat(64) + "\n"
                            + "runtimeClass=FULL_LINUX\n"
                            + "state=STOPPED\n"
                            + "createdAtMillis=1700000000000\n"
                            + "updatedAtMillis=1700000000000\n"
                            + "hostname=legacy-ubuntu\n"
                            + "defaultUser=root\n"
                            + "hasSudo=false\n").getBytes(StandardCharsets.UTF_8));
            InstanceLifecycle.Instance loadedLegacyUbu =
                    new InstanceLifecycle.FileStore(legacyStoreDir).load(legacyUbuId);
            require("ubuntu".equals(loadedLegacyUbu.distro().id())
                    && loadedLegacyUbu.executionIdentity().strategy().isAbsent()
                    && loadedLegacyUbu.kernelProfile() == null,
                    "legacy Ubuntu QEMU metadata load compatibility broken");

            require(GuestFeatureSessionPolicy.supportedProfilesFor(
                            FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                            "ubuntu",
                            "full-smp-arm64",
                            true).isEmpty(),
                    "Ubuntu UML GuestFeatureSessionPolicy must stay honest/empty");
            require(GuestFeatureSessionPolicy.supportedProfilesFor(
                            FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
                            "ubuntu",
                            null,
                            false).containsAll(List.of("podman", "code-server")),
                    "Ubuntu QEMU GuestFeatureSessionPolicy regressed");

            ErrorCopy.Entry timeoutEntry = ErrorCopy.resolve(
                    new java.net.SocketTimeoutException("ubuntu apt/seed timeout"));
            String timeoutHeadline = target.getString(timeoutEntry.getHeadlineRes());
            String timeoutHint = target.getString(timeoutEntry.getHintRes());
            require(ErrorCopy.CODE_NET_TIMEOUT.equals(timeoutEntry.getCode())
                            && !timeoutHeadline.isBlank()
                            && !timeoutHint.isBlank(),
                    "unexpected Ubuntu network-timeout ErrorCopy: " + timeoutEntry);

            evidence.put("network_timeout_error_code", timeoutEntry.getCode());
            evidence.put("network_timeout_headline", timeoutHeadline);
            evidence.put("checksum_mismatch_rejected", true);
            evidence.put("enospc_preserved_existing", true);
            evidence.put("interrupted_provision_preserved_existing", true);
            evidence.put("legacy_ubuntu_qemu_compatible", true);
            evidence.put("honest_capability_projection", true);
            w0205WriteEvidence(target, "w0205_ubuntu_fault_states", evidence);
            out.putString("w0105_summary", "w0205_ubuntu_fault_states_ok");
        } finally {
            deleteTreeBestEffort(probeRoot);
        }
    }

    /**
     * W02·06 E2E functional baseline executed independently for Alpine 3.22.2 on both
     * {@code FAST_UP_ARM64} (1 vCPU) and {@code FULL_SMP_ARM64} (2 vCPU):
     * trusted pin creation, PID 1 / BusyBox / CPU inspection, Bridge auth + resize + reconnect,
     * DNS/TLS preflight, official v3.22 main signed {@code Alpine apk} install & exec,
     * offline signed + bad/untrusted signature fixture verification, clean stop, seedless
     * generation-2 reboot (uid/gid, hardlink, data, package), SAF export/import independent boot,
     * cross-profile disk protection, and (for fast) legacy Schema 0 upgrade boot.
     */
    private void runW0206AlpineProfileE2e(
            Context target,
            Bundle out,
            UmlDistroCapabilityCatalog.KernelProfile profile,
            int cpuCores,
            String actionName) throws Exception {
        reportStage(actionName + "_init");
        org.json.JSONObject evidence = new org.json.JSONObject();
        w0204LiveEvidence = evidence;
        String profileId = UmlKernelPayloadContract.descriptorFor(profile).profileId();
        String oppositeProfileId = UmlKernelPayloadContract.descriptorFor(
                profile == UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64
                        ? UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64
                        : UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64).profileId();
        evidence.put("action", actionName);
        evidence.put("distro", "alpine");
        evidence.put("distro_version", "3.22.2");
        evidence.put("profile", profileId);
        evidence.put("requested_vcpus", cpuCores);

        Path filesDir = target.getFilesDir().toPath();
        Path distroInputsDir = filesDir.resolve("distro-inputs");
        Path alpineTarPath = distroInputsDir.resolve(ALPINE_TAR);
        stageAlpineIfMissing(target, alpineTarPath);
        require(Files.size(alpineTarPath) == ALPINE_SIZE_BYTES, "Alpine seed size mismatch");
        require(ALPINE_SHA256.equals(sha256File(alpineTarPath)), "Alpine seed SHA-256 mismatch");
        evidence.put("seed_file", ALPINE_TAR);
        evidence.put("seed_sha256", ALPINE_SHA256);
        evidence.put("seed_size_bytes", ALPINE_SIZE_BYTES);

        Path apkFixturesDir = filesDir.resolve("w0206-apk-fixtures");
        Path fixtureLockPath = apkFixturesDir.resolve("fixture-lock.json");
        require(Files.isRegularFile(fixtureLockPath), "missing w0206-apk-fixtures/fixture-lock.json");
        org.json.JSONObject fixtureLock = new org.json.JSONObject(
                new String(Files.readAllBytes(fixtureLockPath), StandardCharsets.UTF_8));
        org.json.JSONObject lockFiles = fixtureLock.getJSONObject("files");
        for (java.util.Iterator<String> it = lockFiles.keys(); it.hasNext(); ) {
            String rel = it.next();
            org.json.JSONObject meta = lockFiles.getJSONObject(rel);
            Path fp = apkFixturesDir.resolve(rel);
            require(Files.isRegularFile(fp), "missing apk fixture file: " + rel);
            require(Files.size(fp) == meta.getLong("size_bytes"), "apk fixture size mismatch: " + rel);
            require(meta.getString("sha256").equals(sha256File(fp)), "apk fixture sha256 mismatch: " + rel);
        }
        evidence.put("offline_apk_fixture_id", fixtureLock.getString("fixture_id"));

        Path probeRoot = filesDir.resolve("w0206-e2e-" + profileId);
        deleteTreeBestEffort(probeRoot);
        Files.createDirectories(probeRoot);
        try {
        Path instancesDir = Files.createDirectories(probeRoot.resolve("instances"));
        Path rootsDir = Files.createDirectories(probeRoot.resolve("roots"));
        Path rtRoot = Files.createDirectories(probeRoot.resolve("runtime"));
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(instancesDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        IsolatedQaExecutionEntry qa = new IsolatedQaExecutionEntry();

        InstanceLifecycle.Instance inst =
                profile == UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64
                        ? qa.ensurePersistentAlpineInstance(store, controller, rootsDir)
                        : qa.ensurePersistentAlpineFullInstance(store, controller, rootsDir, null, cpuCores);
        require("alpine".equals(inst.distro().id()), "expected alpine distro");
        require("3.22.2".equals(inst.distro().version()), "expected alpine 3.22.2");
        require(profileId.equals(inst.kernelProfile()), "expected profile " + profileId);
        require(inst.hardwareConfig().cpuCores() == cpuCores, "expected cpuCores=" + cpuCores);

        String expectedCurlVer;
        String expectedPersistSha;
        String expectedHlinkInode;
        String persistPayload = "w0206-alpine-" + profileId + "-persist-payload";

        // ---- Generation 1: FIRST_PROVISION + online signed Alpine apk + offline fixture ----
        reportStage(actionName + "_gen1");
        String gen1 = InstanceLaunchGuard.begin(inst.id());
        require(gen1 != null, "gen1 guard busy");
        ExecutionSession session1 = null;
        try {
            InstanceLaunchSequence.beforeLaunch(
                    controller, inst, InstanceLifecycle.ConcurrencyPolicy.SINGLE_RUNNING_INSTANCE);
            Path rtDir = Files.createDirectories(rtRoot.resolve(inst.id()));
            session1 = new UmlInstanceLauncher(target, store).launch(
                    paramsForAlpine(inst, distroInputsDir, rtDir));
            require(session1 instanceof UmlInstanceLauncher.Session, "expected UmlInstanceLauncher.Session");
            UmlInstanceLauncher.Session uml1 = (UmlInstanceLauncher.Session) session1;
            ExecutionSessionRegistry.LiveSession live1 = ExecutionSessionRegistry.getLiveSession(inst.id());
            require(live1 != null, "gen1 missing live session");

            awaitPromptAndBridge(live1, session1, inst.bridgeToken(), 180_000L, actionName + "-bridge1");
            LaunchTimeline tl1 = uml1.launchTimeline();
            evidence.put("gen1_cred_outcome",
                    tl1.credentialsOnlyOutcome() != null ? tl1.credentialsOnlyOutcome().name() : "null");
            evidence.put("gen1_t0_to_bridge_ready_ms", tl1.elapsedMs(LaunchTimeline.Stage.BRIDGE_READY));
            evidence.put("gen1_t0_to_shell_ready_ms", tl1.elapsedMs(LaunchTimeline.Stage.SHELL_READY));
            evidence.put("gen1_resolved_vcpus", tl1.resolvedVcpuCount());
            require(tl1.credentialsOnlyOutcome() == LaunchTimeline.CredentialsOnlyOutcome.FIRST_PROVISION,
                    "expected FIRST_PROVISION on gen1");
            require(tl1.resolvedVcpuCount() == cpuCores, "resolved vcpus mismatch on gen1");

            // Bridge auth rejection, live ping, PTY detach/reattach, and resize check
            BridgeClient bridge1 = ensureBridgeReady(uml1, inst.bridgeToken());
            require(bridge1.ping().accepted(), "bridge ping failed");
            BridgeClient rejectCheckClient = new BridgeClient(
                    new ByteArrayInputStream("ORCHESTELLA/ERR auth-failed\n".getBytes(StandardCharsets.UTF_8)),
                    new ByteArrayOutputStream());
            require(!rejectCheckClient.handshake("0".repeat(64)).accepted(),
                    "BridgeClient must reject auth-failed");
            live1.setOutputListener(null);
            String reattachEcho = runGuestCmd(live1, "echo W0206_REATTACH_OK", "__W0206_REA__", 15_000L);
            require(reattachEcho.contains("W0206_REATTACH_OK"), "reattach echo failed: " + reattachEcho);
            require(bridge1.resize(104, 32).accepted(), "bridge.resize failed");
            require(uml1.resizeTerminalHost(116, 34), "resizeTerminalHost failed");
            String ttySize = runGuestCmd(
                    live1, "printf 'TTY=%s\\n' \"$(stty size </dev/tty0)\"", "__W0206_TTY__", 15_000L);
            require(ttySize.contains("TTY=34 116"), "tty resize mismatch: " + ttySize);
            evidence.put("bridge_auth_and_resize_verified", true);
            evidence.put("tty_resized_size", "34 116");

            // PID 1, BusyBox init mode (non-OpenRC), guest CPU/mem, apk repositories & keys
            GuestCpuFacts cpuFacts = collectGuestCpuFacts(live1);
            require(cpuFacts.onlineCount != null && cpuFacts.onlineCount == cpuCores,
                    "guest online CPU count mismatch: expected=" + cpuCores + " actual=" + cpuFacts.onlineCount);
            evidence.put("guest_online_cpu_count", cpuFacts.onlineCount);
            evidence.put("guest_online_cpu_list", new org.json.JSONArray(cpuFacts.onlineCpus));
            evidence.put("guest_mem_total_mb", cpuFacts.memTotalMb);
            evidence.put("guest_cpu_limit_source",
                    deriveCpuLimitSource(cpuFacts.onlineList, cpuFacts.affinityList, cpuFacts.cpuMax));

            String baseOut = runGuestCmd(
                    live1,
                    "sh -ec '"
                            + "UNAME_R=$(uname -r); ARCH=$(uname -m); GPAGE=$(getconf PAGESIZE); "
                            + "PID1_COMM=$(cat /proc/1/comm); "
                            + "PID1_CMD=$(tr \"\\0\" \" \" </proc/1/cmdline | sed \"s/[[:space:]]*$//\"); "
                            + "ALP_REL=$(cat /etc/alpine-release); "
                            + "APK_VER=$(apk --version | head -n 1); "
                            + "HAS_MAIN=$(grep -c \"https://dl-cdn.alpinelinux.org/alpine/v3.22/main\" /etc/apk/repositories || true); "
                            + "KEY_CNT=$(ls -1 /etc/apk/keys/*.rsa.pub 2>/dev/null | wc -l); "
                            + "HAS_OPENRC=0; [ -x /sbin/openrc ] && HAS_OPENRC=1; "
                            + "LOGIN_PROMPT=$(printf \"%s@%s:%s#\" \"$(id -un)\" \"$(hostname)\" \"$PWD\"); "
                            + "printf \"%s;UNAME=%s;ARCH=%s;GPAGE=%s;PID1_COMM=%s;PID1_CMD=%s;REL=%s;APK=%s;MAIN=%s;KEYS=%s;OPENRC=%s;PROMPT=%s\\n\" "
                            + "\"ALP_BASE\" \"$UNAME_R\" \"$ARCH\" \"$GPAGE\" \"$PID1_COMM\" \"$PID1_CMD\" \"$ALP_REL\" \"$APK_VER\" \"$HAS_MAIN\" \"$KEY_CNT\" \"$HAS_OPENRC\" \"$LOGIN_PROMPT\"'",
                    "__W0206_BASE__",
                    30_000L);
            String baseLine = extractResultLine(baseOut, "ALP_BASE;");
            require(!baseLine.isEmpty(), "Alpine baseline inspection failed: " + baseOut);
            require("aarch64".equals(extractField(baseLine, "ARCH=")), "guest arch != aarch64: " + baseLine);
            require("3.22.2".equals(extractField(baseLine, "REL=")), "alpine-release != 3.22.2: " + baseLine);
            require(extractField(baseLine, "PID1_CMD=").contains("/um-command.sh"),
                    "PID 1 should be /um-command.sh: " + baseLine);
            require("0".equals(extractField(baseLine, "OPENRC=")),
                    "minirootfs unexpectedly contains /sbin/openrc: " + baseLine);
            require(Integer.parseInt(extractField(baseLine, "MAIN=")) >= 1,
                    "missing official v3.22/main repo: " + baseLine);
            require(Integer.parseInt(extractField(baseLine, "KEYS=")) >= 1,
                    "missing official /etc/apk/keys: " + baseLine);
            evidence.put("guest_uname", extractField(baseLine, "UNAME="));
            evidence.put("guest_arch", extractField(baseLine, "ARCH="));
            evidence.put("guest_page_size", Integer.parseInt(extractField(baseLine, "GPAGE=")));
            evidence.put("pid1_comm", extractField(baseLine, "PID1_COMM="));
            evidence.put("pid1_cmdline", extractField(baseLine, "PID1_CMD="));
            evidence.put("alpine_release", extractField(baseLine, "REL="));
            evidence.put("alpine_apk_version", extractField(baseLine, "APK="));
            evidence.put("official_apk_key_count", Integer.parseInt(extractField(baseLine, "KEYS=")));
            evidence.put("openrc_present", false);
            evidence.put("login_prompt", extractField(baseLine, "PROMPT="));

            // Wait for background vec0 network + resolv.conf, then run DNS + TLS preflight
            reportStage(actionName + "_dns_tls");
            String netReady = runGuestCmd(
                    live1,
                    "sh -ec '"
                            + "i=0; while [ $i -lt 30 ]; do "
                            + "  if ip route 2>/dev/null | grep -q default && [ -s /etc/resolv.conf ]; then break; fi; "
                            + "  sleep 1; i=$((i+1)); "
                            + "done; "
                            + "ip route | grep -q default; [ -s /etc/resolv.conf ]; "
                            + "SHA_LINE=$(wget -q -T 25 -O - https://dl-cdn.alpinelinux.org/alpine/v3.22/releases/aarch64/" + ALPINE_TAR + ".sha256); "
                            + "printf \"NET_TLS_OK;SHA=%s\\n\" \"$(echo \"$SHA_LINE\" | awk \"{print \\$1}\")\"'",
                    "__W0206_NET__",
                    90_000L);
            String netLine = extractResultLine(netReady, "NET_TLS_OK;");
            require(!netLine.isEmpty(), "DNS/TLS preflight failed: " + netReady);
            require(ALPINE_SHA256.equals(extractField(netLine, "SHA=")),
                    "DNS/TLS fetched sidecar sha mismatch: " + netLine);
            evidence.put("dns_and_tls_verified", true);

            // Online signed Alpine apk update & install from official v3.22/main (default signing policy, NO --allow-untrusted)
            reportStage(actionName + "_online_signed_apk");
            String onlineApkOut = runGuestCmd(
                    live1,
                    "sh -ec '"
                            + "printf \"https://dl-cdn.alpinelinux.org/alpine/v3.22/main\\n\" > /etc/apk/repositories; "
                            + "apk update </dev/null; "
                            + "apk add " + W0206_APK_TEST_PACKAGE + " </dev/null; "
                            + "CVER=$(apk info -v | grep -E \"^" + W0206_APK_TEST_PACKAGE + "-[0-9]\" | head -n 1); "
                            + "DEPS=$(apk info -R " + W0206_APK_TEST_PACKAGE + " | tr \"\\n\" \",\"); "
                            + "CEXEC=$(curl --version | head -n 1); "
                            + "CHTTP=$(curl -fsSI --max-time 25 https://dl-cdn.alpinelinux.org/alpine/v3.22/releases/aarch64/" + ALPINE_TAR + ".sha256 | head -n 1 | tr -d \"\\r\"); "
                            + "printf \"APK_ONLINE_OK;CVER=%s;DEPS=%s;CEXEC=%s;CHTTP=%s\\n\" \"$CVER\" \"$DEPS\" \"$CEXEC\" \"$CHTTP\"'",
                    "__W0206_APK_ON__",
                    300_000L);
            String onlineLine = extractResultLine(onlineApkOut, "APK_ONLINE_OK;");
            require(!onlineLine.isEmpty(), "Online signed Alpine apk install failed: " + onlineApkOut);
            expectedCurlVer = extractField(onlineLine, "CVER=");
            String cexec = extractField(onlineLine, "CEXEC=");
            String chttp = extractField(onlineLine, "CHTTP=");
            require(expectedCurlVer.startsWith("curl-"), "unexpected installed curl version: " + onlineLine);
            require(cexec.contains("curl "), "curl --version execution failed: " + onlineLine);
            require(chttp.contains("200"), "curl TLS HTTP check failed: " + onlineLine);
            evidence.put("online_apk_repo", "https://dl-cdn.alpinelinux.org/alpine/v3.22/main");
            evidence.put("online_apk_default_signature_policy", true);
            evidence.put("online_apk_installed_pkg", expectedCurlVer);
            evidence.put("online_apk_deps", extractField(onlineLine, "DEPS="));
            evidence.put("online_apk_exec_output", cexec);
            evidence.put("online_apk_tls_http_status", chttp);

            // Offline signed apk fixture verification + bad/untrusted signature rejection
            reportStage(actionName + "_offline_signed_apk");
            runW0206OfflineSignedApkCheck(live1, apkFixturesDir, fixtureLock, evidence);

            // Create persistence artifacts: uid/gid (1000:1000, 1001:1001), hard link, data file SHA-256
            reportStage(actionName + "_persist_write");
            String persistWrite = runGuestCmd(
                    live1,
                    "sh -ec '"
                            + "printf \"%s\\n\" \"" + persistPayload + "\" > /root/w0206-persist.txt; "
                            + "printf \"uid1000\\n\" > /root/w0206-uid1000.txt; chown 1000:1000 /root/w0206-uid1000.txt; "
                            + "printf \"uid1001\\n\" > /root/w0206-uid1001.txt; chown 1001:1001 /root/w0206-uid1001.txt; "
                            + "printf \"hardlink-data\\n\" > /root/w0206-hlink-a; ln /root/w0206-hlink-a /root/w0206-hlink-b; "
                            + "sync; "
                            + "PSHA=$(sha256sum /root/w0206-persist.txt | awk \"{print \\$1}\"); "
                            + "INO_A=$(stat -c %i /root/w0206-hlink-a); INO_B=$(stat -c %i /root/w0206-hlink-b); "
                            + "NLINK=$(stat -c %h /root/w0206-hlink-a); "
                            + "test \"$INO_A\" = \"$INO_B\"; test \"$NLINK\" = 2; "
                            + "U1=$(stat -c %u:%g /root/w0206-uid1000.txt); U2=$(stat -c %u:%g /root/w0206-uid1001.txt); "
                            + "test \"$U1\" = 1000:1000; test \"$U2\" = 1001:1001; "
                            + "printf \"PERSIST_W_OK;PSHA=%s;INO=%s;NLINK=%s\\n\" \"$PSHA\" \"$INO_A\" \"$NLINK\"'",
                    "__W0206_PW__",
                    30_000L);
            String pwLine = extractResultLine(persistWrite, "PERSIST_W_OK;");
            require(!pwLine.isEmpty(), "persist write failed: " + persistWrite);
            expectedPersistSha = extractField(pwLine, "PSHA=");
            expectedHlinkInode = extractField(pwLine, "INO=");
            evidence.put("persist_data_sha256", expectedPersistSha);
            evidence.put("persist_hardlink_inode", expectedHlinkInode);

            // Clean stop gen1
            RuntimeProcessSupervisor.StopResult stop1 = stopAnySession(session1);
            ExecutionSessionRegistry.unregister(inst.id(), session1);
            session1 = null;
            require(stop1 == RuntimeProcessSupervisor.StopResult.CONFIRMED
                            || stop1 == RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED,
                    "gen1 stop unconfirmed: " + stop1);
            evidence.put("gen1_stop_result", stop1.name());
        } finally {
            cleanupSessionSafely(session1, store, controller, inst.id(), gen1, null);
        }

        // ---- Generation 2: Seedless ASSEMBLED_REBOOT verifying uid/gid, hardlink, data, curl ----
        reportStage(actionName + "_gen2_reboot");
        Files.deleteIfExists(alpineTarPath);
        InstanceLifecycle.Instance reloaded = store.load(inst.id());
        String gen2 = InstanceLaunchGuard.begin(reloaded.id());
        require(gen2 != null, "gen2 guard busy");
        ExecutionSession session2 = null;
        try {
            InstanceLaunchSequence.beforeLaunch(
                    controller, reloaded, InstanceLifecycle.ConcurrencyPolicy.SINGLE_RUNNING_INSTANCE);
            Path rtDir2 = Files.createDirectories(rtRoot.resolve(reloaded.id()));
            session2 = new UmlInstanceLauncher(target, store).launch(
                    paramsForAlpine(reloaded, distroInputsDir, rtDir2));
            require(session2 instanceof UmlInstanceLauncher.Session, "gen2 expected UML session");
            UmlInstanceLauncher.Session uml2 = (UmlInstanceLauncher.Session) session2;
            ExecutionSessionRegistry.LiveSession live2 = ExecutionSessionRegistry.getLiveSession(reloaded.id());
            require(live2 != null, "gen2 missing live session");

            awaitPromptAndBridge(live2, session2, reloaded.bridgeToken(), ALPINE_PROMPT_TIMEOUT_MS,
                    actionName + "-bridge2");
            LaunchTimeline tl2 = uml2.launchTimeline();
            require(tl2.credentialsOnlyOutcome() == LaunchTimeline.CredentialsOnlyOutcome.HIT,
                    "gen2 expected CredentialsOnlyOutcome.HIT, got " + tl2.credentialsOnlyOutcome());
            evidence.put("gen2_cred_outcome", tl2.credentialsOnlyOutcome().name());
            evidence.put("gen2_t0_to_shell_ready_ms", tl2.elapsedMs(LaunchTimeline.Stage.SHELL_READY));

            String rbCheck = runGuestCmd(
                    live2,
                    "sh -ec '"
                            + "PSHA=$(sha256sum /root/w0206-persist.txt | awk \"{print \\$1}\"); "
                            + "U1=$(stat -c %u:%g /root/w0206-uid1000.txt); U2=$(stat -c %u:%g /root/w0206-uid1001.txt); "
                            + "INO_A=$(stat -c %i /root/w0206-hlink-a); INO_B=$(stat -c %i /root/w0206-hlink-b); "
                            + "NLINK=$(stat -c %h /root/w0206-hlink-a); "
                            + "CVER=$(apk info -v | grep -E \"^" + W0206_APK_TEST_PACKAGE + "-[0-9]\" | head -n 1); "
                            + "curl --version >/dev/null; "
                            + "test \"$U1\" = 1000:1000; test \"$U2\" = 1001:1001; "
                            + "test \"$INO_A\" = \"$INO_B\"; test \"$NLINK\" = 2; "
                            + "printf \"RB_OK;PSHA=%s;INO=%s;NLINK=%s;CVER=%s\\n\" \"$PSHA\" \"$INO_A\" \"$NLINK\" \"$CVER\"'",
                    "__W0206_RB__",
                    30_000L);
            String rbLine = extractResultLine(rbCheck, "RB_OK;");
            require(!rbLine.isEmpty(), "gen2 persistence check failed: " + rbCheck);
            require(expectedPersistSha.equals(extractField(rbLine, "PSHA=")), "gen2 persist sha mismatch: " + rbLine);
            require(expectedHlinkInode.equals(extractField(rbLine, "INO=")), "gen2 hardlink inode mismatch: " + rbLine);
            require(expectedCurlVer.equals(extractField(rbLine, "CVER=")), "gen2 curl version mismatch: " + rbLine);
            evidence.put("gen2_persistence_verified", true);

            RuntimeProcessSupervisor.StopResult stop2 = stopAnySession(session2);
            ExecutionSessionRegistry.unregister(reloaded.id(), session2);
            session2 = null;
            require(stop2 == RuntimeProcessSupervisor.StopResult.CONFIRMED
                            || stop2 == RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED,
                    "gen2 stop unconfirmed: " + stop2);
            evidence.put("gen2_stop_result", stop2.name());
        } finally {
            cleanupSessionSafely(session2, store, controller, reloaded.id(), gen2, null);
        }

        // ---- Cross-profile refusal & disk preservation ----
        reportStage(actionName + "_cross_profile_guard");
        Path mainVol = store.load(inst.id()).rootVolume();
        long volSizeBefore = Files.size(mainVol);
        String volShaBefore = sha256File(mainVol);
        boolean crossProfileRefused = false;
        String crossProfileDetail = "";
        ExecutionSession unexpectedCrossSession = null;
        try {
            InstanceStrategyLauncher.LaunchParameters badParams = new InstanceStrategyLauncher.LaunchParameters(
                    inst.id(), inst.bridgeToken(), ALPINE_TAR, mainVol.toString(),
                    rtRoot.resolve("cross-" + inst.id()).toString(), distroInputsDir.toString(),
                    inst.guestPassword(), inst.hardwareConfig(), null, null, null, inst.hostname(),
                    inst.defaultUser(), inst.hasSudo(), null, oppositeProfileId);
            unexpectedCrossSession = new UmlInstanceLauncher(target, store).launch(badParams);
        } catch (UmlInstanceLauncher.UmlLaunchAdmissionException expected) {
            crossProfileDetail = sanitizeDetail(expected.getMessage());
            crossProfileRefused = crossProfileDetail != null
                    && crossProfileDetail.contains("Conflicting kernelProfile");
        } finally {
            if (unexpectedCrossSession != null) {
                stopAnySession(unexpectedCrossSession);
                ExecutionSessionRegistry.unregister(inst.id(), unexpectedCrossSession);
            }
        }
        require(crossProfileRefused,
                "Cross-profile launch (" + profileId + " -> " + oppositeProfileId
                        + ") must be refused with Conflicting kernelProfile, got: " + crossProfileDetail);
        require(Files.size(mainVol) == volSizeBefore && volShaBefore.equals(sha256File(mainVol)),
                "Cross-profile refusal altered original ext4 volume");
        evidence.put("cross_profile_refused", true);
        evidence.put("cross_profile_refusal_detail", crossProfileDetail);
        evidence.put("cross_profile_disk_unchanged", true);

        // ---- SAF export / import & independent seedless boot ----
        reportStage(actionName + "_saf_restore");
        Path safRoot = Files.createDirectories(probeRoot.resolve("saf"));
        Path archiveZip = safRoot.resolve("alpine-" + profileId + ".zip");
        Path restoredVol = safRoot.resolve("restored-" + UUID.randomUUID() + ".raw");
        InstanceLifecycle.Instance restored;
        try {
            try (OutputStream archiveOut = new java.io.BufferedOutputStream(Files.newOutputStream(archiveZip))) {
                controller.exportToArchive(inst.id(), archiveOut);
            }
            try (InputStream archiveIn = new java.io.BufferedInputStream(Files.newInputStream(archiveZip))) {
                restored = controller.importFromArchive(archiveIn, restoredVol, null);
            }
        } finally {
            Files.deleteIfExists(archiveZip);
        }
        InstanceLifecycle.Instance mainInst = store.load(inst.id());
        require("alpine".equals(restored.distro().id()), "SAF restored distro != alpine");
        require("3.22.2".equals(restored.distro().version()), "SAF restored version != 3.22.2");
        require(restored.executionIdentity().equals(mainInst.executionIdentity()), "SAF altered executionIdentity");
        require(java.util.Objects.equals(restored.kernelProfile(), mainInst.kernelProfile()),
                "SAF altered kernelProfile");
        evidence.put("saf_metadata_preserved", true);

        String rgen = InstanceLaunchGuard.begin(restored.id());
        require(rgen != null, "saf restore guard busy");
        ExecutionSession rSession = null;
        try {
            InstanceLaunchSequence.beforeLaunch(
                    controller, restored, InstanceLifecycle.ConcurrencyPolicy.SINGLE_RUNNING_INSTANCE);
            Path rRtDir = Files.createDirectories(safRoot.resolve("runtime").resolve(restored.id()));
            rSession = new UmlInstanceLauncher(target, store).launch(
                    paramsForAlpine(restored, distroInputsDir, rRtDir));
            require(rSession instanceof UmlInstanceLauncher.Session, "SAF restored expected UML session");
            UmlInstanceLauncher.Session rUml = (UmlInstanceLauncher.Session) rSession;
            ExecutionSessionRegistry.LiveSession rLive = ExecutionSessionRegistry.getLiveSession(restored.id());
            require(rLive != null, "SAF restored missing live session");
            awaitPromptAndBridge(rLive, rSession, restored.bridgeToken(), ALPINE_PROMPT_TIMEOUT_MS,
                    actionName + "-saf-bridge");
            require(rUml.launchTimeline().credentialsOnlyOutcome() == LaunchTimeline.CredentialsOnlyOutcome.HIT,
                    "SAF restored expected CredentialsOnlyOutcome.HIT");
            String safCheck = runGuestCmd(
                    rLive,
                    "sh -ec '"
                            + "PSHA=$(sha256sum /root/w0206-persist.txt | awk \"{print \\$1}\"); "
                            + "U1=$(stat -c %u:%g /root/w0206-uid1000.txt); U2=$(stat -c %u:%g /root/w0206-uid1001.txt); "
                            + "INO_A=$(stat -c %i /root/w0206-hlink-a); INO_B=$(stat -c %i /root/w0206-hlink-b); "
                            + "NLINK=$(stat -c %h /root/w0206-hlink-a); "
                            + "CVER=$(apk info -v | grep -E \"^" + W0206_APK_TEST_PACKAGE + "-[0-9]\" | head -n 1); "
                            + "curl --version >/dev/null; "
                            + "test \"$U1\" = 1000:1000; test \"$U2\" = 1001:1001; "
                            + "test \"$INO_A\" = \"$INO_B\"; test \"$NLINK\" = 2; "
                            + "printf \"SAF_OK;PSHA=%s;CVER=%s\\n\" \"$PSHA\" \"$CVER\"'",
                    "__W0206_SAF__",
                    30_000L);
            String safLine = extractResultLine(safCheck, "SAF_OK;");
            require(!safLine.isEmpty(), "SAF restored verification failed: " + safCheck);
            require(expectedPersistSha.equals(extractField(safLine, "PSHA=")), "SAF persist sha mismatch");
            require(expectedCurlVer.equals(extractField(safLine, "CVER=")), "SAF curl version mismatch");
            evidence.put("saf_restored_boot_verified", true);

            RuntimeProcessSupervisor.StopResult rStop = stopAnySession(rSession);
            ExecutionSessionRegistry.unregister(restored.id(), rSession);
            rSession = null;
            require(rStop == RuntimeProcessSupervisor.StopResult.CONFIRMED
                            || rStop == RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED,
                    "SAF restored stop unconfirmed");
        } finally {
            cleanupSessionSafely(rSession, store, controller, restored.id(), rgen, null);
        }
        controller.delete(restored.id());

        // ---- Legacy Schema 0 Alpine fast upgrade boot verification ----
        if (profile == UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64) {
            reportStage(actionName + "_legacy_upgrade_boot");
            Path legacyRoot = Files.createDirectories(probeRoot.resolve("legacy-upgrade"));
            Path legacyStoreDir = Files.createDirectories(legacyRoot.resolve("instances"));
            Path legacyVol = legacyRoot.resolve("legacy-alpine-fast.raw");
            Files.copy(mainVol, legacyVol, StandardCopyOption.REPLACE_EXISTING);
            String legacyId = UUID.randomUUID().toString();
            String legacyProps = "id=" + legacyId + "\n"
                    + "distroId=alpine\n"
                    + "distroVersion=3.22.2\n"
                    + "runtimeClass=FULL_LINUX\n"
                    + "state=STOPPED\n"
                    + "rootVolume=" + legacyVol.toAbsolutePath().toString().replace("\\", "\\\\") + "\n"
                    + "bridgeToken=" + "b".repeat(64) + "\n"
                    + "cpuCores=1\n"
                    + "ramMegabytes=512\n"
                    + "diskCapacityBytes=" + StorageContract.DEFAULT_ROOT_VOLUME_BYTES + "\n"
                    + "gpuAccelerationEnabled=false\n"
                    + "defaultUser=root\n"
                    + "hasSudo=false\n"
                    + "hostname=legacy-alp-fast\n"
                    + "createdAtMillis=1700000000000\n"
                    + "updatedAtMillis=1700000000000\n";
            Files.write(
                    legacyStoreDir.resolve(legacyId + ".properties"),
                    legacyProps.getBytes(StandardCharsets.UTF_8));

            InstanceLifecycle.FileStore legacyStore = new InstanceLifecycle.FileStore(legacyStoreDir);
            InstanceLifecycle.Controller legacyCtrl = new InstanceLifecycle.Controller(legacyStore, Clock.systemUTC());
            InstanceLifecycle.Instance legacyInst = legacyStore.load(legacyId);
            require(legacyInst.kernelProfile() == null, "legacy Schema 0 should have null kernelProfile");
            require(legacyInst.executionIdentity().strategy().isAbsent(),
                    "legacy Schema 0 should have ABSENT_LEGACY strategy");

            // Schema 0 legacy Alpine fast volume must refuse explicit full-smp-arm64 override
            boolean legacyCrossRefused = false;
            ExecutionSession unexpectedLegacyCross = null;
            try {
                InstanceStrategyLauncher.LaunchParameters badLegacyParams =
                        new InstanceStrategyLauncher.LaunchParameters(
                                legacyInst.id(), legacyInst.bridgeToken(), ALPINE_TAR, legacyVol.toString(),
                                legacyRoot.resolve("cross-rt").toString(), distroInputsDir.toString(),
                                legacyInst.guestPassword(), legacyInst.hardwareConfig(), null, null, null,
                                legacyInst.hostname(), legacyInst.defaultUser(), legacyInst.hasSudo(), null,
                                "full-smp-arm64");
                unexpectedLegacyCross = new UmlInstanceLauncher(target, legacyStore).launch(badLegacyParams);
            } catch (UmlInstanceLauncher.UmlLaunchAdmissionException expected) {
                legacyCrossRefused = expected.getMessage() != null
                        && expected.getMessage().contains("fast-up-arm64");
            } finally {
                if (unexpectedLegacyCross != null) {
                    stopAnySession(unexpectedLegacyCross);
                    ExecutionSessionRegistry.unregister(legacyInst.id(), unexpectedLegacyCross);
                }
            }
            require(legacyCrossRefused, "Legacy Schema 0 Alpine fast must refuse full-smp-arm64 override");
            evidence.put("legacy_schema0_cross_profile_refused", true);

            String lgen = InstanceLaunchGuard.begin(legacyInst.id());
            require(lgen != null, "legacy guard busy");
            ExecutionSession lSession = null;
            try {
                InstanceLaunchSequence.beforeLaunch(
                        legacyCtrl, legacyInst, InstanceLifecycle.ConcurrencyPolicy.SINGLE_RUNNING_INSTANCE);
                Path lRtDir = Files.createDirectories(legacyRoot.resolve("runtime"));
                lSession = new UmlInstanceLauncher(target, legacyStore).launch(
                        paramsForAlpine(legacyInst, distroInputsDir, lRtDir));
                require(lSession instanceof UmlInstanceLauncher.Session, "legacy boot expected UML session");
                UmlInstanceLauncher.Session lUml = (UmlInstanceLauncher.Session) lSession;
                ExecutionSessionRegistry.LiveSession lLive = ExecutionSessionRegistry.getLiveSession(legacyInst.id());
                require(lLive != null, "legacy missing live session");
                awaitPromptAndBridge(lLive, lSession, legacyInst.bridgeToken(), ALPINE_PROMPT_TIMEOUT_MS,
                        actionName + "-legacy-bridge");
                require(lUml.launchTimeline().credentialsOnlyOutcome() == LaunchTimeline.CredentialsOnlyOutcome.HIT,
                        "legacy boot expected CredentialsOnlyOutcome.HIT");
                require(lUml.launchTimeline().resolvedVcpuCount() == 1,
                        "legacy Schema 0 Alpine fast must resolve 1 vCPU");
                String lCheck = runGuestCmd(
                        lLive,
                        "sh -ec '"
                                + "PSHA=$(sha256sum /root/w0206-persist.txt | awk \"{print \\$1}\"); "
                                + "CVER=$(apk info -v | grep -E \"^" + W0206_APK_TEST_PACKAGE + "-[0-9]\" | head -n 1); "
                                + "printf \"%s;PSHA=%s;CVER=%s\\n\" \"LEG_OK\" \"$PSHA\" \"$CVER\"'",
                        "__W0206_LEG__",
                        30_000L);
                String legLine = extractResultLine(lCheck, "LEG_OK;");
                require(!legLine.isEmpty(), "legacy upgrade boot check failed: " + lCheck);
                require(expectedPersistSha.equals(extractField(legLine, "PSHA=")),
                        "legacy persist sha mismatch: expected=" + expectedPersistSha + " line=" + legLine);
                require(expectedCurlVer.equals(extractField(legLine, "CVER=")),
                        "legacy curl version mismatch: expected=" + expectedCurlVer + " line=" + legLine);
                evidence.put("legacy_schema0_fast_upgrade_boot_verified", true);

                RuntimeProcessSupervisor.StopResult lStop = stopAnySession(lSession);
                ExecutionSessionRegistry.unregister(legacyInst.id(), lSession);
                lSession = null;
                require(lStop == RuntimeProcessSupervisor.StopResult.CONFIRMED
                                || lStop == RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED,
                        "legacy stop unconfirmed");
            } finally {
                cleanupSessionSafely(lSession, legacyStore, legacyCtrl, legacyInst.id(), lgen, null);
            }
        }

        assertZeroState(inst.id(), mainVol);
        w0206WriteEvidence(target, actionName, evidence);
        out.putString("w0105_summary", actionName + "_ok");
        } finally {
            // Always restore verified Alpine seed and sweep temporary raw volumes even on failure.
            try {
                stageAlpineIfMissing(target, alpineTarPath);
            } catch (Throwable ignored) {
            }
            deleteTreeBestEffort(probeRoot);
        }
    }

    private void runW0206OfflineSignedApkCheck(
            ExecutionSessionRegistry.LiveSession live,
            Path apkFixturesDir,
            org.json.JSONObject fixtureLock,
            org.json.JSONObject evidence) throws Exception {
        String keyName = fixtureLock.getString("trusted_key_name");
        String pkgName = fixtureLock.getString("package_name");
        String pkgVer = fixtureLock.getString("package_version");
        String probeBin = fixtureLock.getString("probe_binary");
        String expectedProbeOut = fixtureLock.getString("probe_expected_output");

        String initRes = runGuestCmd(
                live,
                "rm -rf /tmp/w0206-apk-fix && mkdir -p /tmp/w0206-apk-fix/keys /tmp/w0206-apk-fix/repo/aarch64 /tmp/w0206-apk-fix/bad && echo INIT_OK",
                "__W0206_FIX_INIT__",
                20_000L);
        require(initRes.contains("INIT_OK"), "failed initializing /tmp/w0206-apk-fix: " + initRes);
        org.json.JSONObject lockFiles = fixtureLock.getJSONObject("files");
        int fileIdx = 0;
        for (java.util.Iterator<String> it = lockFiles.keys(); it.hasNext(); ) {
            String rel = it.next();
            fileIdx++;
            byte[] raw = Files.readAllBytes(apkFixturesDir.resolve(rel));
            String b64 = android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP);
            String tmpB64 = "/tmp/w0206-apk-fix/.f" + fileIdx + ".b64";
            String clr = runGuestCmd(live, ": > " + tmpB64 + " && echo C_OK", "__W0206_C_" + fileIdx + "__", 15_000L);
            require(clr.contains("C_OK"), "failed clearing temp b64: " + clr);
            int chunkIdx = 0;
            for (int off = 0; off < b64.length(); off += 512) {
                chunkIdx++;
                String part = b64.substring(off, Math.min(b64.length(), off + 512));
                String chOut = runGuestCmd(
                        live,
                        "printf '%s' '" + part + "' >> " + tmpB64 + " && echo P_OK",
                        "__W0206_P_" + fileIdx + "_" + chunkIdx + "__",
                        15_000L);
                require(chOut.contains("P_OK"), "failed writing b64 chunk " + rel + "#" + chunkIdx);
            }
            String decOut = runGuestCmd(
                    live,
                    "base64 -d " + tmpB64 + " > \"/tmp/w0206-apk-fix/" + rel + "\" && rm -f " + tmpB64 + " && echo D_OK",
                    "__W0206_D_" + fileIdx + "__",
                    15_000L);
            require(decOut.contains("D_OK"), "failed decoding fixture file " + rel + ": " + decOut);
        }
        String stageRes = runGuestCmd(
                live,
                "printf '/tmp/w0206-apk-fix/repo\\n' > /tmp/w0206-apk-fix/repositories && echo FIX_STAGED",
                "__W0206_FIX_STAGE__",
                15_000L);
        require(stageRes.contains("FIX_STAGED"), "failed finalizing offline apk fixture: " + stageRes);

        // Positive: install valid signed package from signed local APKINDEX WITHOUT --allow-untrusted
        String posOut = runGuestCmd(
                live,
                "sh -ec '"
                        + "apk --no-network --no-cache --repositories-file /tmp/w0206-apk-fix/repositories "
                        + "--keys-dir /tmp/w0206-apk-fix/keys add " + pkgName + " </dev/null; "
                        + "POUT=$(" + probeBin + "); "
                        + "PVER=$(apk info -v | grep -E \"^" + pkgName + "-[0-9]\" | head -n 1); "
                        + "printf \"OFF_POS_OK;POUT=%s;PVER=%s\\n\" \"$POUT\" \"$PVER\"'",
                "__W0206_OFF_POS__",
                30_000L);
        String posLine = extractResultLine(posOut, "OFF_POS_OK;");
        require(!posLine.isEmpty(), "offline signed apk install failed: " + posOut);
        require(expectedProbeOut.equals(extractField(posLine, "POUT=")),
                "offline signed apk probe output mismatch: " + posLine);
        require((pkgName + "-" + pkgVer).equals(extractField(posLine, "PVER=")),
                "offline signed apk version mismatch: " + posLine);

        // Negative 1 (tampered bad signature) & Negative 2 (untrusted key) & verify neither installed
        String negOut = runGuestCmd(
                live,
                "sh -c '"
                        + "TAMPER_OUT=$(apk --no-network --no-cache --repositories-file /dev/null "
                        + "--keys-dir /tmp/w0206-apk-fix/keys add /tmp/w0206-apk-fix/bad/" + pkgName + "-tampered-" + pkgVer + ".apk 2>&1); "
                        + "TAMPER_RC=$?; "
                        + "UNTRUST_OUT=$(apk --no-network --no-cache --repositories-file /dev/null "
                        + "--keys-dir /tmp/w0206-apk-fix/keys add /tmp/w0206-apk-fix/bad/" + pkgName + "-untrusted-" + pkgVer + ".apk 2>&1); "
                        + "UNTRUST_RC=$?; "
                        + "T_NOT_INST=0; apk info -e " + pkgName + "-tampered >/dev/null 2>&1 || T_NOT_INST=1; "
                        + "U_NOT_INST=0; apk info -e " + pkgName + "-untrusted >/dev/null 2>&1 || U_NOT_INST=1; "
                        + "apk --no-network --repositories-file /dev/null del " + pkgName + " >/dev/null 2>&1 || :; "
                        + "rm -rf /tmp/w0206-apk-fix; "
                        + "T_BAD=0; echo \"$TAMPER_OUT\" | grep -qi \"BAD signature\" && T_BAD=1; "
                        + "U_BAD=0; echo \"$UNTRUST_OUT\" | grep -qi \"UNTRUSTED signature\" && U_BAD=1; "
                        + "printf \"%s;TRC=%s;TBAD=%s;TNI=%s;URC=%s;UBAD=%s;UNI=%s\\n\" \"OFF_NEG_OK\" \"$TAMPER_RC\" \"$T_BAD\" \"$T_NOT_INST\" \"$UNTRUST_RC\" \"$U_BAD\" \"$U_NOT_INST\"'",
                "__W0206_OFF_NEG__",
                30_000L);
        String negLine = extractResultLine(negOut, "OFF_NEG_OK;");
        require(!negLine.isEmpty(), "offline bad-signature check failed: " + negOut);
        int tamperRc = Integer.parseInt(extractField(negLine, "TRC="));
        int untrustRc = Integer.parseInt(extractField(negLine, "URC="));
        require(tamperRc != 0 && "1".equals(extractField(negLine, "TBAD="))
                        && "1".equals(extractField(negLine, "TNI=")),
                "tampered apk was not rejected with BAD signature / absent from db: " + negOut);
        require(untrustRc != 0 && "1".equals(extractField(negLine, "UBAD="))
                        && "1".equals(extractField(negLine, "UNI=")),
                "untrusted apk was not rejected with UNTRUSTED signature / absent from db: " + negOut);

        evidence.put("offline_signed_apk_installed_and_executed", true);
        evidence.put("offline_signed_apk_key_name", keyName);
        evidence.put("offline_signed_apk_pkg", pkgName + "-" + pkgVer);
        evidence.put("offline_tampered_apk_rejected_rc", tamperRc);
        evidence.put("offline_untrusted_apk_rejected_rc", untrustRc);
    }

    /**
     * W02·06 fault, capability disambiguation, and cross-distro compatibility verification.
     */
    private void runW0206AlpineFaultAndCompat(Context target, Bundle out) throws Exception {
        reportStage("w0206_alpine_fault_and_compat");
        org.json.JSONObject evidence = new org.json.JSONObject();
        w0204LiveEvidence = evidence;
        Path filesDir = target.getFilesDir().toPath();
        Path probeRoot = filesDir.resolve("w0206-faults");
        deleteTreeBestEffort(probeRoot);
        Files.createDirectories(probeRoot);
        try {
            // 1. Package manager capability & Android APK vs Alpine apk disambiguation
            UmlDistroCapabilityCatalog.PackageManagerSpec pm =
                    UmlDistroCapabilityCatalog.packageManagerSpecFor("alpine");
            require(pm != null && "alpine-apk".equals(pm.id())
                            && "apk".equals(pm.commandName())
                            && pm.displayLabel().contains("Alpine apk")
                            && !pm.displayLabel().contains("Android APK")
                            && "https://dl-cdn.alpinelinux.org/alpine/v3.22/main".equals(pm.expectedPrimaryRepository())
                            && pm.defaultSignatureVerificationRequired(),
                    "unexpected Alpine PackageManagerSpec: " + pm);
            evidence.put("alpine_package_manager_id", pm.id());
            evidence.put("alpine_package_manager_label", pm.displayLabel());
            evidence.put("alpine_expected_main_repo", pm.expectedPrimaryRepository());

            // 2. Honest GuestFeatureSessionPolicy (no OpenRC/Docker leaked on Alpine UML fast/full)
            require(GuestFeatureSessionPolicy.supportedProfilesFor(
                            FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                            "alpine", "fast-up-arm64", true).isEmpty(),
                    "Alpine fast-up-arm64 must expose empty feature set");
            require(GuestFeatureSessionPolicy.supportedProfilesFor(
                            FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                            "alpine", "full-smp-arm64", true).isEmpty(),
                    "Alpine full-smp-arm64 must expose empty feature set");
            evidence.put("alpine_honest_feature_policy_empty", true);

            // 3. Cross-distro creatability projection regression check (Debian 13 & Ubuntu 24.04 intact)
            DistroCreatabilityProjection.CreatableDistroStatus alpFast =
                    DistroCreatabilityProjection.evaluateForStrategy(
                            FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL, "alpine", filesDir,
                            true, BuildConfig.UML_ROOTFS_DOWNLOAD_ENABLED,
                            DistroCatalogRegistry.getInstance(),
                            UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
            DistroCreatabilityProjection.CreatableDistroStatus alpFull =
                    DistroCreatabilityProjection.evaluateForStrategy(
                            FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL, "alpine", filesDir,
                            true, BuildConfig.UML_ROOTFS_DOWNLOAD_ENABLED,
                            DistroCatalogRegistry.getInstance(),
                            UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
            DistroCreatabilityProjection.CreatableDistroStatus debFull =
                    DistroCreatabilityProjection.evaluateForStrategy(
                            FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL, "debian", filesDir,
                            true, BuildConfig.UML_ROOTFS_DOWNLOAD_ENABLED,
                            DistroCatalogRegistry.getInstance(),
                            UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
            DistroCreatabilityProjection.CreatableDistroStatus ubuFull =
                    DistroCreatabilityProjection.evaluateForStrategy(
                            FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL, "ubuntu", filesDir,
                            true, BuildConfig.UML_ROOTFS_DOWNLOAD_ENABLED,
                            DistroCatalogRegistry.getInstance(),
                            UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
            DistroCreatabilityProjection.CreatableDistroStatus ubuFast =
                    DistroCreatabilityProjection.evaluateForStrategy(
                            FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL, "ubuntu", filesDir,
                            true, BuildConfig.UML_ROOTFS_DOWNLOAD_ENABLED,
                            DistroCatalogRegistry.getInstance(),
                            UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
            require(alpFast.getCreatable() && alpFull.getCreatable(), "Alpine must be creatable on fast & full");
            require(debFull.getCreatable() && ubuFull.getCreatable(), "Debian/Ubuntu full projection regressed");
            require(!ubuFast.getCreatable(), "Ubuntu must remain refused on fast-up-arm64");
            evidence.put("cross_distro_projection_verified", true);

            // 4. Reject insecure Alpine apk mirror directive (--allow-untrusted)
            boolean insecureMirrorRefused = false;
            try {
                new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                        null, null, null, false, "repositories",
                        "https://dl-cdn.alpinelinux.org/alpine/v3.22/main --allow-untrusted\n"
                                .getBytes(StandardCharsets.UTF_8));
            } catch (IllegalArgumentException expected) {
                insecureMirrorRefused = true;
            }
            require(insecureMirrorRefused, "GuestProvisionSpec must reject --allow-untrusted");
            evidence.put("insecure_apk_mirror_refused", true);

            // 5. Reject Alpine full-smp with 1 vCPU (W02·03 MIN_SMP_VCPUS=2 contract)
            boolean smpOneVcpuRefused = false;
            try {
                UmlLaunchSpec.resolveVcpus(true, 1);
            } catch (IllegalArgumentException expected) {
                smpOneVcpuRefused = true;
            }
            require(smpOneVcpuRefused, "full-smp-arm64 must refuse 1 vCPU");
            evidence.put("full_smp_min_vcpu_2_enforced", true);

            // 6. QEMU Alpine compatibility regression check
            reportStage("w0206_compat_qemu_alpine");
            runQemuAlpineRegression(target, probeRoot);
            evidence.put("compat_qemu_alpine", true);

            w0206WriteEvidence(target, "w0206_alpine_fault_and_compat", evidence);
            out.putString("w0105_summary", "w0206_alpine_fault_and_compat_ok");
        } finally {
            deleteTreeBestEffort(probeRoot);
        }
    }

    private static void clickDocker(UiDeviceRef ui, String action) {
        W0204UiDriver.clickInPanel(ui.device, W0204_DOCKER_PANEL, action, W0204_UI_TIMEOUT_MS);
        if (action.equals("安装") || action.equals("重试安装") || action.equals("停止")) {
            String confirm = action.equals("停止") ? "停止" : "安装";
            W0204UiDriver.requireNode(ui.device, By.desc(confirm + " Docker Engine"), W0204_UI_TIMEOUT_MS);
            W0204UiDriver.click(ui.device, confirm, W0204_UI_TIMEOUT_MS);
        }
    }

    private static W0204FlutterEvidence awaitDocker(UiDeviceRef ui, long timeoutMs, State... expected) {
        Set<State> accepted = Set.of(expected);
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        List<String> last = List.of();
        boolean progressed = false;
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                last = W0204UiDriver.panelLabels(ui.device, W0204_DOCKER_PANEL);
                W0204FlutterEvidence current = W0204FlutterEvidence.read(last);
                if (accepted.contains(current.state())) return current;
                if (current.state() == State.UNSUPPORTED || (progressed && current.state() == State.FAILED)) {
                    throw new AssertionError("Docker did not reach " + accepted + ": " + current.status());
                }
                if (!last.isEmpty() && current.state() != State.FAILED) progressed = true;
            } catch (StaleObjectException stale) {
                // A refresh can replace every node in the card.
            }
            SystemClock.sleep(1_000L);
        }
        throw new AssertionError("Docker timed out awaiting " + accepted + ", last card: " + last);
    }

    /** Re-authenticates the bridge only when the session is not already ready. */
    private static BridgeClient ensureBridgeReady(ExecutionSession session, String token)
            throws IOException {
        BridgeClient bridge = session.bridgeClient();
        require(bridge != null, "bridge-null");
        if (bridge.isReady()) {
            return bridge;
        }
        return authenticateBridge(session, token);
    }

    private void runFaultAndCompat(Context target, Bundle out) throws Exception {
        reportStage("fault_and_compat_init");
        Path filesDir = target.getFilesDir().toPath();
        Path probeRoot = filesDir.resolve("w0105-faults");
        deleteTreeBestEffort(probeRoot);
        Files.createDirectories(probeRoot);
        try {
            // 1. Legacy Schema 0 zero-write read & SAF read-only export/import copy
            reportStage("fault_legacy_schema_and_saf");
            Path schemaDir = Files.createDirectories(probeRoot.resolve("schema0-instances"));
            String legacyId = UUID.randomUUID().toString();
            Path legacyProps = schemaDir.resolve(legacyId + ".properties");
            Path legacyVol = probeRoot.resolve("legacy-schema0.raw");
            Files.write(legacyVol, "LEGACY_RAW_VOL_OK".getBytes(StandardCharsets.UTF_8));
            String legacyContent = "id=" + legacyId + "\n"
                    + "distroId=alpine\n"
                    + "distroVersion=3.22.2\n"
                    + "rootVolume=" + legacyVol.toAbsolutePath() + "\n"
                    + "bridgeToken=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\n"
                    + "runtimeClass=FULL_LINUX\n"
                    + "state=STOPPED\n"
                    + "createdAtMillis=1700000000000\n"
                    + "updatedAtMillis=1700000000000\n"
                    + "hostname=legacy-alpine\n"
                    + "defaultUser=root\n"
                    + "hasSudo=false\n"
                    + "custom.futureKey=preserve-me\n";
            Files.write(legacyProps, legacyContent.getBytes(StandardCharsets.UTF_8));
            String beforeMetaSha = sha256File(legacyProps);
            InstanceLifecycle.FileStore schemaStore = new InstanceLifecycle.FileStore(schemaDir);
            InstanceLifecycle.Instance loadedLegacy = schemaStore.load(legacyId);
            require(
                    loadedLegacy.executionIdentity().strategy().isAbsent(),
                    "expected ABSENT_LEGACY");
            require(loadedLegacy.kernelProfile() == null, "expected null kernelProfile on schema 0");
            require(beforeMetaSha.equals(sha256File(legacyProps)), "schema 0 read mutated disk file");

            // SAF export/import round-trip to an isolated test copy
            Path safStoreDir = Files.createDirectories(probeRoot.resolve("saf-instances"));
            Path safRootsDir = Files.createDirectories(probeRoot.resolve("saf-roots"));
            InstanceLifecycle.FileStore safStore = new InstanceLifecycle.FileStore(safStoreDir);
            InstanceLifecycle.Controller safCtrl = new InstanceLifecycle.Controller(safStore, Clock.systemUTC());
            IsolatedQaExecutionEntry qa = new IsolatedQaExecutionEntry();
            InstanceLifecycle.Instance srcInst = qa.ensurePersistentDebianInstance(safStore, safCtrl, safRootsDir);
            Files.write(srcInst.rootVolume(), "DEBIAN_SAF_PAYLOAD_V1".getBytes(StandardCharsets.UTF_8));
            String srcVolSha = sha256File(srcInst.rootVolume());
            Path copyVol = safRootsDir.resolve("imported-copy.raw");
            InstanceLifecycle.Instance importedCopy =
                    qa.roundTripViaArchive(safCtrl, srcInst.id(), copyVol, null);
            require("full-smp-arm64".equals(importedCopy.kernelProfile()), "SAF lost kernelProfile");
            require(srcVolSha.equals(sha256File(copyVol)), "SAF imported root volume sha mismatch");
            require(srcVolSha.equals(sha256File(srcInst.rootVolume())), "SAF export mutated source");

            // 2. Provisioning & strategy rejections (corrupt xz, wrong sha, foreign volume, FAST_UP+Debian)
            reportStage("fault_provision_rejections");
            runProvisionRejectionChecks(target, probeRoot);

            // 3. Unconfirmed stop retains reservation & slot; confirmed retry releases all leases
            reportStage("fault_unconfirmed_stop_lease");
            runUnconfirmedStopLeaseCheck(probeRoot);

            // 4. Guest ENOSPC + bind-mount fail + stopped-instance reuse + duplicate-launch refusal + port conflict
            reportStage("fault_runtime_contention");
            runRuntimeFaultAndReuseChecks(target, probeRoot);

            // 5. Old Alpine FAST_UP_ARM64 & QEMU Alpine compatibility regression on same candidate APK
            reportStage("compat_alpine_uml");
            runAlpineFastRegression(target, probeRoot);

            reportStage("compat_qemu_alpine");
            runQemuAlpineRegression(target, probeRoot);

            out.putString("w0105_summary", "fault_saf_lease_and_compat_regressions_ok");
        } finally {
            deleteTreeBestEffort(probeRoot);
        }
    }

    private void runProvisionRejectionChecks(Context target, Path probeRoot) throws Exception {
        Path faultDir = Files.createDirectories(probeRoot.resolve("prov-reject"));
        Path runtimeDir = Files.createDirectories(faultDir.resolve("runtime"));
        UmlRootReservationRegistry registry = UmlRootReservationRegistry.defaultRegistry();
        UmlInstanceRootfsProvisioner.ToolchainStager stager = stageDir -> {
            try (InputStream initramfs = PackagedAssetStreams.openResource(target, "initramfs.cpio.gz")) {
                require(initramfs != null, "initramfs missing");
                CpioNewcToolExtractor.extractSelected(
                        initramfs,
                        stageDir,
                        Set.of("sbin/mkfs.ext4", "etc/mke2fs.conf", "bin/busybox", "opt/droidlayer/guest-agent"),
                        Set.of("sbin/mkfs.ext4", "bin/busybox", "opt/droidlayer/guest-agent"));
            }
        };
        UmlInstanceRootfsProvisioner prov = new UmlInstanceRootfsProvisioner(
                new UmlNativePtyBridge(), registry, stager,
                new StorageContract.DefaultStorageSpaceChecker(), Clock.systemUTC());
        String kernelFull = NativeExecutableStore.ensure(target, "libuml_kernel_full.so");
        String stubFull = NativeExecutableStore.ensure(target, "libuml_stub_full.so");

        Path corruptXz = faultDir.resolve("corrupt.tar.xz");
        byte[] corruptBytes = new byte[512];
        Arrays.fill(corruptBytes, (byte) 0x55);
        corruptBytes[0] = (byte) 0xfd;
        corruptBytes[1] = 0x37;
        corruptBytes[2] = 0x7a;
        corruptBytes[3] = 0x58;
        corruptBytes[4] = 0x5a;
        corruptBytes[5] = 0x00;
        Files.write(corruptXz, corruptBytes);
        String corruptSha = sha256Bytes(corruptBytes);

        Path corruptVol = faultDir.resolve("corrupt.raw");
        boolean corruptRejected = false;
        try {
            prov.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                    "w0105-corrupt", "g1", corruptVol, StorageContract.MIN_ROOT_VOLUME_BYTES, "qa-uml",
                    new UmlInstanceRootfsProvisioner.SeedInput("debian", "13", corruptXz, null, null, corruptSha, corruptBytes.length),
                    UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW, null, kernelFull, stubFull, runtimeDir,
                    new Object(), (id, gen) -> true, null, 60_000L, 2_000L, 2_000L, 2_000L,
                    UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64));
        } catch (UmlInstanceRootfsProvisioner.ProvisionException expected) {
            corruptRejected = true;
        }
        require(corruptRejected && Files.notExists(corruptVol) && !registry.isReserved(corruptVol),
                "corrupt xz check failed");

        Path foreignVol = faultDir.resolve("foreign.raw");
        Files.write(foreignVol, "KEEP_FOREIGN_VOLUME".getBytes(StandardCharsets.UTF_8));
        String foreignBefore = sha256File(foreignVol);
        boolean foreignRejected = false;
        try {
            prov.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                    "w0105-foreign", "g2", foreignVol, StorageContract.MIN_ROOT_VOLUME_BYTES, "qa-uml",
                    new UmlInstanceRootfsProvisioner.SeedInput("debian", "13", corruptXz, null, null, corruptSha, corruptBytes.length),
                    UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW, null, kernelFull, stubFull, runtimeDir,
                    new Object(), (id, gen) -> true, null, 15_000L, 2_000L, 2_000L, 2_000L,
                    UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64));
        } catch (UmlInstanceRootfsProvisioner.ProvisionException expected) {
            foreignRejected = UmlInstanceRootfsProvisioner.REASON_EXISTING_VOLUME_REQUIRES_EXPLICIT_MIGRATION
                    .equals(expected.reason());
        }
        require(foreignRejected && foreignBefore.equals(sha256File(foreignVol)), "foreign volume check failed");

        // Wrong SHA-256 must fail closed with REASON_CHECKSUM_MISMATCH
        Path wrongShaVol = faultDir.resolve("wrongsha.raw");
        boolean wrongShaRejected = false;
        try {
            prov.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                    "w0105-wrongsha", "g3", wrongShaVol, StorageContract.MIN_ROOT_VOLUME_BYTES, "qa-uml",
                    new UmlInstanceRootfsProvisioner.SeedInput("debian", "13", corruptXz, null, null,
                            "0000000000000000000000000000000000000000000000000000000000000000", corruptBytes.length),
                    UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW, null, kernelFull, stubFull, runtimeDir,
                    new Object(), (id, gen) -> true, null, 60_000L, 2_000L, 2_000L, 2_000L,
                    UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64));
        } catch (UmlInstanceRootfsProvisioner.ProvisionException expected) {
            wrongShaRejected = UmlInstanceRootfsProvisioner.REASON_CHECKSUM_MISMATCH.equals(expected.reason());
        }
        require(wrongShaRejected && Files.notExists(wrongShaVol) && !registry.isReserved(wrongShaVol),
                "wrong sha check failed");

        // Host insufficient space must fail closed before writing .part or root volume
        UmlInstanceRootfsProvisioner lowSpaceProv = new UmlInstanceRootfsProvisioner(
                new UmlNativePtyBridge(), registry, stager, path -> 1024L, Clock.systemUTC());
        Path lowSpaceVol = faultDir.resolve("lowspace.raw");
        boolean lowSpaceRejected = false;
        try {
            lowSpaceProv.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                    "w0105-lowspace", "g4", lowSpaceVol, StorageContract.MIN_ROOT_VOLUME_BYTES, "qa-uml",
                    new UmlInstanceRootfsProvisioner.SeedInput("debian", "13", corruptXz, null, null,
                            corruptSha, corruptBytes.length),
                    UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW, null, kernelFull, stubFull, runtimeDir,
                    new Object(), (id, gen) -> true, null, 60_000L, 2_000L, 2_000L, 2_000L,
                    UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64));
        } catch (StorageContract.InsufficientStorageException expected) {
            lowSpaceRejected = expected.getMessage() != null
                    && expected.getMessage().contains("Insufficient host storage space");
        }
        require(lowSpaceRejected && Files.notExists(lowSpaceVol) && !registry.isReserved(lowSpaceVol),
                "host insufficient space check failed");

        // FAST_UP_ARM64 + Debian must be refused at provisioner gate
        Path fastDebVol = faultDir.resolve("fastdeb.raw");
        boolean fastDebRejected = false;
        try {
            prov.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                    "w0105-fastdeb", "g5", fastDebVol, StorageContract.MIN_ROOT_VOLUME_BYTES, "qa-uml",
                    new UmlInstanceRootfsProvisioner.SeedInput("debian", "13", corruptXz, null, null,
                            corruptSha, corruptBytes.length),
                    UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW, null, kernelFull, stubFull, runtimeDir,
                    new Object(), (id, gen) -> true, null, 60_000L, 2_000L, 2_000L, 2_000L,
                    UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64));
        } catch (UmlInstanceRootfsProvisioner.ProvisionException expected) {
            fastDebRejected = UmlInstanceRootfsProvisioner.REASON_DISTRO_REFUSED.equals(expected.reason());
        }
        require(fastDebRejected && Files.notExists(fastDebVol) && !registry.isReserved(fastDebVol),
                "fast_up + debian provision check failed");
    }

    private void runUnconfirmedStopLeaseCheck(Path probeRoot) throws Exception {
        Path resRoot = Files.createDirectories(probeRoot.resolve("unconfirmed-lease"));
        Path vol = Files.createFile(resRoot.resolve("unconf.raw"));
        UmlRootReservationRegistry registry = UmlRootReservationRegistry.defaultRegistry();
        UmlRootReservationRegistry.Reservation reservation =
                registry.acquire(vol, "w0105-unconf", "gen-unconf");
        AtomicBoolean alive = new AtomicBoolean(true);
        UmlProcessHandle fakeHandle = new UmlProcessHandle() {
            @Override public long pid() { return 999_999L; }
            @Override public boolean isAlive() { return alive.get(); }
            @Override public int waitFor() { return 0; }
            @Override public boolean waitFor(long timeout, TimeUnit unit) { return !alive.get(); }
            @Override public void destroy() { }
            @Override public void destroyForcibly() { }
            @Override public OutputStream terminalInput() { return OutputStream.nullOutputStream(); }
            @Override public InputStream terminalOutput() { return InputStream.nullInputStream(); }
            @Override public OutputStream controlInput() { return OutputStream.nullOutputStream(); }
            @Override public InputStream controlOutput() { return InputStream.nullInputStream(); }
            @Override public boolean resizeTerminal(int c, int r) { return false; }
            @Override public void closeChannels() { }
        };
        UmlRuntimeSupervisor supervisor = new UmlRuntimeSupervisor(
                fakeHandle, () -> { }, () -> { }, registry, reservation, 50L, 50L, null);
        UmlRuntimeSupervisor.StopEvidence unconf = supervisor.stop(50L);
        require(unconf.result() == UmlRuntimeSupervisor.StopResult.UNCONFIRMED, "expected UNCONFIRMED");
        require(!unconf.rootReleased() && registry.isReserved(vol),
                "reservation must be retained on UNCONFIRMED");
        boolean reacquireBlocked = false;
        try {
            registry.acquire(vol, "w0105-unconf", "gen-retry");
        } catch (IOException expected) {
            reacquireBlocked = true;
        }
        require(reacquireBlocked, "reacquire should be blocked while UNCONFIRMED");

        // Now settle process death and verify confirmed retry releases reservation cleanly.
        alive.set(false);
        UmlRuntimeSupervisor.StopEvidence confirmed = supervisor.stop(50L);
        require(confirmed.result() == UmlRuntimeSupervisor.StopResult.CONFIRMED
                && confirmed.rootReleased()
                && !registry.isReserved(vol),
                "confirmed retry did not release reservation");
    }

    private void runRuntimeFaultAndReuseChecks(Context target, Path probeRoot) throws Exception {
        Path filesDir = target.getFilesDir().toPath();
        Path distroInputsDir = filesDir.resolve("distro-inputs");
        Path storeDir = Files.createDirectories(probeRoot.resolve("rt-instances"));
        Path rootsDir = Files.createDirectories(probeRoot.resolve("rt-roots"));
        Path runtimeRoot = Files.createDirectories(probeRoot.resolve("rt-runtime"));

        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        IsolatedQaExecutionEntry qa = new IsolatedQaExecutionEntry();
        InstanceLifecycle.Instance debian = qa.ensurePersistentDebianInstance(store, controller, rootsDir);

        String gen1 = InstanceLaunchGuard.begin(debian.id());
        require(gen1 != null, "guard busy");
        InstanceLaunchSequence.beforeLaunch(
                controller, debian, InstanceLifecycle.ConcurrencyPolicy.SINGLE_RUNNING_INSTANCE);
        Path rtDir = Files.createDirectories(runtimeRoot.resolve(debian.id()));
        ExecutionSession session = null;
        try {
            UmlInstanceLauncher launcher = new UmlInstanceLauncher(target, store);
            session = launcher.launch(paramsForDebian(debian, distroInputsDir, rtDir));
            ExecutionSessionRegistry.LiveSession live = ExecutionSessionRegistry.getLiveSession(debian.id());
            require(live != null, "missing live session");
            awaitPrompt(live, PROVISION_PROMPT_TIMEOUT_MS);
            authenticateBridge(session, debian.bridgeToken());
            awaitSystemdActive(live, SYSTEMD_ACTIVE_TIMEOUT_MS);
            ((UmlInstanceLauncher.Session) session).markShellReady();

            // Duplicate launch while running must fail closed (both same-root reservation & instance budget)
            boolean sameRootBlocked = false;
            try {
                launcher.launch(paramsForDebian(debian, distroInputsDir, rtDir));
            } catch (UmlRootReservationRegistry.RootVolumeBusyException expected) {
                sameRootBlocked = true;
            }
            require(sameRootBlocked, "duplicate same-root launch was not rejected");

            Path altDupRoot = Files.createFile(probeRoot.resolve("dup-alt.raw"));
            try {
                InstanceStrategyLauncher.LaunchParameters dupAltParams =
                        new InstanceStrategyLauncher.LaunchParameters(
                                debian.id(), debian.bridgeToken(), DEBIAN_TAR, altDupRoot.toString(),
                                rtDir.toString(), distroInputsDir.toString(), debian.guestPassword(),
                                debian.hardwareConfig(), null, null, null, debian.hostname(),
                                debian.defaultUser(), debian.hasSudo(), null, debian.kernelProfile());
                boolean budgetDupBlocked = false;
                try {
                    launcher.launch(dupAltParams);
                } catch (UmlInstanceBudget.BudgetRefusalException expected) {
                    budgetDupBlocked = expected.reason() == UmlInstanceBudget.RefusalReason.INSTANCE_ALREADY_ACTIVE;
                }
                require(budgetDupBlocked, "duplicate instance-id launch was not rejected by budget");
                require(!UmlRootReservationRegistry.defaultRegistry().isReserved(altDupRoot),
                        "alt dup root reservation leaked");
            } finally {
                Files.deleteIfExists(altDupRoot);
            }

            // Loopback port conflict must fail closed
            int conflictPort = pickFreeUserPort(debian.id());
            LoopbackEndpointRegistry.EndpointLease lease = LoopbackEndpointRegistry.defaultRegistry()
                    .acquire("127.0.0.1", conflictPort, debian.id(), gen1, "rule-1");
            try {
                boolean portRejected = false;
                try {
                    LoopbackEndpointRegistry.defaultRegistry()
                            .acquire("127.0.0.1", conflictPort, debian.id(), "other-gen", "rule-2");
                } catch (IOException expected) {
                    portRejected = true;
                }
                require(portRejected, "port collision not rejected");
            } finally {
                LoopbackEndpointRegistry.defaultRegistry().release(lease);
            }

            // Guest ENOSPC check without corrupting marker
            String enospcRes = runGuestCmd(
                    live,
                    "mkdir -p /tmp/w0105-lowdisk && mount -t tmpfs -o size=2M tmpfs /tmp/w0105-lowdisk; "
                            + "dd if=/dev/zero of=/tmp/w0105-lowdisk/fill bs=1M count=4 >/tmp/w0105-lowdisk.log 2>&1 || true; "
                            + "umount /tmp/w0105-lowdisk && rmdir /tmp/w0105-lowdisk; "
                            + "grep -qi 'no space left' /tmp/w0105-lowdisk.log && "
                            + "printf 'ENOSPC_OK;MARKER=%s\\n' \"$(grep -c kernel_profile=full-smp-arm64 /etc/orchestella/provision-marker)\"",
                    "__W0105_ENOSPC__",
                    30_000L);
            require(enospcRes.contains("ENOSPC_OK;MARKER=1"), "guest ENOSPC check failed: " + enospcRes);

            session.terminate();
            RuntimeProcessSupervisor.StopResult stop1 = ((RuntimeOwnedSession) session).stopRuntime(STOP_GRACE_MS);
            require(stop1 == RuntimeProcessSupervisor.StopResult.CONFIRMED
                    || stop1 == RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED, "stop1 unconfirmed");
            ExecutionSessionRegistry.unregister(debian.id(), session);
            session = null;
        } finally {
            cleanupSessionSafely(session, store, controller, debian.id(), gen1, null);
        }

        // Reuse stopped resource cleanly (HIT)
        InstanceLifecycle.Instance stopped = store.load(debian.id());
        String gen2 = InstanceLaunchGuard.begin(stopped.id());
        require(gen2 != null, "reuse guard busy");
        InstanceLaunchSequence.beforeLaunch(
                controller, stopped, InstanceLifecycle.ConcurrencyPolicy.SINGLE_RUNNING_INSTANCE);
        ExecutionSession session2 = null;
        try {
            UmlInstanceLauncher launcher = new UmlInstanceLauncher(target, store);
            session2 = launcher.launch(paramsForDebian(stopped, distroInputsDir, rtDir));
            ExecutionSessionRegistry.LiveSession live2 = ExecutionSessionRegistry.getLiveSession(stopped.id());
            require(live2 != null, "reuse missing live session");
            awaitPrompt(live2, REBOOT_PROMPT_TIMEOUT_MS);
            authenticateBridge(session2, stopped.bridgeToken());
            require(((UmlInstanceLauncher.Session) session2).launchTimeline().credentialsOnlyOutcome()
                    == LaunchTimeline.CredentialsOnlyOutcome.HIT, "stopped reuse should HIT");
            session2.terminate();
            RuntimeProcessSupervisor.StopResult stop2 = ((RuntimeOwnedSession) session2).stopRuntime(STOP_GRACE_MS);
            require(stop2 == RuntimeProcessSupervisor.StopResult.CONFIRMED
                    || stop2 == RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED, "reuse stop unconfirmed");
            ExecutionSessionRegistry.unregister(stopped.id(), session2);
            session2 = null;
        } finally {
            cleanupSessionSafely(session2, store, controller, stopped.id(), gen2, null);
        }
    }

    private void runAlpineFastRegression(Context target, Path probeRoot) throws Exception {
        Path distroInputsDir = target.getFilesDir().toPath().resolve("distro-inputs");
        stageAlpineIfMissing(target, distroInputsDir.resolve(ALPINE_TAR));
        Path storeDir = Files.createDirectories(probeRoot.resolve("alp-instances"));
        Path rootsDir = Files.createDirectories(probeRoot.resolve("alp-roots"));
        Path rtRoot = Files.createDirectories(probeRoot.resolve("alp-runtime"));
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        IsolatedQaExecutionEntry qa = new IsolatedQaExecutionEntry();
        InstanceLifecycle.Instance alpine = qa.ensurePersistentAlpineInstance(store, controller, rootsDir);
        SampleData s = runSingleEngineBoot(
                target, store, controller, distroInputsDir, rtRoot,
                alpine, "uml", "alpine_reg", 1, ALPINE_PROMPT_TIMEOUT_MS, false);
        require("PASS".equals(s.status), "Alpine FAST_UP_ARM64 regression failed: " + s.error + " " + s.detail);
    }

    private void runQemuAlpineRegression(Context target, Path probeRoot) throws Exception {
        Path distroInputsDir = target.getFilesDir().toPath().resolve("distro-inputs");
        stageAlpineIfMissing(target, distroInputsDir.resolve(ALPINE_TAR));
        Path storeDir = Files.createDirectories(probeRoot.resolve("qemu-alp-instances"));
        Path rootsDir = Files.createDirectories(probeRoot.resolve("qemu-alp-roots"));
        Path rtRoot = Files.createDirectories(probeRoot.resolve("qemu-alp-runtime"));
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        InstanceLifecycle.Instance qemuInst = createBenchInstance(
                controller, rootsDir, "qemu", "alpine", "3.22.2",
                512, VmHardwareConfig.MIN_DISK_CAPACITY_BYTES, "w0105-qemu-alp", null);
        SampleData s = runSingleEngineBoot(
                target, store, controller, distroInputsDir, rtRoot,
                qemuInst, "qemu", "qemu_alp_reg", 1, 180_000L, false);
        require("PASS".equals(s.status), "QEMU Alpine regression failed: " + s.error + " " + s.detail);
    }

    // ---- Debian 13 + Docker multi-window benchmark ----

    private static Path debianBenchRoot(Context target) {
        return target.getFilesDir().toPath().resolve("w0105-bench/debian-docker");
    }

    private void runDebianBenchPrepare(Context target, Bundle out) throws Exception {
        reportStage("debian_bench_prepare");
        Path root = debianBenchRoot(target);
        Path propsPath = root.resolve("fixture.properties");
        if (Files.isRegularFile(propsPath)) {
            Properties p = new Properties();
            try (InputStream in = Files.newInputStream(propsPath)) {
                p.load(in);
            }
            String id = p.getProperty("instanceId");
            if (id != null && Files.isRegularFile(root.resolve("instances").resolve(id + ".properties"))) {
                out.putString("w0105_summary", "debian_bench_fixture_reused");
                return;
            }
        }
        deleteTreeBestEffort(root);
        Path instancesDir = Files.createDirectories(root.resolve("instances"));
        Path rootsDir = Files.createDirectories(root.resolve("roots"));
        Path runtimeRoot = Files.createDirectories(root.resolve("runtime"));
        Path distroInputsDir = target.getFilesDir().toPath().resolve("distro-inputs");
        Path fixturesDir = target.getFilesDir().toPath().resolve("w0104-fixtures");

        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(instancesDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        IsolatedQaExecutionEntry qa = new IsolatedQaExecutionEntry();
        InstanceLifecycle.Instance inst = qa.ensurePersistentDebianInstance(
                store, controller, rootsDir, null,
                IsolatedQaExecutionEntry.DEFAULT_DEBIAN_RAM_MB, DISK_QUOTA_8G_BYTES, "w0105-deb-bench");

        String gen = InstanceLaunchGuard.begin(inst.id());
        require(gen != null, "bench prepare guard busy");
        InstanceLaunchSequence.beforeLaunch(
                controller, inst, InstanceLifecycle.ConcurrencyPolicy.SINGLE_RUNNING_INSTANCE);
        Path rtDir = Files.createDirectories(runtimeRoot.resolve(inst.id()));
        ExecutionSession session = null;
        try {
            session = new UmlInstanceLauncher(target, store).launch(paramsForDebian(inst, distroInputsDir, rtDir));
            UmlInstanceLauncher.Session umlSession = (UmlInstanceLauncher.Session) session;
            ExecutionSessionRegistry.LiveSession live = ExecutionSessionRegistry.getLiveSession(inst.id());
            require(live != null, "bench prepare missing live");
            awaitPrompt(live, PROVISION_PROMPT_TIMEOUT_MS);
            authenticateBridge(session, inst.bridgeToken());
            awaitSystemdActive(live, SYSTEMD_ACTIVE_TIMEOUT_MS);
            umlSession.markShellReady();

            String hostFixturesPath = fixturesDir.toAbsolutePath().toString();
            String prepCmd = runGuestCmd(
                    live,
                    "sh -ec '"
                            + "mkdir -p /mnt/w0104-fixtures && (mount -t hostfs -o "
                            + shellQuote("hostfs=" + hostFixturesPath)
                            + " none /mnt/w0104-fixtures || LIBMOUNT_FORCE_MOUNT2=always mount -t hostfs -o "
                            + shellQuote(hostFixturesPath)
                            + " none /mnt/w0104-fixtures); "
                            + "printf \"deb [signed-by=/mnt/w0104-fixtures/apt-repo/qa-w0104-archive.gpg] file:///mnt/w0104-fixtures/apt-repo trixie main\\n\" >/etc/apt/sources.list.d/w0104-offline.list; "
                            + "trap \"rm -f /etc/apt/sources.list.d/w0104-offline.list\" EXIT; "
                            + "apt-get update -o Dir::Etc::sourcelist=/etc/apt/sources.list.d/w0104-offline.list -o Dir::Etc::sourceparts=- "
                            + "-o Acquire::AllowInsecureRepositories=false -o Acquire::AllowDowngradeToInsecureRepositories=false -o APT::Get::AllowUnauthenticated=false </dev/null >/tmp/prep-apt.log 2>&1; "
                            + "DEBIAN_FRONTEND=noninteractive timeout -k 10 660 apt-get install -y --no-install-recommends "
                            + "-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold "
                            + "-o Dir::Etc::sourcelist=/etc/apt/sources.list.d/w0104-offline.list -o Dir::Etc::sourceparts=- "
                            + "-o APT::Get::AllowUnauthenticated=false "
                            + "docker.io docker-cli containerd runc iptables nftables ca-certificates python3 </dev/null >>/tmp/prep-apt.log 2>&1; "
                            + "systemctl enable docker.service >/dev/null 2>&1 || :; "
                            + "systemctl start containerd.service docker.service; "
                            + "for i in $(seq 1 30); do docker info >/dev/null 2>&1 && break; sleep 1; done; "
                            + "docker load -i /mnt/w0104-fixtures/base-image-arm64.tar >/dev/null; "
                            + "mkdir -p /opt/w0105-http; "
                            + "cat >/opt/w0105-http/handle.sh <<\"SH\"\n"
                            + "#!/bin/sh\n"
                            + "read _r || true\n"
                            + "printf \"HTTP/1.0 200 OK\\r\\nContent-Length: 12\\r\\n\\r\\nW0105_BENCH\\n\"\n"
                            + "SH\n"
                            + "chmod +x /opt/w0105-http/handle.sh; "
                            + "cat >/opt/w0105-http/Dockerfile <<\"DF\"\n"
                            + "FROM alpine:3.22.2\n"
                            + "COPY handle.sh /app/handle.sh\n"
                            + "CMD [\"nc\", \"-ll\", \"-p\", \"8080\", \"-e\", \"/app/handle.sh\"]\n"
                            + "DF\n"
                            + "docker build --pull=false --platform linux/arm64 -t orchestella-w0105-bench:v1 /opt/w0105-http >/dev/null; "
                            + "sync; echo PREP_BENCH_OK'",
                    "__W0105_PREP__",
                    750_000L);
            require(prepCmd.contains("PREP_BENCH_OK"), "debian bench prep failed: " + prepCmd);

            live.sendBytes("systemctl poweroff\n".getBytes(StandardCharsets.UTF_8));
            require(umlSession.awaitPowerDownOrExit(90_000L), "prep poweroff timeout");
            RuntimeProcessSupervisor.StopResult stop = ((RuntimeOwnedSession) session).stopRuntime(STOP_GRACE_MS);
            require(stop == RuntimeProcessSupervisor.StopResult.CONFIRMED
                    || stop == RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED, "prep stop unconfirmed");
            ExecutionSessionRegistry.unregister(inst.id(), session);
            session = null;
        } finally {
            cleanupSessionSafely(session, store, controller, inst.id(), gen, null);
        }

        Properties p = new Properties();
        p.setProperty("instanceId", inst.id());
        try (OutputStream outStream = Files.newOutputStream(propsPath)) {
            p.store(outStream, "W01.05 Debian+Docker benchmark fixture");
        }
        out.putString("w0105_summary", "debian_bench_fixture_prepared");
    }

    private void runDebianFirstProvision(Context target) throws Exception {
        reportStage("debian_first_provision_" + iteration);
        Path fpRoot = Files.createDirectories(target.getFilesDir().toPath().resolve("w0105-fp-" + iteration));
        Path instancesDir = Files.createDirectories(fpRoot.resolve("instances"));
        Path rootsDir = Files.createDirectories(fpRoot.resolve("roots"));
        Path rtRoot = Files.createDirectories(fpRoot.resolve("runtime"));
        Path distroInputsDir = target.getFilesDir().toPath().resolve("distro-inputs");
        try {
            InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(instancesDir);
            InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
            IsolatedQaExecutionEntry qa = new IsolatedQaExecutionEntry();
            InstanceLifecycle.Instance inst = qa.ensurePersistentDebianInstance(
                    store, controller, rootsDir, null,
                    IsolatedQaExecutionEntry.DEFAULT_DEBIAN_RAM_MB, DISK_QUOTA_8G_BYTES, "w0105-fp-" + iteration);
            SampleData s = runDebianBootSample(
                    target, store, controller, distroInputsDir, rtRoot, inst,
                    "first_provision", iteration, PROVISION_PROMPT_TIMEOUT_MS, false);
            emitSampleJson(s);
            require("PASS".equals(s.status), "first provision failed: " + s.error + " " + s.detail);
        } finally {
            deleteTreeBestEffort(fpRoot);
        }
    }

    private void runDebianBenchBoot(Context target, String bucketName) throws Exception {
        reportStage("debian_" + bucketName + "_" + iteration);
        Path root = debianBenchRoot(target);
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(root.resolve("fixture.properties"))) {
            p.load(in);
        }
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(root.resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        controller.reconcileAfterHostDeath(InstanceLifecycle.State.STOPPED);
        InstanceLifecycle.Instance inst = store.load(p.getProperty("instanceId"));
        Path distroInputsDir = target.getFilesDir().toPath().resolve("distro-inputs");
        SampleData s = runDebianBootSample(
                target, store, controller, distroInputsDir, root.resolve("runtime"), inst,
                bucketName, iteration, REBOOT_PROMPT_TIMEOUT_MS, true);
        emitSampleJson(s);
        require("PASS".equals(s.status), bucketName + " failed: " + s.error + " " + s.detail);
    }

    private SampleData runDebianBootSample(
            Context target,
            InstanceLifecycle.FileStore store,
            InstanceLifecycle.Controller controller,
            Path distroInputsDir,
            Path runtimeRoot,
            InstanceLifecycle.Instance inst,
            String bucketName,
            int iter,
            long promptTimeoutMs,
            boolean checkDockerAndHttp) {
        String gen = InstanceLaunchGuard.begin(inst.id());
        if (gen == null) {
            return SampleData.failure("uml", "full-smp-arm64", "debian", "13",
                    inst.hardwareConfig().cpuCores(), inst.hardwareConfig().ramMegabytes(), "offline",
                    iter, 0, null, "launch_guard_busy", "guard busy");
        }
        ExecutionSession session = null;
        RuntimeProcessSupervisor.StopResult stopRes = null;
        PortForwardingManager fwdMgr = null;
        try {
            fwdMgr = PortForwardingManager.forInstance(
                    inst.id(), target.getFilesDir().toPath().resolve("network"));
            InstanceLaunchSequence.beforeLaunch(
                    controller, inst, InstanceLifecycle.ConcurrencyPolicy.SINGLE_RUNNING_INSTANCE);
            clearRules(fwdMgr);
            Path rtDir = Files.createDirectories(runtimeRoot.resolve(inst.id()));
            long launchT0Ns = SystemClock.elapsedRealtimeNanos();
            session = new UmlInstanceLauncher(target, store).launch(paramsForDebian(inst, distroInputsDir, rtDir));
            UmlInstanceLauncher.Session umlSession = (UmlInstanceLauncher.Session) session;
            ExecutionSessionRegistry.LiveSession live = ExecutionSessionRegistry.getLiveSession(inst.id());
            require(live != null, "missing live session");

            awaitPromptAndBridge(live, session, inst.bridgeToken(), promptTimeoutMs, "w0105-deb-bridge-" + iter);

            awaitSystemdActive(live, SYSTEMD_ACTIVE_TIMEOUT_MS);
            umlSession.markShellReady();

            LaunchTimeline tl = umlSession.launchTimeline();
            long shellMs = tl != null ? tl.elapsedMs(LaunchTimeline.Stage.SHELL_READY) : -1L;

            String echoRes = runGuestCmd(live, "echo W0105_ECHO_" + iter, "__W0105_EC_" + iter + "__", 15_000L);
            require(echoRes.contains("W0105_ECHO_" + iter), "first cmd echo missing");
            long actualEchoMs = Math.max(Math.max(0L, shellMs),
                    (SystemClock.elapsedRealtimeNanos() - launchT0Ns) / 1_000_000L);

            Long dockerReadyMs = null;
            Long httpReadyMs = null;
            if (checkDockerAndHttp) {
                String dReady = runGuestCmd(
                        live,
                        "sh -ec 'for i in $(seq 1 40); do systemctl is-active docker.service >/dev/null 2>&1 && docker info >/dev/null 2>&1 && break; sleep 0.2; done; "
                                + "docker info >/dev/null 2>&1 && printf \"%s%s\\n\" \"DOCKER_\" \"READY\"'",
                        "__W0105_DRDY__",
                        30_000L);
                require(dReady.contains("DOCKER_READY"), "docker daemon not ready: " + dReady);
                dockerReadyMs = Math.max(actualEchoMs,
                        (SystemClock.elapsedRealtimeNanos() - launchT0Ns) / 1_000_000L);

                int hostPort = pickFreeUserPort(inst.id());
                PortForwardingPresenter pres = PortForwardingPresenter.forActiveSession(inst.id(), fwdMgr);
                String runCtr = runGuestCmd(
                        live,
                        "sh -ec 'docker rm -f w0105-b >/dev/null 2>&1 || :; "
                                + "docker run -d --name w0105-b --memory=64m --pids-limit=32 -p 127.0.0.1:"
                                + GUEST_CONTAINER_HOST_PORT + ":8080 orchestella-w0105-bench:v1 >/dev/null && printf \"%s%s\\n\" \"CTR_\" \"UP\"'",
                        "__W0105_CTR__",
                        30_000L);
                require(runCtr.contains("CTR_UP"), "bench container failed: " + runCtr);
                pres.addRule(Integer.toString(hostPort), Integer.toString(GUEST_CONTAINER_HOST_PORT), Protocol.TCP, "bench");
                String httpBody = readHttpWithRetry(hostPort, 5_000L);
                require(httpBody.contains("W0105_BENCH"), "bench http failed: " + httpBody);
                httpReadyMs = Math.max(dockerReadyMs,
                        (SystemClock.elapsedRealtimeNanos() - launchT0Ns) / 1_000_000L);
                for (PortForwardingRule r : List.copyOf(fwdMgr.listRules())) {
                    pres.deleteRule(r.id());
                }
                runGuestCmd(live, "docker rm -f w0105-b >/dev/null 2>&1 || :", "__W0105_CRM__", 15_000L);
            }

            long bridgeMs = tl != null ? tl.elapsedMs(LaunchTimeline.Stage.BRIDGE_READY) : -1L;
            long systemdMs = tl != null ? tl.elapsedMs(LaunchTimeline.Stage.SYSTEMD_READY) : -1L;
            String cred = tl != null && tl.credentialsOnlyOutcome() != null
                    ? tl.credentialsOnlyOutcome().name() : null;

            // W02·03: collect guest CPU/memory calibration facts after every timed window,
            // so the measurements above stay untouched by the extra guest commands.
            GuestCpuFacts facts = collectGuestCpuFacts(live);

            session.terminate();
            stopRes = ((RuntimeOwnedSession) session).stopRuntime(STOP_GRACE_MS);
            ExecutionSessionRegistry.unregister(inst.id(), session);
            session = null;
            if (stopRes != RuntimeProcessSupervisor.StopResult.CONFIRMED
                    && stopRes != RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED) {
                return SampleData.failure("uml", "full-smp-arm64", "debian", "13",
                        inst.hardwareConfig().cpuCores(), inst.hardwareConfig().ramMegabytes(), "offline",
                        iter, 0, bucketName, "stop_unconfirmed", "stop=" + stopRes);
            }

            SampleData s = new SampleData();
            s.bucket = bucketName;
            s.engine = "uml";
            s.profile = "full-smp-arm64";
            s.distro = "debian";
            s.distroVersion = "13";
            s.vcpu = inst.hardwareConfig().cpuCores();
            s.ramMb = inst.hardwareConfig().ramMegabytes();
            s.requestedVcpus = inst.hardwareConfig().cpuCores();
            s.resolvedVcpus = tl != null ? tl.resolvedVcpuCount() : null;
            s.guestOnlineCpuCount = facts.onlineCount;
            s.guestOnlineCpuList = facts.onlineCpus;
            s.guestAffinityCpuList = facts.affinityCpus;
            s.cpuPossibleList = facts.possibleCpus;
            s.cpuLimitSource = deriveCpuLimitSource(facts.onlineList, facts.affinityList, facts.cpuMax);
            s.interceptionMode = facts.interceptionMode;
            s.memTotalMb = facts.memTotalMb;
            s.memAvailableMb = facts.memAvailableMb;
            s.clockSource = facts.clockSource;
            s.networkMode = "offline";
            s.iteration = iter;
            s.status = "PASS";
            s.t0ToBridgeReadyMs = bridgeMs >= 0 ? bridgeMs : null;
            s.t0ToSystemdReadyMs = systemdMs >= 0 ? systemdMs : null;
            s.t0ToShellReadyMs = shellMs >= 0 ? shellMs : null;
            s.t0ToFirstCmdEchoMs = actualEchoMs;
            s.t0ToDockerDaemonReadyMs = dockerReadyMs;
            s.t0ToContainerHttpReadyMs = httpReadyMs;
            s.credentialsOnlyReason = cred;
            s.stopResult = stopRes.name();
            s.detail = "ok";
            return s;
        } catch (Throwable failure) {
            String msg = sanitizeDetail(failure.getMessage());
            boolean to = msg != null && msg.toLowerCase(Locale.ROOT).contains("timeout");
            SampleData s = SampleData.failure("uml", "full-smp-arm64", "debian", "13",
                    inst.hardwareConfig().cpuCores(), inst.hardwareConfig().ramMegabytes(), "offline",
                    iter, 0, bucketName, failure.getClass().getSimpleName(), msg);
            s.status = to ? "TIMEOUT" : "FAIL";
            return s;
        } finally {
            try {
                if (fwdMgr != null) clearRules(fwdMgr);
            } catch (IOException ignored) {
            }
            cleanupSessionSafely(session, store, controller, inst.id(), gen, null);
        }
    }

    /**
     * W02·03: boots the assembled Debian bench disk with the requested vCPU override
     * (2 or 4) so the requested/resolved/argv/guest-online chain is measured on the real
     * device. Reuses the same assembled root volume via a hardware-config update (no
     * re-provisioning), collects the same calibration facts as the timed buckets, stops
     * with the observed StopResult, and restores the 2-vCPU baseline afterwards. Emitted
     * samples carry bucket=vcpu_calibration and are consumed as raw calibration evidence.
     */
    private void runDebianVcpuCalibration(Context target) throws Exception {
        reportStage("debian_vcpu_calibration");
        int requestedVcpus = calibrationVcpu;
        require(requestedVcpus == 2 || requestedVcpus == 4, "vcpu must be 2 or 4");
        Path root = debianBenchRoot(target);
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(root.resolve("fixture.properties"))) {
            p.load(in);
        }
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(root.resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        controller.reconcileAfterHostDeath(InstanceLifecycle.State.STOPPED);
        InstanceLifecycle.Instance inst = store.load(p.getProperty("instanceId"));
        require(inst.state() == InstanceLifecycle.State.STOPPED, "bench instance not stopped");
        Path distroInputsDir = target.getFilesDir().toPath().resolve("distro-inputs");
        String gen = InstanceLaunchGuard.begin(inst.id());
        require(gen != null, "calibration guard busy");
        ExecutionSession session = null;
        try {
            VmHardwareConfig original = inst.hardwareConfig();
            InstanceLifecycle.Instance tuned = controller.updateHardwareConfig(
                    inst.id(),
                    new VmHardwareConfig(
                            requestedVcpus,
                            original.ramMegabytes(),
                            original.diskCapacityBytes(),
                            false,
                            null));
            Path rtDir = Files.createDirectories(root.resolve("runtime").resolve(inst.id()));
            long launchT0Ns = SystemClock.elapsedRealtimeNanos();
            session = new UmlInstanceLauncher(target, store).launch(paramsForDebian(tuned, distroInputsDir, rtDir));
            ExecutionSessionRegistry.LiveSession live = ExecutionSessionRegistry.getLiveSession(inst.id());
            require(live != null, "calibration missing live session");
            awaitPromptAndBridge(live, session, inst.bridgeToken(), REBOOT_PROMPT_TIMEOUT_MS,
                    "w0105-vcpu-" + requestedVcpus);
            awaitSystemdActive(live, SYSTEMD_ACTIVE_TIMEOUT_MS);
            ((UmlInstanceLauncher.Session) session).markShellReady();
            LaunchTimeline tl = ((UmlInstanceLauncher.Session) session).launchTimeline();
            String echo = runGuestCmd(live, "echo W0105_VCPU_OK_" + requestedVcpus,
                    "__W0105_VCPU_" + requestedVcpus + "__", 15_000L);
            require(echo.contains("W0105_VCPU_OK_" + requestedVcpus), "calibration echo failed");

            GuestCpuFacts facts = collectGuestCpuFacts(live);
            long bootMs = Math.max(0L, (SystemClock.elapsedRealtimeNanos() - launchT0Ns) / 1_000_000L);

            session.terminate();
            RuntimeProcessSupervisor.StopResult stop =
                    ((RuntimeOwnedSession) session).stopRuntime(STOP_GRACE_MS);
            ExecutionSessionRegistry.unregister(inst.id(), session);
            session = null;

            SampleData s = new SampleData();
            s.bucket = "vcpu_calibration";
            s.engine = "uml";
            s.profile = "full-smp-arm64";
            s.distro = "debian";
            s.distroVersion = "13";
            s.vcpu = requestedVcpus;
            s.ramMb = original.ramMegabytes();
            s.requestedVcpus = requestedVcpus;
            s.resolvedVcpus = tl != null ? tl.resolvedVcpuCount() : null;
            s.guestOnlineCpuCount = facts.onlineCount;
            s.guestOnlineCpuList = facts.onlineCpus;
            s.guestAffinityCpuList = facts.affinityCpus;
            s.cpuPossibleList = facts.possibleCpus;
            s.cpuLimitSource = deriveCpuLimitSource(facts.onlineList, facts.affinityList, facts.cpuMax);
            s.interceptionMode = facts.interceptionMode;
            s.memTotalMb = facts.memTotalMb;
            s.memAvailableMb = facts.memAvailableMb;
            s.clockSource = facts.clockSource;
            s.networkMode = "offline";
            s.iteration = requestedVcpus;
            s.t0ToFirstCmdEchoMs = bootMs;
            boolean stopConfirmed = stop == RuntimeProcessSupervisor.StopResult.CONFIRMED
                    || stop == RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED;
            s.status = stopConfirmed ? "PASS" : "FAIL";
            s.stopResult = stop.name();
            s.detail = stopConfirmed ? "ok" : "stop=" + stop;
            emitSampleJson(s);
            require(stopConfirmed, "calibration stop unconfirmed: " + stop);
        } finally {
            try {
                // W02·03: restore the 2-vCPU QA Debian baseline (the full-smp payload
                // cannot run a working userspace at ncpus=1) so later tickets reuse the
                // bench instance launchable.
                InstanceLifecycle.Instance current = store.load(inst.id());
                int baselineCores = IsolatedQaExecutionEntry.DEFAULT_DEBIAN_CPU_CORES;
                if (current.state() == InstanceLifecycle.State.STOPPED
                        && current.hardwareConfig().cpuCores() != baselineCores) {
                    controller.updateHardwareConfig(
                            inst.id(),
                            new VmHardwareConfig(
                                    baselineCores,
                                    current.hardwareConfig().ramMegabytes(),
                                    current.hardwareConfig().diskCapacityBytes(),
                                    false,
                                    null));
                }
            } catch (Exception ignored) {
                // Restoration is best-effort; the calibration evidence stands on its own.
            }
            cleanupSessionSafely(session, store, controller, inst.id(), gen, null);
        }
    }

    private void runDebianWarmReconnect(Context target) throws Exception {
        reportStage("debian_warm_reconnect");
        Path root = debianBenchRoot(target);
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(root.resolve("fixture.properties"))) {
            p.load(in);
        }
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(root.resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        controller.reconcileAfterHostDeath(InstanceLifecycle.State.STOPPED);
        InstanceLifecycle.Instance inst = store.load(p.getProperty("instanceId"));
        Path distroInputsDir = target.getFilesDir().toPath().resolve("distro-inputs");
        String gen = InstanceLaunchGuard.begin(inst.id());
        require(gen != null, "reconnect guard busy");
        InstanceLaunchSequence.beforeLaunch(
                controller, inst, InstanceLifecycle.ConcurrencyPolicy.SINGLE_RUNNING_INSTANCE);
        ExecutionSession session = null;
        try {
            Path rtDir = Files.createDirectories(root.resolve("runtime").resolve(inst.id()));
            session = new UmlInstanceLauncher(target, store).launch(paramsForDebian(inst, distroInputsDir, rtDir));
            ExecutionSessionRegistry.LiveSession live = ExecutionSessionRegistry.getLiveSession(inst.id());
            require(live != null, "reconnect missing live");
            awaitPrompt(live, REBOOT_PROMPT_TIMEOUT_MS);
            authenticateBridge(session, inst.bridgeToken());
            awaitSystemdActive(live, SYSTEMD_ACTIVE_TIMEOUT_MS);
            ((UmlInstanceLauncher.Session) session).markShellReady();
            LaunchTimeline reconnectTimeline = ((UmlInstanceLauncher.Session) session).launchTimeline();

            // W02·03: the 30 reconnect iterations share one boot, so the calibration
            // facts are collected once per boot and stamped on every sample.
            GuestCpuFacts facts = collectGuestCpuFacts(live);

            List<SampleData> reconnectSamples = new ArrayList<>();
            int passed = 0;
            for (int i = 1; i <= count; i++) {
                live.setOutputListener(null);
                long t0 = SystemClock.elapsedRealtimeNanos();
                CountDownLatch latch = new CountDownLatch(1);
                String marker = "__W0105_DREC_" + i + "__";
                StringBuilder seen = new StringBuilder();
                live.setOutputListener(chunk -> {
                    if (chunk == null) return;
                    synchronized (seen) {
                        seen.append(chunk);
                        if (seen.indexOf(marker) >= 0) latch.countDown();
                    }
                });
                long reattachMs = Math.max(0L, (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L);
                live.sendBytes(("printf '%s%s\\n' '__W0105_DREC_' '" + i + "__'\n").getBytes(StandardCharsets.UTF_8));
                boolean ok = latch.await(15_000L, TimeUnit.MILLISECONDS);
                long roundtripMs = Math.max(0L, (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L);
                live.setOutputListener(null);
                SampleData s = new SampleData();
                s.engine = "uml";
                s.profile = "full-smp-arm64";
                s.distro = "debian";
                s.distroVersion = "13";
                s.vcpu = inst.hardwareConfig().cpuCores();
                s.ramMb = inst.hardwareConfig().ramMegabytes();
                s.requestedVcpus = inst.hardwareConfig().cpuCores();
                s.resolvedVcpus = reconnectTimeline != null ? reconnectTimeline.resolvedVcpuCount() : null;
                s.guestOnlineCpuCount = facts.onlineCount;
                s.guestOnlineCpuList = facts.onlineCpus;
                s.guestAffinityCpuList = facts.affinityCpus;
                s.cpuPossibleList = facts.possibleCpus;
                s.cpuLimitSource = deriveCpuLimitSource(facts.onlineList, facts.affinityList, facts.cpuMax);
                s.interceptionMode = facts.interceptionMode;
                s.memTotalMb = facts.memTotalMb;
                s.memAvailableMb = facts.memAvailableMb;
                s.clockSource = facts.clockSource;
                s.networkMode = "offline";
                s.iteration = i;
                s.status = ok ? "PASS" : "TIMEOUT";
                s.t0ToShellReadyMs = roundtripMs;
                s.t0ToFirstCmdEchoMs = roundtripMs;
                s.reattachMs = reattachMs;
                s.roundtripMs = roundtripMs;
                s.credentialsOnlyReason = "HIT";
                s.stopResult = null;
                s.detail = ok ? "ok" : "reconnect_timeout";
                reconnectSamples.add(s);
                if (ok) passed++;
            }
            session.terminate();
            RuntimeProcessSupervisor.StopResult stop = ((RuntimeOwnedSession) session).stopRuntime(STOP_GRACE_MS);
            ExecutionSessionRegistry.unregister(inst.id(), session);
            session = null;
            require(passed == count, "debian warm reconnect partial: " + passed + "/" + count);
            require(stop == RuntimeProcessSupervisor.StopResult.CONFIRMED
                    || stop == RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED, "stop unconfirmed");
            // W02·03: emit only after the shared boot's stop is actually observed, so every
            // sample reports the real StopResult instead of a pre-stop claim. This is
            // intentionally fail-closed on both edges: a thrown require() leaves the batch
            // unemitted (zero rows instead of a partial claim), and an ALREADY_STOPPED stop
            // stamps every row so the strict validator invalidates the whole bucket rather
            // than letting an unverified stop pass as CONFIRMED.
            for (SampleData s : reconnectSamples) {
                s.stopResult = stop.name();
                emitSampleJson(s);
            }
        } finally {
            cleanupSessionSafely(session, store, controller, inst.id(), gen, null);
        }
    }

    private void runDebianWarmRestartBatch(Context target, Bundle out) throws Exception {
        reportStage("debian_warm_restart_batch");
        Path root = debianBenchRoot(target);
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(root.resolve("fixture.properties"))) {
            p.load(in);
        }
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(root.resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        controller.reconcileAfterHostDeath(InstanceLifecycle.State.STOPPED);
        InstanceLifecycle.Instance inst = store.load(p.getProperty("instanceId"));
        Path distroInputsDir = target.getFilesDir().toPath().resolve("distro-inputs");
        Path rtRoot = root.resolve("runtime");

        if (warmup) {
            reportStage("debian_warm_batch_warmup");
            SampleData w = runDebianBootSample(
                    target, store, controller, distroInputsDir, rtRoot, inst,
                    "warm_restart", 0, REBOOT_PROMPT_TIMEOUT_MS, true);
            require("PASS".equals(w.status), "debian warm warmup failed: " + w.error + " " + w.detail);
        }
        int passed = 0;
        for (int i = 0; i < count; i++) {
            int iterIdx = startIter + i;
            reportStage("debian_warm_batch_" + iterIdx);
            SampleData s = runDebianBootSample(
                    target, store, controller, distroInputsDir, rtRoot, inst,
                    "warm_restart", iterIdx, REBOOT_PROMPT_TIMEOUT_MS, true);
            emitSampleJson(s);
            if ("PASS".equals(s.status)) {
                passed++;
            }
        }
        out.putInt("debian_warm_batch_passed", passed);
        out.putInt("debian_warm_batch_expected", count);
        require(passed == count, "debian warm batch partial: " + passed + "/" + count);
    }

    // ---- Paired Alpine FAST_UP_ARM64 vs FULL_SMP_ARM64 ----

    private static Path alpinePairedRoot(Context target) {
        return target.getFilesDir().toPath().resolve("w0105-bench/alpine-paired");
    }

    private void runAlpinePairedPrepare(Context target, Bundle out) throws Exception {
        reportStage("alpine_paired_prepare");
        Path root = alpinePairedRoot(target);
        Path propsPath = root.resolve("fixture.properties");
        if (Files.isRegularFile(propsPath)) {
            out.putString("w0105_summary", "alpine_paired_fixture_reused");
            return;
        }
        deleteTreeBestEffort(root);
        Path instancesDir = Files.createDirectories(root.resolve("instances"));
        Path rootsDir = Files.createDirectories(root.resolve("roots"));
        Path rtDir = Files.createDirectories(root.resolve("runtime"));
        Path distroInputsDir = target.getFilesDir().toPath().resolve("distro-inputs");
        Path alpineTar = distroInputsDir.resolve(ALPINE_TAR);
        stageAlpineIfMissing(target, alpineTar);
        require(ALPINE_SHA256.equals(sha256File(alpineTar)), "paired Alpine seed SHA-256 mismatch");

        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(instancesDir);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        // W02·06: fast-up-arm64 is UP-locked to 1 vCPU; full-smp-arm64 enforces MIN_SMP_VCPUS=2 (W02·03).
        InstanceLifecycle.Instance fastInst = createBenchInstance(
                controller, rootsDir, "uml", "alpine", "3.22.2", 512,
                VmHardwareConfig.MIN_DISK_CAPACITY_BYTES, "w0105-alp-fast",
                UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64, 1);
        InstanceLifecycle.Instance fullInst = createBenchInstance(
                controller, rootsDir, "uml", "alpine", "3.22.2", 512,
                VmHardwareConfig.MIN_DISK_CAPACITY_BYTES, "w0105-alp-full",
                UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64, 2);

        SampleData fPrep = runSingleEngineBoot(
                target, store, controller, distroInputsDir, rtDir,
                fastInst, "uml", "first_provision", 0, 180_000L, true);
        require("PASS".equals(fPrep.status), "alpine fast prep failed: " + fPrep.error + " " + fPrep.detail);
        SampleData uPrep = runSingleEngineBoot(
                target, store, controller, distroInputsDir, rtDir,
                fullInst, "uml", "first_provision", 0, 180_000L, true);
        require("PASS".equals(uPrep.status), "alpine full prep failed: " + uPrep.error + " " + uPrep.detail);

        Properties p = new Properties();
        p.setProperty("fastId", fastInst.id());
        p.setProperty("fullId", fullInst.id());
        try (OutputStream os = Files.newOutputStream(propsPath)) {
            p.store(os, "W01.05 Alpine fast vs full paired fixture");
        }
        out.putString("w0105_summary", "alpine_paired_prepared");
    }

    private void runAlpinePairedCold(Context target) throws Exception {
        Path root = alpinePairedRoot(target);
        Properties p = loadProps(root.resolve("fixture.properties"));
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(root.resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        controller.reconcileAfterHostDeath(InstanceLifecycle.State.STOPPED);
        String id = "full".equals(variant) ? p.getProperty("fullId") : p.getProperty("fastId");
        InstanceLifecycle.Instance inst = store.load(id);
        SampleData s = runSingleEngineBoot(
                target, store, controller, target.getFilesDir().toPath().resolve("distro-inputs"),
                root.resolve("runtime"), inst, "uml", "cold_provisioned", pairIndex, ALPINE_PROMPT_TIMEOUT_MS, false);
        s.variant = variant;
        s.pairIndex = pairIndex;
        emitSampleJson(s);
        require("PASS".equals(s.status), "alpine paired cold failed: " + s.error + " " + s.detail);
    }

    private void runAlpinePairedWarmPair(Context target) throws Exception {
        Path root = alpinePairedRoot(target);
        Properties p = loadProps(root.resolve("fixture.properties"));
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(root.resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        controller.reconcileAfterHostDeath(InstanceLifecycle.State.STOPPED);
        String[] order = (pairIndex % 2 == 1) ? new String[] {"fast", "full"} : new String[] {"full", "fast"};
        Path distroInputs = target.getFilesDir().toPath().resolve("distro-inputs");
        if (warmup) {
            runAlpineWarmupPair(target, store, controller, distroInputs, root.resolve("runtime"), p, order);
        }
        for (String v : order) {
            InstanceLifecycle.Instance inst = store.load(p.getProperty("full".equals(v) ? "fullId" : "fastId"));
            SampleData s = runSingleEngineBoot(
                    target, store, controller, distroInputs, root.resolve("runtime"),
                    inst, "uml", "warm_restart", pairIndex, ALPINE_PROMPT_TIMEOUT_MS, false);
            s.variant = v;
            s.pairIndex = pairIndex;
            emitSampleJson(s);
            require("PASS".equals(s.status), "alpine paired warm failed (" + v + "): " + s.error);
        }
    }

    private void runAlpinePairedWarmBatch(Context target, Bundle out) throws Exception {
        reportStage("alpine_paired_warm_batch");
        Path root = alpinePairedRoot(target);
        Properties p = loadProps(root.resolve("fixture.properties"));
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(root.resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        controller.reconcileAfterHostDeath(InstanceLifecycle.State.STOPPED);
        Path distroInputs = target.getFilesDir().toPath().resolve("distro-inputs");
        Path rtRoot = root.resolve("runtime");
        if (warmup) {
            runAlpineWarmupPair(target, store, controller, distroInputs, rtRoot, p, new String[] {"fast", "full"});
        }
        int passed = 0;
        for (int i = 0; i < count; i++) {
            int pIdx = startIter + i;
            String[] order = (pIdx % 2 == 1) ? new String[] {"fast", "full"} : new String[] {"full", "fast"};
            for (String v : order) {
                reportStage("alpine_warm_pair_" + pIdx + "_" + v);
                InstanceLifecycle.Instance inst = store.load(p.getProperty("full".equals(v) ? "fullId" : "fastId"));
                SampleData s = runSingleEngineBoot(
                        target, store, controller, distroInputs, rtRoot,
                        inst, "uml", "warm_restart", pIdx, ALPINE_PROMPT_TIMEOUT_MS, false);
                s.variant = v;
                s.pairIndex = pIdx;
                emitSampleJson(s);
                if ("PASS".equals(s.status)) passed++;
            }
        }
        out.putInt("alpine_warm_batch_passed", passed);
        out.putInt("alpine_warm_batch_expected", count * 2);
        require(passed == count * 2, "alpine paired warm batch partial: " + passed + "/" + (count * 2));
    }

    private void runAlpineWarmupPair(
            Context target,
            InstanceLifecycle.FileStore store,
            InstanceLifecycle.Controller controller,
            Path distroInputs,
            Path rtRoot,
            Properties props,
            String[] order) throws Exception {
        for (String v : order) {
            reportStage("alpine_warm_warmup_" + v);
            InstanceLifecycle.Instance inst = store.load(props.getProperty("full".equals(v) ? "fullId" : "fastId"));
            SampleData wu = runSingleEngineBoot(
                    target, store, controller, distroInputs, rtRoot,
                    inst, "uml", "warm_restart", 0, ALPINE_PROMPT_TIMEOUT_MS, false);
            require("PASS".equals(wu.status), "alpine warmup failed (" + v + "): " + wu.error);
        }
    }

    private void runAlpinePairedReconnect(Context target) throws Exception {
        reportStage("alpine_paired_reconnect");
        Path root = alpinePairedRoot(target);
        Properties p = loadProps(root.resolve("fixture.properties"));
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(root.resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        controller.reconcileAfterHostDeath(InstanceLifecycle.State.STOPPED);
        InstanceLifecycle.Instance fastInst = store.load(p.getProperty("fastId"));
        InstanceLifecycle.Instance fullInst = store.load(p.getProperty("fullId"));
        Path rtRoot = root.resolve("runtime");

        int passed = 0;
        int blockSize = 5;
        int blockIdx = 0;
        for (int start = 1; start <= count; start += blockSize) {
            blockIdx++;
            int end = Math.min(count, start + blockSize - 1);
            int blockCount = end - start + 1;
            String[] order = (blockIdx % 2 == 1) ? new String[] {"fast", "full"} : new String[] {"full", "fast"};
            SampleData[][] byVar = new SampleData[2][];
            for (int vIdx = 0; vIdx < order.length; vIdx++) {
                String varLabel = order[vIdx];
                InstanceLifecycle.Instance inst = "full".equals(varLabel) ? fullInst : fastInst;
                byVar[vIdx] = measureAlpineReconnectBlock(
                        target, store, controller, rtRoot, inst, varLabel, start, blockCount);
            }
            for (int offset = 0; offset < blockCount; offset++) {
                int pIdx = start + offset;
                SampleData s0 = byVar[0][offset];
                SampleData s1 = byVar[1][offset];
                emitSampleJson(s0);
                emitSampleJson(s1);
                if ("PASS".equals(s0.status)) passed++;
                if ("PASS".equals(s1.status)) passed++;
                assertTrueOrFail(pIdx, s0, s1);
            }
        }
        require(passed == count * 2, "alpine paired reconnect partial: " + passed + "/" + (count * 2));
    }

    private static void assertTrueOrFail(int pairIdx, SampleData a, SampleData b) {
        if (!"PASS".equals(a.status) || !"PASS".equals(b.status)) {
            throw new AssertionError("alpine reconnect failed at pair " + pairIdx);
        }
    }

    private SampleData[] measureAlpineReconnectBlock(
            Context target,
            InstanceLifecycle.FileStore store,
            InstanceLifecycle.Controller controller,
            Path runtimeRoot,
            InstanceLifecycle.Instance inst,
            String varLabel,
            int startPairIdx,
            int blockCount) throws Exception {
        String gen = InstanceLaunchGuard.begin(inst.id());
        require(gen != null, "alpine rec guard busy");
        InstanceLaunchSequence.beforeLaunch(
                controller, inst, InstanceLifecycle.ConcurrencyPolicy.SINGLE_RUNNING_INSTANCE);
        ExecutionSession session = null;
        SampleData[] outSamples = new SampleData[blockCount];
        try {
            Path rtDir = Files.createDirectories(runtimeRoot.resolve(inst.id()));
            session = new UmlInstanceLauncher(target, store).launch(paramsForAlpine(inst,
                    target.getFilesDir().toPath().resolve("distro-inputs"), rtDir));
            ExecutionSessionRegistry.LiveSession live = ExecutionSessionRegistry.getLiveSession(inst.id());
            require(live != null, "alpine rec missing live");
            awaitPromptAndBridge(live, session, inst.bridgeToken(), ALPINE_PROMPT_TIMEOUT_MS,
                    "w0105-arec-bridge-" + varLabel);
            String warmupEcho = runGuestCmd(live, "echo W0105_AREC_WARMUP", "__W0105_AWARM__", 15_000L);
            require(warmupEcho.contains("W0105_AREC_WARMUP"), "alpine rec warmup failed");

            // W02·03 (axis-2 G1): the reconnect iterations share one boot, so the calibration
            // facts are collected once and stamped on every sample of the block.
            GuestCpuFacts facts = collectGuestCpuFacts(live);
            LaunchTimeline recTimeline = ((UmlInstanceLauncher.Session) session).launchTimeline();

            for (int i = 0; i < blockCount; i++) {
                int pIdx = startPairIdx + i;
                live.setOutputListener(null);
                long t0 = SystemClock.elapsedRealtimeNanos();
                CountDownLatch latch = new CountDownLatch(1);
                String marker = "__W0105_AREC_" + varLabel + "_" + pIdx + "__";
                StringBuilder seen = new StringBuilder();
                live.setOutputListener(chunk -> {
                    if (chunk == null) return;
                    synchronized (seen) {
                        seen.append(chunk);
                        if (seen.indexOf(marker) >= 0) latch.countDown();
                    }
                });
                long reattachMs = Math.max(0L, (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L);
                live.sendBytes(("printf '%s%s\\n' '__W0105_AREC_' '" + varLabel + "_" + pIdx + "__'\n")
                        .getBytes(StandardCharsets.UTF_8));
                boolean ok = latch.await(15_000L, TimeUnit.MILLISECONDS);
                long roundtripMs = Math.max(0L, (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L);
                live.setOutputListener(null);
                SampleData s = new SampleData();
                s.engine = "uml";
                s.profile = "full".equals(varLabel) ? "full-smp-arm64" : "fast-up-arm64";
                s.variant = varLabel;
                s.pairIndex = pIdx;
                s.iteration = pIdx;
                s.distro = "alpine";
                s.distroVersion = "3.22.2";
                s.vcpu = inst.hardwareConfig().cpuCores();
                s.ramMb = inst.hardwareConfig().ramMegabytes();
                s.requestedVcpus = inst.hardwareConfig().cpuCores();
                s.resolvedVcpus = recTimeline != null ? recTimeline.resolvedVcpuCount() : null;
                s.guestOnlineCpuCount = facts.onlineCount;
                s.guestOnlineCpuList = facts.onlineCpus;
                s.guestAffinityCpuList = facts.affinityCpus;
                s.cpuPossibleList = facts.possibleCpus;
                s.cpuLimitSource = deriveCpuLimitSource(facts.onlineList, facts.affinityList, facts.cpuMax);
                s.interceptionMode = facts.interceptionMode;
                s.memTotalMb = facts.memTotalMb;
                s.memAvailableMb = facts.memAvailableMb;
                s.clockSource = facts.clockSource;
                s.networkMode = "offline";
                s.status = ok ? "PASS" : "TIMEOUT";
                s.t0ToShellReadyMs = roundtripMs;
                s.t0ToFirstCmdEchoMs = roundtripMs;
                s.reattachMs = reattachMs;
                s.roundtripMs = roundtripMs;
                s.credentialsOnlyReason = "HIT";
                // W02·03 (axis-2 G1): the real stop result is stamped after stopRuntime below,
                // never pre-written before the stop is observed.
                s.stopResult = null;
                s.detail = ok ? "ok" : "reconnect_timeout";
                outSamples[i] = s;
            }
            RuntimeProcessSupervisor.StopResult recStop = stopAnySession(session);
            ExecutionSessionRegistry.unregister(inst.id(), session);
            session = null;
            // W02·03 (axis-2 G1): stamp the observed stop on every sample of the block. An
            // UNCONFIRMED stop therefore reaches the strict validator as-is and invalidates
            // the block instead of passing as a pre-written CONFIRMED claim.
            for (SampleData stamped : outSamples) {
                if (stamped != null) {
                    stamped.stopResult = recStop.name();
                }
            }
        } finally {
            cleanupSessionSafely(session, store, controller, inst.id(), gen, null);
        }
        return outSamples;
    }

    // ---- QEMU Debian 13 reference (no QEMU optimizations) ----

    private void runQemuDebianRef(Context target, Bundle out) throws Exception {
        reportStage("qemu_debian_ref");
        Path root = target.getFilesDir().toPath().resolve("w0105-qemu-deb-ref");
        deleteTreeBestEffort(root);
        Path instancesDir = Files.createDirectories(root.resolve("instances"));
        Path rootsDir = Files.createDirectories(root.resolve("roots"));
        Path rtRoot = Files.createDirectories(root.resolve("runtime"));
        Path distroInputsDir = target.getFilesDir().toPath().resolve("distro-inputs");
        try {
            InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(instancesDir);
            InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
            InstanceLifecycle.Instance qDeb = createBenchInstance(
                    controller, rootsDir, "qemu", "debian", "13",
                    1024, DISK_QUOTA_8G_BYTES, "w0105-qemu-deb", null);
            SampleData fp = runSingleEngineBoot(
                    target, store, controller, distroInputsDir, rtRoot,
                    qDeb, "qemu", "first_provision", 1, 600_000L, true);
            fp.iteration = 1;
            emitSampleJson(fp);
            require("PASS".equals(fp.status), "qemu debian first provision failed: " + fp.error + " " + fp.detail);

            // Wait/ensure provisioning evidence recorded so subsequent boots hit fast path
            if (!store.load(qDeb.id()).isProvisionedFor(OfficialDebianCatalog.debian().sha256())) {
                controller.recordProvisioning(
                        qDeb.id(),
                        new InstanceLifecycle.ProvisioningEvidence(
                                1, OfficialDebianCatalog.debian().sha256(), System.currentTimeMillis()));
            }
            for (int i = 1; i <= count; i++) {
                SampleData cold = runSingleEngineBoot(
                        target, store, controller, distroInputsDir, rtRoot,
                        store.load(qDeb.id()), "qemu", "cold_provisioned", i, 180_000L, false);
                cold.iteration = i;
                emitSampleJson(cold);
                require("PASS".equals(cold.status), "qemu debian cold #" + i + " failed: " + cold.error);
            }
            out.putString("w0105_summary", "qemu_debian_reference_ok");
        } finally {
            deleteTreeBestEffort(root);
        }
    }

    private SampleData runSingleEngineBoot(
            Context target,
            InstanceLifecycle.FileStore store,
            InstanceLifecycle.Controller controller,
            Path distroInputsDir,
            Path runtimeRoot,
            InstanceLifecycle.Instance inst,
            String eng,
            String bucketName,
            int idx,
            long promptTimeoutMs,
            boolean isFirstProvision) {
        String distroId = inst.distro().id();
        String distroVer = inst.distro().version();
        int ramMb = inst.hardwareConfig().ramMegabytes();
        String profile = "uml".equals(eng)
                ? (inst.kernelProfile() != null ? inst.kernelProfile() : "fast-up-arm64")
                : "qemu";
        String gen = InstanceLaunchGuard.begin(inst.id());
        if (gen == null) {
            return SampleData.failure(eng, profile, distroId, distroVer, 1, ramMb, "offline",
                    idx, idx, bucketName, "launch_guard_busy", "guard busy");
        }
        ExecutionSession session = null;
        RuntimeProcessSupervisor.StopResult stopRes = null;
        try {
            InstanceLaunchSequence.beforeLaunch(
                    controller, inst, InstanceLifecycle.ConcurrencyPolicy.SINGLE_RUNNING_INSTANCE);
            Path rtDir = Files.createDirectories(runtimeRoot.resolve(inst.id()));
            String tarName = "debian".equals(distroId) ? DEBIAN_TAR : ALPINE_TAR;
            InstanceStrategyLauncher.LaunchParameters params = new InstanceStrategyLauncher.LaunchParameters(
                    inst.id(), inst.bridgeToken(), tarName, inst.rootVolume().toString(),
                    rtDir.toString(), distroInputsDir.toString(), inst.guestPassword(),
                    inst.hardwareConfig(), null, null, null, inst.hostname(),
                    inst.defaultUser(), inst.hasSudo(), null, inst.kernelProfile());
            long launchT0Ns = SystemClock.elapsedRealtimeNanos();
            if ("uml".equals(eng)) {
                session = new UmlInstanceLauncher(target, store).launch(params);
            } else {
                session = new QemuInstanceLauncher(
                        target, List.of(ALPINE_MANIFEST),
                        store.load(inst.id()).rootVolume().getParent().getParent().resolve("instances"))
                        .launch(params);
            }
            ExecutionSessionRegistry.LiveSession live = ExecutionSessionRegistry.getLiveSession(inst.id());
            require(live != null, "missing live session");

            awaitPromptAndBridge(live, session, inst.bridgeToken(), promptTimeoutMs,
                    "w0105-bridge-" + eng + "-" + idx);
            LaunchTimeline tl = extractTimeline(session);
            long shellMs = tl != null ? tl.elapsedMs(LaunchTimeline.Stage.SHELL_READY) : -1L;
            String echo = runGuestCmd(live, "echo W0105_OK_" + idx, "__W0105_OK_" + idx + "__", 20_000L);
            require(echo.contains("W0105_OK_" + idx), "echo failed");
            long echoMs = Math.max(Math.max(0L, shellMs),
                    (SystemClock.elapsedRealtimeNanos() - launchT0Ns) / 1_000_000L);

            if (isFirstProvision && "qemu".equals(eng)) {
                String qMark = runGuestCmd(
                        live,
                        "grep -Fqx 'provisioning_version=1' /var/lib/droidlayer/provisioned-v1 && echo QEMU_PROV_OK",
                        "__W0105_QMARK__",
                        15_000L);
                require(qMark.contains("QEMU_PROV_OK"), "qemu marker missing: " + qMark);
            }

            long bridgeMs = tl != null ? tl.elapsedMs(LaunchTimeline.Stage.BRIDGE_READY) : -1L;
            String cred = tl != null && tl.credentialsOnlyOutcome() != null
                    ? tl.credentialsOnlyOutcome().name() : null;

            // W02·03: guest CPU/memory calibration facts after every timed window.
            GuestCpuFacts facts = collectGuestCpuFacts(live);

            stopRes = stopAnySession(session);
            ExecutionSessionRegistry.unregister(inst.id(), session);
            session = null;
            if (stopRes != RuntimeProcessSupervisor.StopResult.CONFIRMED
                    && stopRes != RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED) {
                return SampleData.failure(eng, profile, distroId, distroVer,
                        inst.hardwareConfig().cpuCores(), ramMb, "offline",
                        idx, idx, bucketName, "stop_unconfirmed", "stop=" + stopRes);
            }

            SampleData s = new SampleData();
            s.engine = eng;
            s.profile = profile;
            s.bucket = bucketName;
            s.distro = distroId;
            s.distroVersion = distroVer;
            s.vcpu = inst.hardwareConfig().cpuCores();
            s.ramMb = ramMb;
            s.requestedVcpus = inst.hardwareConfig().cpuCores();
            s.resolvedVcpus = tl != null ? tl.resolvedVcpuCount() : null;
            s.guestOnlineCpuCount = facts.onlineCount;
            s.guestOnlineCpuList = facts.onlineCpus;
            s.guestAffinityCpuList = facts.affinityCpus;
            s.cpuPossibleList = facts.possibleCpus;
            s.cpuLimitSource = deriveCpuLimitSource(facts.onlineList, facts.affinityList, facts.cpuMax);
            s.interceptionMode = facts.interceptionMode;
            s.memTotalMb = facts.memTotalMb;
            s.memAvailableMb = facts.memAvailableMb;
            s.clockSource = facts.clockSource;
            s.networkMode = "offline";
            s.iteration = idx;
            s.pairIndex = idx;
            s.status = "PASS";
            s.t0ToBridgeReadyMs = bridgeMs >= 0 ? bridgeMs : null;
            s.t0ToShellReadyMs = shellMs >= 0 ? shellMs : null;
            s.t0ToFirstCmdEchoMs = echoMs;
            s.credentialsOnlyReason = cred;
            s.stopResult = stopRes.name();
            s.detail = "ok";
            return s;
        } catch (Throwable failure) {
            String msg = sanitizeDetail(failure.getMessage());
            boolean to = msg != null && msg.toLowerCase(Locale.ROOT).contains("timeout");
            SampleData s = SampleData.failure(eng, profile, distroId, distroVer,
                    inst.hardwareConfig().cpuCores(), ramMb, "offline",
                    idx, idx, bucketName, failure.getClass().getSimpleName(), msg);
            s.status = to ? "TIMEOUT" : "FAIL";
            return s;
        } finally {
            cleanupSessionSafely(session, store, controller, inst.id(), gen, null);
        }
    }

    private static RuntimeProcessSupervisor.StopResult stopAnySession(ExecutionSession session) {
        if (session instanceof RuntimeOwnedSession owned) {
            return owned.stopRuntime(STOP_GRACE_MS);
        }
        try {
            session.terminate();
        } catch (IOException ignored) {
        }
        session.close();
        return RuntimeProcessSupervisor.StopResult.CONFIRMED;
    }

    private static InstanceLifecycle.Instance createBenchInstance(
            InstanceLifecycle.Controller controller,
            Path rootsDir,
            String eng,
            String distroId,
            String distroVersion,
            int ramMb,
            long diskBytes,
            String hostname,
            UmlDistroCapabilityCatalog.KernelProfile profile) throws IOException {
        return createBenchInstance(
                controller, rootsDir, eng, distroId, distroVersion, ramMb, diskBytes, hostname, profile, 1);
    }

    private static InstanceLifecycle.Instance createBenchInstance(
            InstanceLifecycle.Controller controller,
            Path rootsDir,
            String eng,
            String distroId,
            String distroVersion,
            int ramMb,
            long diskBytes,
            String hostname,
            UmlDistroCapabilityCatalog.KernelProfile profile,
            int cpuCores) throws IOException {
        Files.createDirectories(rootsDir);
        Path volume = rootsDir.resolve(hostname + "-" + UUID.randomUUID() + ".raw");
        if ("qemu".equals(eng)) {
            writeQemuEmptyRootVolume(volume, diskBytes);
        } else {
            Files.createFile(volume);
        }
        ExecutionPolicyContract.InstanceExecutionIdentity identity = "uml".equals(eng)
                ? ExecutionPolicyContract.InstanceExecutionIdentity.explicit(
                        FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                        StorageContract.RootVolumeFormat.RAW_SPARSE)
                : ExecutionPolicyContract.InstanceExecutionIdentity.explicit(
                        FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
                        StorageContract.RootVolumeFormat.RAW_SPARSE);
        String profileId = profile != null
                ? UmlKernelPayloadContract.descriptorFor(profile).profileId() : null;
        InstanceLifecycle.Instance created = controller.create(
                new InstanceLifecycle.DistroReference(distroId, distroVersion),
                volume,
                VmHardwareConfig.builder()
                        .cpuCores(cpuCores)
                        .ramMegabytes(ramMb)
                        .diskCapacityBytes(diskBytes)
                        .gpuAccelerationEnabled(false)
                        .build(),
                new InstanceUserConfig(InstanceUserConfig.DEFAULT_ROOT_USER, "orchestellaqa", false, hostname),
                identity,
                profileId);
        controller.beginProvisioning(created.id());
        return controller.completeProvisioning(created.id());
    }

    private static void writeQemuEmptyRootVolume(Path volume, long sizeBytes) throws IOException {
        try (SeekableByteChannel ch = Files.newByteChannel(
                volume, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            byte[] sig = GuestRuntimeProvisioner.ROOT_VOLUME_CREATION_SIGNATURE
                    .getBytes(StandardCharsets.US_ASCII);
            ch.write(ByteBuffer.wrap(sig));
            ch.position(sizeBytes - 1L);
            ch.write(ByteBuffer.wrap(new byte[] {0}));
        }
    }

    private static void stageAlpineIfMissing(Context target, Path destination) throws Exception {
        Files.createDirectories(destination.getParent());
        if (Files.isRegularFile(destination) && Files.size(destination) == ALPINE_SIZE_BYTES) {
            return;
        }
        byte[] buf = new byte[65_536];
        try (InputStream in = PackagedAssetStreams.openResource(target, ALPINE_TAR);
                OutputStream out = Files.newOutputStream(
                        destination, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) out.write(buf, 0, n);
            }
        }
    }

    private static InstanceStrategyLauncher.LaunchParameters paramsForDebian(
            InstanceLifecycle.Instance inst, Path distroInputsDir, Path instanceRuntimeDir) {
        return new InstanceStrategyLauncher.LaunchParameters(
                inst.id(), inst.bridgeToken(), DEBIAN_TAR, inst.rootVolume().toString(),
                instanceRuntimeDir.toString(), distroInputsDir.toString(), inst.guestPassword(),
                inst.hardwareConfig(), null, null, null, inst.hostname(),
                inst.defaultUser(), inst.hasSudo(), null, inst.kernelProfile());
    }

    private static InstanceStrategyLauncher.LaunchParameters paramsForAlpine(
            InstanceLifecycle.Instance inst, Path distroInputsDir, Path instanceRuntimeDir) {
        return new InstanceStrategyLauncher.LaunchParameters(
                inst.id(), inst.bridgeToken(), ALPINE_TAR, inst.rootVolume().toString(),
                instanceRuntimeDir.toString(), distroInputsDir.toString(), inst.guestPassword(),
                inst.hardwareConfig(), null, null, null, inst.hostname(),
                inst.defaultUser(), inst.hasSudo(), null, inst.kernelProfile());
    }

    private static LaunchTimeline extractTimeline(ExecutionSession session) {
        if (session instanceof UmlInstanceLauncher.Session umlSession) {
            return umlSession.launchTimeline();
        }
        if (session instanceof QemuInstanceLauncher.Session qemuSession) {
            return qemuSession.launchTimeline();
        }
        return null;
    }

    private static Properties loadProps(Path propsPath) throws IOException {
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(propsPath)) {
            p.load(in);
        }
        return p;
    }

    private static void awaitPromptAndBridge(
            ExecutionSessionRegistry.LiveSession live,
            ExecutionSession session,
            String bridgeToken,
            long promptTimeoutMs,
            String threadName) throws Exception {
        AtomicReference<Throwable> bridgeErr = new AtomicReference<>();
        CountDownLatch bridgeDone = new CountDownLatch(1);
        Thread bridgeThread = new Thread(() -> {
            try {
                authenticateBridge(session, bridgeToken);
            } catch (Throwable t) {
                bridgeErr.set(t);
            } finally {
                bridgeDone.countDown();
            }
        }, threadName);
        bridgeThread.setDaemon(true);
        bridgeThread.start();

        awaitPrompt(live, promptTimeoutMs);
        if (!bridgeDone.await(BRIDGE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw new IOException("bridge-auth-timeout");
        }
        if (bridgeErr.get() != null) {
            Throwable t = bridgeErr.get();
            throw (t instanceof Exception e) ? e : new IOException("bridge-error", t);
        }
    }

    private static void cleanupSessionSafely(
            ExecutionSession session,
            InstanceLifecycle.FileStore store,
            InstanceLifecycle.Controller controller,
            String instanceId,
            String generation,
            Context fgContextOrNull) {
        if (session != null) {
            try {
                stopAnySession(session);
            } catch (Throwable ignored) {
            }
            ExecutionSessionRegistry.unregister(instanceId, session);
        }
        if (fgContextOrNull != null) {
            OrchestellaForegroundService.stop(fgContextOrNull, instanceId, generation);
        }
        InstanceLaunchGuard.end(instanceId, generation);
        reconcileStopState(store, controller, instanceId);
    }

    private static void reconcileStopState(
            InstanceLifecycle.FileStore store,
            InstanceLifecycle.Controller controller,
            String instanceId) {
        try {
            InstanceLifecycle.Instance cur = store.load(instanceId);
            if (cur.state() == InstanceLifecycle.State.RUNNING
                    || cur.state() == InstanceLifecycle.State.SUSPENDED) {
                controller.recordNormalGuestStop(instanceId);
            } else if (cur.state() == InstanceLifecycle.State.CRASHED
                    || cur.state() == InstanceLifecycle.State.INTERRUPTED) {
                controller.resetToStopped(instanceId);
            }
        } catch (IOException ignored) {
        }
    }

    private static void clearRules(PortForwardingManager mgr) throws IOException {
        for (PortForwardingRule rule : List.copyOf(mgr.listRules())) {
            mgr.removeRule(rule.id());
        }
    }

    private static void awaitForegroundLease(int expectedCount, boolean expectedWake, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            OrchestellaForegroundService.LeaseSnapshot snap = OrchestellaForegroundService.leaseSnapshot();
            if (snap.activeCount() >= expectedCount && snap.wakeLockHeld() == expectedWake) {
                return;
            }
            SystemClock.sleep(50L);
        }
        OrchestellaForegroundService.LeaseSnapshot snap = OrchestellaForegroundService.leaseSnapshot();
        require(snap.activeCount() >= expectedCount && snap.wakeLockHeld() == expectedWake,
                "foreground lease mismatch: count=" + snap.activeCount() + " wake=" + snap.wakeLockHeld());
    }

    private static void assertZeroState(String instanceId, Path umlRootVolume) {
        require(ExecutionSessionRegistry.get(instanceId) == null, "session leaked");
        require(!InstanceLaunchGuard.isInFlight(instanceId), "guard leaked");
        if (umlRootVolume != null) {
            require(!UmlRootReservationRegistry.defaultRegistry().isReserved(umlRootVolume),
                    "root reservation leaked");
        }
        require(UmlInstanceBudget.defaultBudget().committedStandaloneMb() == 0, "budget leaked");
        require(LoopbackEndpointRegistry.defaultRegistry().activeEndpointCount() == 0, "endpoint leaked");
    }

    private String awaitSystemdActive(ExecutionSessionRegistry.LiveSession live, long timeoutMs)
            throws Exception {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        String last = "";
        while (SystemClock.elapsedRealtime() < deadline) {
            last = runGuestCmd(
                    live,
                    "printf 'MU=%s;GA=%s;SR=%s\\n' "
                            + "\"$(systemctl is-active multi-user.target 2>/dev/null || echo pending)\" "
                            + "\"$(systemctl is-active orchestella-guest-agent.service 2>/dev/null || echo pending)\" "
                            + "\"$(cat /run/orchestella/systemd-ready 2>/dev/null || echo pending)\"",
                    "__W0105_SD__",
                    10_000L);
            if (last.contains("MU=active")
                    && last.contains("GA=active")
                    && last.contains("SR=SYSTEMD_READY")) {
                return last;
            }
            SystemClock.sleep(500L);
        }
        throw new IOException("systemd multi-user did not become active: " + last);
    }

    private long readGuestUptimeMs(ExecutionSessionRegistry.LiveSession live) throws Exception {
        String out = runGuestCmd(live, "cut -d' ' -f1 /proc/uptime", "__W0105_UP__", 10_000L);
        String cleaned = ANSI_ESCAPE_PATTERN.matcher(out).replaceAll("");
        for (String line : cleaned.split("\\r?\\n")) {
            String t = line.trim();
            if (t.matches("\\d+(?:\\.\\d+)?")) {
                return Math.round(Double.parseDouble(t) * 1000.0);
            }
        }
        throw new IOException("unable to parse uptime: " + out);
    }

    private String runGuestCmd(
            ExecutionSessionRegistry.LiveSession live,
            String command,
            String sentinel,
            long timeoutMs) throws Exception {
        String halfA = sentinel + "_";
        String halfB = "END";
        String endToken = halfA + halfB;
        CountDownLatch latch = new CountDownLatch(1);
        StringBuilder captured = new StringBuilder();
        live.setOutputListener(chunk -> {
            if (chunk == null) return;
            synchronized (captured) {
                captured.append(chunk);
                if (captured.indexOf(endToken) >= 0) {
                    latch.countDown();
                }
            }
        });
        try {
            // A package hook can flush the TTY input queue. Keep the trailer
            // in the same parsed command as this long-running transaction.
            String separator = "__W0207_PACKAGES__".equals(sentinel) ? "; " : "\n";
            String full = command + separator + "printf '\\n%s%s\\n' '" + halfA + "' '" + halfB + "'\n";
            live.sendBytes(full.getBytes(StandardCharsets.UTF_8));
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                synchronized (captured) {
                    int start = Math.max(0, captured.length() - MAX_TIMEOUT_TAIL_CHARS);
                    throw new IOException("timeout waiting for " + endToken + ", seen=" + captured.substring(start));
                }
            }
            synchronized (captured) {
                return captured.toString();
            }
        } finally {
            live.setOutputListener(null);
        }
    }

    private static BridgeClient authenticateBridge(ExecutionSession session, String token)
            throws IOException {
        BridgeClient bridge = session.bridgeClient();
        require(bridge != null, "bridge-null");
        bridge.startResponsePump(
                req -> "ORCHESTELLA/ERROR unsupported-command\n",
                5_000L,
                BridgeClient.DEFAULT_STARTUP_TIMEOUT_MS,
                2_000L,
                BridgeClient.DEFAULT_STARTUP_SETTLE_TIMEOUT_MS);
        boolean authed = bridge.handshake(token).accepted();
        BridgeConnector.notifyAuthenticated(session.launchStageObserver(), authed);
        require(authed, "bridge handshake rejected");
        require(bridge.ping().accepted(), "bridge ping failed");
        return bridge;
    }

    private static void awaitPrompt(ExecutionSessionRegistry.LiveSession live, long timeoutMs)
            throws IOException {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (live.holder().getScreenModel().hasObservedShellPrompt()) {
                return;
            }
            if (!live.isAlive()) {
                throw new IOException("session exited before shell prompt");
            }
            SystemClock.sleep(10L);
        }
        throw new IOException("shell prompt timeout (" + timeoutMs + "ms)");
    }

    private static int pickFreeUserPort(String instanceId, int... avoid) throws IOException {
        int derived = GatewaySlotArbiter.derivedPort(instanceId);
        for (int attempt = 0; attempt < 16; attempt++) {
            int candidate;
            try (ServerSocket socket = new ServerSocket()) {
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress("127.0.0.1", 0));
                candidate = socket.getLocalPort();
            }
            if (PortForwardingRule.isReservedHostPort(candidate) || candidate == derived) continue;
            boolean clash = false;
            for (int f : avoid) {
                if (candidate == f) {
                    clash = true;
                    break;
                }
            }
            if (!clash) return candidate;
        }
        throw new IOException("no free user port available");
    }

    private static boolean isBound(int port) throws IOException {
        try (Socket probe = new Socket()) {
            probe.connect(new InetSocketAddress("127.0.0.1", port), 300);
            return true;
        } catch (IOException ignored) {
        }
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress("127.0.0.1", port));
            return false;
        } catch (BindException bound) {
            return true;
        }
    }

    private static String readHttpWithRetry(int hostPort, long timeoutMs) throws IOException {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        IOException lastErr = null;
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                String resp = readHttp(hostPort);
                if (!resp.isEmpty()) return resp;
            } catch (IOException err) {
                lastErr = err;
            }
            SystemClock.sleep(150L);
        }
        throw lastErr != null ? lastErr : new IOException("http retry timeout");
    }

    private static String readHttp(int hostPort) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", hostPort), 2_000);
            socket.setSoTimeout(4_000);
            var output = socket.getOutputStream();
            output.write("GET / HTTP/1.0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            output.flush();
            InputStream input = socket.getInputStream();
            ByteArrayOutputStream raw = new ByteArrayOutputStream();
            byte[] chunk = new byte[1_024];
            int contentLength = -1;
            int headerEnd = -1;
            while (raw.size() < 4_096) {
                int read = input.read(chunk);
                if (read == -1) break;
                raw.write(chunk, 0, read);
                String text = new String(raw.toByteArray(), StandardCharsets.US_ASCII);
                if (headerEnd < 0) {
                    int sep = text.indexOf("\r\n\r\n");
                    if (sep >= 0) {
                        headerEnd = sep + 4;
                        Matcher matcher = Pattern.compile("(?im)^Content-Length:[ \\t]*(\\d+)\\r?$")
                                .matcher(text.substring(0, sep));
                        if (matcher.find()) {
                            contentLength = Integer.parseInt(matcher.group(1));
                        }
                    }
                }
                if (headerEnd >= 0 && contentLength >= 0 && raw.size() >= headerEnd + contentLength) {
                    return text.substring(0, headerEnd + contentLength);
                }
            }
            return new String(raw.toByteArray(), StandardCharsets.US_ASCII);
        }
    }

    private static void verifyNoTempResidue(Path rootsDir, Path runtimeDir) throws IOException {
        if (Files.isDirectory(rootsDir)) {
            try (var stream = Files.list(rootsDir)) {
                for (Path p : stream.collect(Collectors.toList())) {
                    require(!p.getFileName().toString().contains(".part"), "leftover .part volume");
                }
            }
        }
        if (Files.isDirectory(runtimeDir)) {
            try (var stream = Files.list(runtimeDir)) {
                for (Path p : stream.collect(Collectors.toList())) {
                    String name = p.getFileName().toString();
                    require(
                            !name.startsWith("boot-creds-")
                                    && !name.startsWith("uml-prov-")
                                    && !name.startsWith("passt-"),
                            "leftover temp dir/file: " + name);
                }
            }
        }
    }

    private static void deleteTreeBestEffort(Path dir) throws IOException {
        if (dir == null || Files.notExists(dir)) return;
        try (var walk = Files.walk(dir)) {
            List<Path> paths = walk.sorted((a, b) -> b.compareTo(a)).collect(Collectors.toList());
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static String extractResultLine(String full, String prefix) {
        String cleaned = ANSI_ESCAPE_PATTERN.matcher(full).replaceAll("");
        for (String line : cleaned.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith(prefix)) return trimmed;
        }
        return "";
    }

    private static String extractField(String line, String key) {
        int idx = line.indexOf(key);
        if (idx < 0) return "";
        int start = idx + key.length();
        int end = line.indexOf(';', start);
        return end < 0 ? line.substring(start).trim() : line.substring(start, end).trim();
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }

    private static String sha256File(Path path) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[65_536];
        try (InputStream in = Files.newInputStream(path)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) md.update(buf, 0, n);
            }
        }
        return toHex(md.digest());
    }

    private static String sha256Bytes(byte[] data) throws Exception {
        return toHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static String toHex(byte[] digest) {
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    private static int parsePositiveInt(String raw, int fallback) {
        try {
            int v = Integer.parseInt(raw);
            return v > 0 ? v : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String sanitizeDetail(String detail) {
        if (detail == null) return null;
        String clean = detail.replace('\n', ' ').replace('\r', ' ').trim();
        if (clean.length() > 160) clean = clean.substring(0, 160);
        return clean.isEmpty() ? null : clean;
    }

    private void emitSampleJson(SampleData sample) {
        Bundle status = new Bundle();
        status.putString("w0105_sample_json", sample.toJson());
        sendStatus(0, status);
    }

    private void reportStage(String next) {
        this.stage = next;
        Bundle b = new Bundle();
        b.putString("w0105_stage", next);
        sendStatus(0, b);
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    /** W02·03: guest CPU/memory facts collected inside one live boot's login context. */
    private static final class GuestCpuFacts {
        Integer onlineCount;
        String onlineList;
        String possibleList;
        String affinityList;
        String cpuMax;
        Integer nproc;
        Integer memTotalMb;
        Integer memAvailableMb;
        String interceptionMode;
        String clockSource;
        /** Expanded integer CPU sets so the sample JSON matches the strict-validator contract. */
        java.util.List<Integer> onlineCpus;
        java.util.List<Integer> affinityCpus;
        java.util.List<Integer> possibleCpus;
    }

    private static final java.util.concurrent.atomic.AtomicLong GUEST_FACT_SEQ =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * Reads one guest fact through the live shell and returns the value tagged at line
     * start, so the pty echo of the typed command can never be confused with the output.
     * Any failure yields null: CPU facts are calibration evidence, never launch gates.
     */
    private String taggedGuestRead(ExecutionSessionRegistry.LiveSession live, String tag, String expr) {
        try {
            long seq = GUEST_FACT_SEQ.incrementAndGet();
            String out = runGuestCmd(
                    live,
                    "echo \"" + tag + "=$(" + expr + ")\"",
                    "__W0105_FACTS_" + seq + "__",
                    15_000L);
            if (out == null) return null;
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("^" + java.util.regex.Pattern.quote(tag) + "=(.*)$", java.util.regex.Pattern.MULTILINE)
                    .matcher(out);
            if (!matcher.find()) return null;
            String value = matcher.group(1).trim();
            return value.isEmpty() ? null : value;
        } catch (Throwable failure) {
            return null;
        }
    }

    private GuestCpuFacts collectGuestCpuFacts(ExecutionSessionRegistry.LiveSession live) {
        GuestCpuFacts facts = new GuestCpuFacts();
        facts.onlineList = taggedGuestRead(live, "CPUFACTS_ONLINE",
                "cat /sys/devices/system/cpu/online 2>/dev/null");
        facts.possibleList = taggedGuestRead(live, "CPUFACTS_POSSIBLE",
                "cat /sys/devices/system/cpu/possible 2>/dev/null");
        facts.affinityList = taggedGuestRead(live, "CPUFACTS_ALLOWED",
                "awk '/^Cpus_allowed_list:/{print $2}' /proc/self/status 2>/dev/null");
        String nprocOut = taggedGuestRead(live, "CPUFACTS_NPROC",
                "nproc 2>/dev/null || getconf _NPROCESSORS_ONLN 2>/dev/null");
        facts.nproc = parseIntSafe(nprocOut);
        String memOut = taggedGuestRead(live, "CPUFACTS_MEM",
                "awk '/^MemTotal:/{t=$2}/^MemAvailable:/{a=$2}END{printf \"%d %d\", t, a}' /proc/meminfo 2>/dev/null");
        if (memOut != null) {
            String[] parts = memOut.split("\\s+");
            Integer totalKb = parts.length >= 1 ? parseIntSafe(parts[0]) : null;
            Integer availableKb = parts.length >= 2 ? parseIntSafe(parts[1]) : null;
            facts.memTotalMb = totalKb != null ? Math.round(totalKb / 1024f) : null;
            facts.memAvailableMb = availableKb != null ? Math.round(availableKb / 1024f) : null;
        }
        String modeOut = taggedGuestRead(live, "CPUFACTS_MODE",
                "dmesg 2>/dev/null | grep -m1 'Userspace mode'");
        if (modeOut != null && modeOut.contains("Userspace mode:")) {
            String mode = modeOut.substring(modeOut.indexOf("Userspace mode:")
                    + "Userspace mode:".length()).trim();
            facts.interceptionMode = mode.isEmpty() ? null : mode;
        }
        facts.cpuMax = taggedGuestRead(live, "CPUFACTS_CPUMAX",
                "cat /sys/fs/cgroup/cpu.max 2>/dev/null");
        facts.clockSource = "SystemClock.elapsedRealtimeNanos";
        java.util.Set<Integer> online = expandCpuRange(facts.onlineList);
        facts.onlineCount = online.isEmpty() ? null : online.size();
        // W02·03 axis-1 review: emit the expanded integer arrays (not the raw range strings)
        // so every PASS row matches the strict validator's list-of-int contract.
        facts.onlineCpus = java.util.List.copyOf(online);
        facts.affinityCpus = java.util.List.copyOf(expandCpuRange(facts.affinityList));
        facts.possibleCpus = java.util.List.copyOf(expandCpuRange(facts.possibleList));
        return facts;
    }

    private static Integer parseIntSafe(String text) {
        if (text == null) return null;
        try {
            return Integer.valueOf(text.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /** Expands {@code "0-3,8"} into the concrete CPU set; unparseable input yields an empty set. */
    private static java.util.Set<Integer> expandCpuRange(String spec) {
        java.util.Set<Integer> cpus = new java.util.TreeSet<>();
        if (spec == null || spec.isBlank()) return cpus;
        try {
            for (String part : spec.trim().split(",")) {
                int dash = part.indexOf('-');
                if (dash >= 0) {
                    int lo = Integer.parseInt(part.substring(0, dash).trim());
                    int hi = Integer.parseInt(part.substring(dash + 1).trim());
                    if (lo >= 0 && hi >= lo && hi - lo < 4096) {
                        for (int cpu = lo; cpu <= hi; cpu++) cpus.add(cpu);
                    }
                } else if (!part.isBlank()) {
                    cpus.add(Integer.parseInt(part.trim()));
                }
            }
        } catch (NumberFormatException ignored) {
            return java.util.Set.of();
        }
        return cpus;
    }

    /**
     * Derives the guest CPU limit source: the login-context affinity mask differing from
     * the online list means affinity, a non-"max" cgroup v2 cpu.max quota means cgroup,
     * and unknown inputs stay unknown instead of being silently called "none".
     */
    private static String deriveCpuLimitSource(String onlineList, String affinityList, String cpuMax) {
        if (onlineList == null || affinityList == null) return null;
        java.util.Set<Integer> online = expandCpuRange(onlineList);
        java.util.Set<Integer> allowed = expandCpuRange(affinityList);
        if (online.isEmpty() || allowed.isEmpty()) return "unknown";
        if (!online.equals(allowed)) return "affinity";
        if (cpuMax != null && !cpuMax.isBlank() && !cpuMax.trim().startsWith("max")) return "cgroup";
        return "none";
    }

    private static final class SampleData {
        String bucket;
        String variant;
        int pairIndex;
        int iteration;
        String engine;
        String profile;
        String distro;
        String distroVersion;
        int vcpu;
        int ramMb;
        String networkMode;
        String status;
        Integer requestedVcpus;
        Integer resolvedVcpus;
        Integer guestOnlineCpuCount;
        java.util.List<Integer> guestOnlineCpuList;
        java.util.List<Integer> guestAffinityCpuList;
        java.util.List<Integer> cpuPossibleList;
        String cpuLimitSource;
        String interceptionMode;
        String clockSource;
        Integer memTotalMb;
        Integer memAvailableMb;
        String netStateObserved;
        Long t0ToBridgeReadyMs;
        Long t0ToSystemdReadyMs;
        Long t0ToShellReadyMs;
        Long t0ToFirstCmdEchoMs;
        Long t0ToDockerDaemonReadyMs;
        Long t0ToContainerHttpReadyMs;
        Long reattachMs;
        Long roundtripMs;
        String credentialsOnlyReason;
        String stopResult;
        String error;
        String detail;

        static SampleData failure(
                String eng, String profile, String distro, String distroVer, int vcpu, int ramMb,
                String netMode, int iter, int pairIdx, String bucket, String err, String detail) {
            SampleData s = new SampleData();
            s.engine = eng;
            s.profile = profile;
            s.distro = distro;
            s.distroVersion = distroVer;
            s.vcpu = vcpu;
            s.ramMb = ramMb;
            s.networkMode = netMode;
            s.iteration = iter;
            s.pairIndex = pairIdx;
            s.bucket = bucket;
            s.status = "FAIL";
            s.error = err;
            s.detail = sanitizeDetail(detail);
            return s;
        }

        String toJson() {
            StringBuilder sb = new StringBuilder(320);
            sb.append('{');
            addStr(sb, "bucket", bucket, true);
            addStr(sb, "variant", variant, false);
            addInt(sb, "pair_index", pairIndex);
            addInt(sb, "iteration", iteration);
            addStr(sb, "engine", engine, false);
            addStr(sb, "profile", profile, false);
            addStr(sb, "distro", distro, false);
            addStr(sb, "distro_version", distroVersion, false);
            addInt(sb, "vcpu", vcpu);
            addInt(sb, "ram_mb", ramMb);
            addNum(sb, "requested_vcpus", requestedVcpus == null ? null : Long.valueOf(requestedVcpus));
            addNum(sb, "resolved_vcpus", resolvedVcpus == null ? null : Long.valueOf(resolvedVcpus));
            addNum(sb, "guest_online_cpu_count",
                    guestOnlineCpuCount == null ? null : Long.valueOf(guestOnlineCpuCount));
            addIntList(sb, "guest_online_cpu_list", guestOnlineCpuList);
            addIntList(sb, "guest_affinity_cpu_list", guestAffinityCpuList);
            addIntList(sb, "cpu_possible_list", cpuPossibleList);
            addStr(sb, "cpu_limit_source", cpuLimitSource, false);
            addStr(sb, "interception_mode", interceptionMode, false);
            addStr(sb, "clock_source", clockSource, false);
            addNum(sb, "mem_total_mb", memTotalMb == null ? null : Long.valueOf(memTotalMb));
            addNum(sb, "mem_available_mb", memAvailableMb == null ? null : Long.valueOf(memAvailableMb));
            addStr(sb, "net_state_observed", netStateObserved, false);
            addStr(sb, "network_mode", networkMode, false);
            addStr(sb, "status", status, false);
            addNum(sb, "t0_to_bridge_ready_ms", t0ToBridgeReadyMs);
            addNum(sb, "t0_to_systemd_ready_ms", t0ToSystemdReadyMs);
            addNum(sb, "t0_to_shell_ready_ms", t0ToShellReadyMs);
            addNum(sb, "t0_to_first_cmd_echo_ms", t0ToFirstCmdEchoMs);
            addNum(sb, "t0_to_docker_daemon_ready_ms", t0ToDockerDaemonReadyMs);
            addNum(sb, "t0_to_container_http_ready_ms", t0ToContainerHttpReadyMs);
            addNum(sb, "reattach_ms", reattachMs);
            addNum(sb, "roundtrip_ms", roundtripMs);
            addStr(sb, "credentials_only_reason", credentialsOnlyReason, false);
            addStr(sb, "stop_result", stopResult, false);
            addStr(sb, "error", error, false);
            addStr(sb, "detail", detail, false);
            sb.append('}');
            return sb.toString();
        }

        private static void addStr(StringBuilder sb, String k, String v, boolean first) {
            if (!first) sb.append(',');
            sb.append('"').append(k).append("\":");
            if (v == null) sb.append("null");
            else sb.append('"').append(esc(v)).append('"');
        }

        private static void addInt(StringBuilder sb, String k, int v) {
            sb.append(",\"").append(k).append("\":").append(v);
        }

        private static void addNum(StringBuilder sb, String k, Long v) {
            sb.append(",\"").append(k).append("\":").append(v == null ? "null" : v.toString());
        }

        /** W02·03: serializes an integer CPU list as a JSON array (null when unobserved). */
        private static void addIntList(StringBuilder sb, String k, java.util.List<Integer> v) {
            sb.append(",\"").append(k).append("\":");
            if (v == null) {
                sb.append("null");
                return;
            }
            sb.append('[');
            for (int i = 0; i < v.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(v.get(i));
            }
            sb.append(']');
        }

        private static String esc(String text) {
            StringBuilder out = new StringBuilder(text.length() + 8);
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                switch (c) {
                    case '"' -> out.append("\\\"");
                    case '\\' -> out.append("\\\\");
                    case '\n' -> out.append("\\n");
                    case '\r' -> out.append("\\r");
                    case '\t' -> out.append("\\t");
                    default -> {
                        if (c < 0x20) out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                        else out.append(c);
                    }
                }
            }
            return out.toString();
        }
    }
}
