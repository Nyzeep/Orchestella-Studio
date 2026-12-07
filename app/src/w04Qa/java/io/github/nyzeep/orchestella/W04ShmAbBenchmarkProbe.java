package io.github.nyzeep.orchestella;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.util.Base64;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;
import androidx.test.uiautomator.UiDevice;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.runtime.contract.PointerEvent;
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig;
import io.github.nyzeep.orchestella.runtime.engineuml.GuestFeatureBundleExtractor;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuBackendSupervisor;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlKernelPayloadContract;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlPersistentGuestScripts;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlShmDisplayChannel;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlShmDisplayLayout;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Isolated QA benchmark instrumentation for Wave 04.10 real-device paired AB/BA verification of
 * UML 3-slot Mailbox SHM vs 60 FPS RFB ZRLE across 4 scenarios ({@code static}, {@code terminal},
 * {@code drag}, {@code blender_3d}) in {@code io.github.nyzeep.orchestella.qa.w04}.
 *
 * <p>Strictly enforces Orchestella QA conventions:
 * <ul>
 *   <li>NEVER modifies {@code DesktopPresentationGate}.</li>
 *   <li>NEVER counts a silent SHM-to-ZRLE fallback as an SHM sample.</li>
 *   <li>NEVER sets {@code MESA_GL_VERSION_OVERRIDE} or {@code MESA_GLES_VERSION_OVERRIDE}.</li>
 *   <li>NEVER logs or serializes raw device serials, {@code Build.MODEL}, {@code bridgeToken},
 *       {@code gpu.token}, or non-loopback IPs.</li>
 * </ul>
 */
public final class W04ShmAbBenchmarkProbe extends Instrumentation {
    private static final String TAG = "W04ShmAbBenchProbe";
    private static final String QA_PACKAGE = "io.github.nyzeep.orchestella.qa.w04";
    private static final String SCHEMA = "orchestella-w04-10-shm-ab-benchmark-v1";
    private static final String RESULT_FILE_NAME = "w04-10-probe-result.json";
    private static final String JSONL_FILE_NAME = "w04-10-ab-results.jsonl";
    private static final String DEMO_READY_FLAG_NAME = "w04-10-demo-ready.flag";
    private static final String RESULT_BUNDLE_KEY = "w04_10_result";

    private static final String SHOT_SHM_DESKTOP = "w04-10-shm-desktop.png";
    private static final String SHOT_SHM_BLENDER = "w04-10-shm-blender.png";
    private static final String SHOT_ZRLE_BLENDER = "w04-10-zrle-blender.png";

    private static final String GUEST_SHM_CAPTURE_BIN = "/usr/local/lib/orchestella/orchestella-shm-capture";
    private static final String GUEST_SHM_FILE = "/run/orchestella/display-hostfs/display.shm";
    private static final String BLENDER_WORK_DIR = "/tmp/w04-10-bench";
    private static final String BLENDER_ROTATE_SCRIPT = BLENDER_WORK_DIR + "/rotate_viewport.py";
    private static final String BLENDER_READY_FILE = "/tmp/w0410_blender_ready";

    private static final int DEFAULT_ROUNDS = 3;
    private static final int DEFAULT_BENCH_SECONDS = 20;
    private static final int DEFAULT_COOLDOWN_SECONDS = 4;
    private static final int DEFAULT_TARGET_WIDTH = 1280;
    private static final int DEFAULT_TARGET_HEIGHT = 720;
    private static final int MIN_BLENDER_RAM_MB = 3072;
    private static final int DEFAULT_DESKTOP_RAM_MB = 2048;
    private static final long DEFAULT_DEBIAN_DISK_BYTES = 6L * 1024L * 1024L * 1024L;
    private static final double OVERDUE_60HZ_THRESHOLD_MS = 16.67;

    private static final int LINUX_KEY_D = 32;
    private static final int LINUX_KEY_LEFTALT = 56;

    private static final long BOOT_TIMEOUT_MS = 720_000L;
    private static final long INSTALL_TIMEOUT_MS = 1_200_000L;
    private static final long DESKTOP_START_TIMEOUT_MS = 120_000L;
    private static final long FIRST_FRAME_TIMEOUT_MS = 45_000L;
    private static final long TRANSPORT_SWITCH_TIMEOUT_MS = 15_000L;
    private static final long MODE_SETTLE_TIMEOUT_MS = 12_000L;
    private static final long UI_TIMEOUT_MS = 15_000L;
    private static final long BLENDER_READY_TIMEOUT_MS = 60_000L;

    private static final Set<String> VALID_SCENARIOS = Set.of(
            "static", "terminal", "drag", "blender_3d");
    private static final String[] UML_PROC_MARKERS = {
        "libuml_kernel", "libuml_stub", "libuml_net", "libuml_passt"
    };

    private static final Pattern HEX_64_PATTERN = Pattern.compile("\\b[0-9a-fA-F]{64}\\b");
    private static final Pattern MAC_PATTERN = Pattern.compile(
            "\\b(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}\\b");
    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "\\b(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}\\b");
    private static final Pattern TOKEN_KV_PATTERN = Pattern.compile(
            "(?i)(token|secret|password)\\s*([=:])\\s*([^\\s\"',;]+)");

    private Bundle arguments;
    private Context target;
    private UiDevice device;

    private String runToken;
    private String requestedInstanceId;
    private int rounds;
    private int benchSeconds;
    private int cooldownSeconds;
    private int targetWidth;
    private int targetHeight;
    private int demoDwellSeconds;
    private List<String> scenarios;
    private boolean skipStop;

    private String stage = "arguments";
    private String instanceId;
    private String bridgeToken; // Session-only memory; never logged or written to disk/JSON.
    private UmlInstanceLauncher.Session session;
    private UmlDisplaySession displaySession;
    private PersistentTerminalSessionPool.SessionHolder holder;
    private W04GuestShell guestShell;
    private boolean blenderSoftwareLlvmpipe = true;
    private String blenderPackageVersion = "";
    private Path jsonlPath;
    private final ActivityTracker activities = new ActivityTracker();

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        this.arguments = arguments == null ? new Bundle() : arguments;
        start();
    }

    @Override
    public void onStart() {
        Bundle result = new Bundle();
        JSONObject payload = new JSONObject();
        try {
            target = getTargetContext();
            require(BuildConfig.IS_ISOLATED_QA_BUILD && QA_PACKAGE.equals(target.getPackageName()), "package");

            runToken = arguments.getString("run_token", "");
            requestedInstanceId = arguments.getString("instance_id", "");
            rounds = parseBoundedInt(arguments.getString("rounds", ""), DEFAULT_ROUNDS, 1, 10);
            benchSeconds = parseBoundedInt(arguments.getString("bench_seconds", ""), DEFAULT_BENCH_SECONDS, 5, 120);
            cooldownSeconds = parseBoundedInt(
                    arguments.getString("cooldown_seconds", ""), DEFAULT_COOLDOWN_SECONDS, 0, 30);
            targetWidth = parseBoundedInt(
                    arguments.getString("target_width", ""), DEFAULT_TARGET_WIDTH, 320, 3840);
            targetHeight = parseBoundedInt(
                    arguments.getString("target_height", ""), DEFAULT_TARGET_HEIGHT, 240, 2160);
            demoDwellSeconds = parseBoundedInt(
                    arguments.getString("demo_dwell_seconds", ""), 0, 0, 30);
            scenarios = parseScenarios(arguments.getString("scenarios", "static,terminal,drag,blender_3d"));
            skipStop = Boolean.parseBoolean(arguments.getString("skip_stop", "false"));

            require(runToken.matches("[0-9a-f]{32}"), "run_token");
            require(requestedInstanceId.isEmpty() || requestedInstanceId.matches("[A-Za-z0-9._-]{1,64}"),
                    "instance_id");
            require(!scenarios.isEmpty(), "scenarios_empty");

            jsonlPath = target.getFilesDir().toPath().resolve(JSONL_FILE_NAME);
            Files.write(jsonlPath, new byte[0],
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            deleteFlagQuietly(DEMO_READY_FLAG_NAME);

            payload.put("schema", SCHEMA)
                    .put("run_token", runToken)
                    .put("rounds", rounds)
                    .put("bench_seconds", benchSeconds)
                    .put("cooldown_seconds", cooldownSeconds)
                    .put("target_width", targetWidth)
                    .put("target_height", targetHeight)
                    .put("scenarios", new JSONArray(scenarios))
                    .put("skip_stop", skipStop)
                    .put("serials_recorded", false)
                    .put("models_recorded", false)
                    .put("tokens_recorded", false);

            executePipeline(payload);

            payload.put("instance_id", instanceId == null ? JSONObject.NULL : instanceId)
                    .put("status", "ok");
            persistResult(payload);
            result.putString(RESULT_BUNDLE_KEY, payload.toString());
            finish(Activity.RESULT_OK, result);
        } catch (Exception failure) {
            String errorLabel = failure instanceof ProbeFailure
                    ? failure.getMessage()
                    : failure.getClass().getSimpleName();
            Log.w(TAG, "probe failed stage=" + stage + " error=" + errorLabel);
            try {
                payload.put("schema", SCHEMA)
                        .put("run_token", runToken == null ? "" : runToken)
                        .put("instance_id", instanceId == null ? JSONObject.NULL : instanceId)
                        .put("status", "error")
                        .put("failed_stage", stage)
                        .put("error", sanitizeText(errorLabel, 256));
                persistResult(payload);
            } catch (Exception ignored) {
                // Best-effort error artifact capture.
            }
            result.putString("w04_10_stage", stage);
            result.putString("w04_10_error", sanitizeText(errorLabel, 256));
            result.putString(RESULT_BUNDLE_KEY, payload.toString());
            finish(Activity.RESULT_CANCELED, result);
        } finally {
            deleteFlagQuietly(DEMO_READY_FLAG_NAME);
        }
    }

    private void executePipeline(JSONObject payload) throws Exception {
        device = UiDevice.getInstance(this);
        Application application = (Application) target.getApplicationContext();
        SettingsManager settings = new SettingsManager(target);
        boolean previousKeepScreenOn = settings.isTerminalKeepScreenOn();
        boolean previousClipboardSync = settings.isDesktopClipboardSyncEnabled();

        application.registerActivityLifecycleCallbacks(activities);
        boolean pipelineSucceeded = false;
        try {
            wakeAndUnlock();
            settings.setTerminalKeepScreenOn(true);
            settings.setDesktopClipboardSyncEnabled(true);

            JSONObject bootInfo = ensureDesktopAndShmReady();
            payload.put("boot_and_desktop", bootInfo);

            JSONObject preflightInfo = runPreflightAndModeNegotiation();
            payload.put("preflight", preflightInfo);

            if (scenarios.contains("blender_3d")) {
                JSONObject blenderPrep = prepareBlenderWorkload();
                payload.put("blender_prep", blenderPrep);
            }

            if (demoDwellSeconds > 0) {
                runOptionalDemoShowcase(demoDwellSeconds);
            }

            JSONObject screenshots = new JSONObject();
            screenshots.put(SHOT_SHM_DESKTOP, preflightInfo.optBoolean("shm_desktop_screenshot_saved", false));
            JSONArray runsArray = new JSONArray();
            runPairedAbBaMatrix(runsArray, screenshots);
            payload.put("runs", runsArray);
            payload.put("screenshots", screenshots);
            payload.put("total_runs", runsArray.length());

            // Always clear QA transport override before teardown.
            DesktopEntryPolicy.setQaUmlDisplayTransportOverride(null);

            if (!skipStop && session != null && ExecutionSessionRegistry.get(instanceId) == session) {
                payload.put("teardown", stopInstanceCleanly());
            } else {
                payload.put("teardown", new JSONObject()
                        .put("skipped", skipStop)
                        .put("stopped", !skipStop));
            }
            pipelineSucceeded = true;
        } finally {
            String stageBeforeFinally = stage;
            DesktopEntryPolicy.setQaUmlDisplayTransportOverride(null);
            deleteFlagQuietly(DEMO_READY_FLAG_NAME);
            try {
                device.unfreezeRotation();
            } catch (Exception ignored) {
                // Best-effort rotation restore.
            }
            application.unregisterActivityLifecycleCallbacks(activities);
            settings.setTerminalKeepScreenOn(previousKeepScreenOn);
            settings.setDesktopClipboardSyncEnabled(previousClipboardSync);
            if (!skipStop && session != null && ExecutionSessionRegistry.get(instanceId) == session) {
                try {
                    stopInstanceCleanly();
                } catch (Exception ignored) {
                    // Best-effort cleanup after unexpected failure.
                }
            }
            if (!pipelineSucceeded) {
                stage = stageBeforeFinally;
            }
        }
    }

    // ------------------------------------------------------------------ 1. Wake & Unlock

    private void wakeAndUnlock() throws Exception {
        stage = "wake_unlock";
        device.wakeUp();
        KeyguardManager keyguard = target.getSystemService(KeyguardManager.class);
        if (keyguard == null || !keyguard.isKeyguardLocked()) {
            return;
        }
        require(!keyguard.isDeviceLocked(), "unlock_qa_device_before_running");
        device.executeShellCommand("wm dismiss-keyguard");
        await(() -> !keyguard.isKeyguardLocked(), UI_TIMEOUT_MS, "qa_keyguard");
    }

    // ------------------------------------------------------------------ 2. Boot / Reuse & Guest SHM Verification

    private JSONObject ensureDesktopAndShmReady() throws Exception {
        stage = "ensure_instance";
        long bootStartMs = SystemClock.elapsedRealtime();
        Path filesDir = target.getFilesDir().toPath();
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(filesDir.resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        int requiredRamMb = scenarios.contains("blender_3d") ? MIN_BLENDER_RAM_MB : DEFAULT_DESKTOP_RAM_MB;
        InstanceLifecycle.Instance instance = findOrCreateDebianDesktopInstance(
                store, controller, filesDir, requiredRamMb);
        instanceId = instance.id();

        VmHardwareConfig currentHw = instance.hardwareConfig();
        ExecutionSession existing = ExecutionSessionRegistry.get(instanceId);
        if (existing != null && currentHw.ramMegabytes() < requiredRamMb) {
            if (existing instanceof UmlInstanceLauncher.Session uml) {
                session = uml;
            }
            stopInstanceCleanly();
            existing = null;
            instance = store.load(instanceId);
            currentHw = instance.hardwareConfig();
        }
        if (existing == null
                && instance.state() != InstanceLifecycle.State.STOPPED
                && instance.state() != InstanceLifecycle.State.CREATED) {
            if (instance.state() == InstanceLifecycle.State.INTERRUPTED
                    || instance.state() == InstanceLifecycle.State.CRASHED) {
                instance = controller.resetToStopped(instanceId);
            } else {
                instance = controller.forceStop(instanceId);
            }
        }
        if (existing == null && currentHw.ramMegabytes() < requiredRamMb) {
            VmHardwareConfig upgraded = currentHw.withRamMegabytes(requiredRamMb);
            instance = controller.updateHardwareConfig(instanceId, upgraded);
        }

        bridgeToken = instance.bridgeToken();
        require(bridgeToken != null && !bridgeToken.isBlank(), "missing_bridge_token");

        DesktopEntryPolicy.setQaDesktopEntryEnabled(true);
        DesktopEntryPolicy.setQaExperimentalZrleEnabled(true);
        DesktopEntryPolicy.setQaUmlDisplayTransportOverride(null);

        boolean reusedRunningSession = existing != null;
        if (existing == null) {
            stage = "boot_uml";
            if (activities.desktop != null && !activities.desktop.isFinishing()) {
                runOnMainSync(() -> activities.desktop.finish());
            }
            Intent launch = new Intent(target, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    .putExtra("qa_enable_desktop_entry", true)
                    .putExtra("qa_enable_experimental_zrle", true)
                    .putExtra("action_launch_instance_id", instanceId);
            target.startActivity(launch);
            await(() -> ExecutionSessionRegistry.get(instanceId) != null, BOOT_TIMEOUT_MS, "uml_boot");
            existing = ExecutionSessionRegistry.get(instanceId);
        } else {
            Intent enableQa = new Intent(target, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("qa_enable_desktop_entry", true)
                    .putExtra("qa_enable_experimental_zrle", true);
            target.startActivity(enableQa);
        }

        require(existing instanceof UmlInstanceLauncher.Session, "unexpected_runtime_session");
        session = (UmlInstanceLauncher.Session) existing;
        DisplayChannel rawChannel = session.displayChannel();
        require(rawChannel instanceof UmlDisplaySession, "display_channel_not_uml_display_session");
        displaySession = (UmlDisplaySession) rawChannel;

        stage = "await_bridge_and_pty";
        await(() -> {
            BridgeClient bc = session.bridgeClient();
            return bc != null && bc.isReady();
        }, BOOT_TIMEOUT_MS, "bridge_ready");

        await(() -> (holder = PersistentTerminalSessionPool.getInstance().getHolder(instanceId)) != null,
                UI_TIMEOUT_MS, "terminal_holder");
        await(() -> holder.getScreenModel().hasObservedShellPrompt(), BOOT_TIMEOUT_MS, "shell_prompt");
        guestShell = new W04GuestShell(holder, runToken);

        configureOfficialSignedDebianMirror();

        // Sync packaged guest feature scripts (including updated display-relay.py) and setup-creds.sh.
        stage = "sync_guest_shm_and_scripts";
        int syncedGuestScripts = syncPackagedGuestFeatureBundleIfStale();
        boolean syncedCredsAndShm = syncCredsAndEnsureGuestShmAssets();
        Log.i(TAG, "guest_sync updated_files=" + syncedGuestScripts + " creds_shm_updated=" + syncedCredsAndShm);

        // Verify guest has orchestella-shm-capture and /run/orchestella/display-hostfs/display.shm.
        W04GuestShell.CommandResult shmCheck = guestShell.run(
                "if [ -x " + GUEST_SHM_CAPTURE_BIN + " ] && [ -r " + GUEST_SHM_FILE + " ]; then "
                        + "stat -c '%s' " + GUEST_SHM_FILE + "; else echo MISSING; fi",
                10_000L);
        String shmCheckOut = shmCheck.completed() && shmCheck.output() != null ? shmCheck.output().trim() : "MISSING";
        long guestShmSizeBytes = parseLongSafe(shmCheckOut, -1L);
        require(guestShmSizeBytes >= 4096L, "guest_shm_assets_missing_" + sanitizeText(shmCheckOut, 64));

        // Ensure desktop-labwc is installed and started.
        stage = "desktop_feature_status";
        BridgeClient bridge = requireReadyBridge();
        JSONObject statusJson = queryDesktopStatus(bridge);
        boolean wasAlreadyInstalled = statusJson.optBoolean("installed", false);

        if (!wasAlreadyInstalled || "planned".equals(statusJson.optString("state"))
                || "failed".equals(statusJson.optString("state"))
                || "cancelled".equals(statusJson.optString("state"))) {
            stage = "desktop_feature_install";
            guestShell.run("DEBIAN_FRONTEND=noninteractive dpkg --configure -a >/dev/null 2>&1 || true", 120_000L);
            if (!"installing".equals(statusJson.optString("state"))) {
                BridgeClient.Result installRes = bridge.feature("INSTALL", "desktop-labwc");
                require(installRes.accepted(), "desktop_install_rejected_" + installRes.responseKind());
            }
            long installDeadline = SystemClock.elapsedRealtime() + INSTALL_TIMEOUT_MS;
            while (SystemClock.elapsedRealtime() < installDeadline) {
                statusJson = queryDesktopStatus(bridge);
                String st = statusJson.optString("state");
                if ("failed".equals(st) || "cancelled".equals(st)) {
                    throw new ProbeFailure("desktop_install_" + st + "_" + statusJson.optString("reason", "unknown"));
                }
                if (statusJson.optBoolean("installed", false)
                        && ("installed".equals(st) || "stopped".equals(st)
                                || "awaiting-frame".equals(st) || "ready".equals(st))) {
                    break;
                }
                SystemClock.sleep(3_000L);
            }
            require(statusJson.optBoolean("installed", false), "desktop_install_timeout");
        }

        // If display-relay.py or guest scripts were updated while desktop-labwc was already running,
        // restart desktop-labwc so the running display-relay process serves ORCHESTELLA/DISPLAY-SHM.
        String currentState = statusJson.optString("state");
        if (syncedGuestScripts > 0 && ("awaiting-frame".equals(currentState) || "ready".equals(currentState))) {
            stage = "desktop_feature_restart_for_updated_relay";
            bridge.feature("STOP", "desktop-labwc");
            SystemClock.sleep(1_500L);
            statusJson = queryDesktopStatus(bridge);
            currentState = statusJson.optString("state");
        }

        stage = "desktop_feature_start";
        if (!"awaiting-frame".equals(currentState) && !"ready".equals(currentState)) {
            BridgeClient.Result startRes = bridge.feature("START", "desktop-labwc");
            require(startRes.accepted(), "desktop_start_rejected_" + startRes.responseKind());
            long startDeadline = SystemClock.elapsedRealtime() + DESKTOP_START_TIMEOUT_MS;
            while (SystemClock.elapsedRealtime() < startDeadline) {
                statusJson = queryDesktopStatus(bridge);
                currentState = statusJson.optString("state");
                if ("failed".equals(currentState) || "cancelled".equals(currentState)) {
                    throw new ProbeFailure("desktop_start_" + currentState + "_" + statusJson.optString("reason", "unknown"));
                }
                if ("awaiting-frame".equals(currentState) || "ready".equals(currentState)) {
                    break;
                }
                SystemClock.sleep(1_000L);
            }
            require("awaiting-frame".equals(currentState) || "ready".equals(currentState), "desktop_start_timeout");
        }

        session.markDesktopFeatureReady(true);

        stage = "launch_desktop_activity";
        launchDesktopActivity();
        JSONObject readyStatus = waitForDesktopReadyState();

        // Confirm DesktopPresentationGate observed matching generation.
        String generation = readyStatus.optString("generation", "");
        String observedGen = requireDesktop().sessionCoordinatorForQa().observedGenerationForTest();
        require(generation.matches("[0-9a-f]{32}"), "invalid_generation_hex");
        require(generation.equals(observedGen), "presentation_gate_generation_mismatch");

        UmlShmDisplayLayout.LayoutPaths layout = session.displayShmLayout();
        return new JSONObject()
                .put("instance_id", instanceId)
                .put("reused_running_session", reusedRunningSession)
                .put("guest_pid", session.guestPid())
                .put("gpu_daemon_pid", session.getGpuDaemonPid())
                .put("gpu_host_state", session.umlGpuHostState().name())
                .put("kernel_profile", session.kernelProfile())
                .put("was_already_installed", wasAlreadyInstalled)
                .put("synced_guest_scripts", syncedGuestScripts)
                .put("guest_shm_capture_present", true)
                .put("guest_shm_file_bytes", guestShmSizeBytes)
                .put("host_shm_layout_present", layout != null && Files.exists(layout.shmFile()))
                .put("generation", generation)
                .put("observed_generation", observedGen)
                .put("boot_and_ready_ms", SystemClock.elapsedRealtime() - bootStartMs);
    }

    // ------------------------------------------------------------------ 3. Preflight Mode & Transport Check

    private JSONObject runPreflightAndModeNegotiation() throws Exception {
        stage = "negotiate_fixed_viewport";
        ensureDesktopForegroundAndConnected();
        DesktopActivity desktop = requireDesktop();
        DoubleBufferedRenderer renderer = rendererOf(desktop);
        BridgeClient bridge = requireReadyBridge();

        // Negotiate fixed viewport resolution (default 1280x720) and wait for frames at exact size.
        negotiateFixedDisplayMode(bridge, renderer, targetWidth, targetHeight);

        DisplayChannel.FrameData frontAfterMode = renderer.getFrontBuffer();
        require(frontAfterMode != null
                        && frontAfterMode.width() == targetWidth
                        && frontAfterMode.height() == targetHeight,
                "fixed_mode_not_applied_"
                        + (frontAfterMode == null ? "null" : (frontAfterMode.width() + "x" + frontAfterMode.height())));

        // Verify SHM transport connects cleanly and never falls back.
        stage = "preflight_verify_shm";
        double shmSwitchMs = switchTransportAndVerify("shm");
        require(displaySession.isShmActive() && "SHM".equals(displaySession.activeTransportLabel()),
                "preflight_shm_not_active_" + displaySession.activeTransportLabel());
        require(!displaySession.wasShmFallbackTriggered(), "preflight_shm_fallback_triggered");

        // Wait briefly for HUD label to reflect SHM, then capture desktop screenshot.
        until(() -> readHudText().contains("SHM"), 2_000L);
        String shmHudText = readHudText();
        boolean shmDesktopShotSaved = captureEvidenceScreenshot(SHOT_SHM_DESKTOP, renderer);

        // Verify ZRLE transport connects cleanly as well.
        stage = "preflight_verify_zrle";
        double zrleSwitchMs = switchTransportAndVerify("zrle");
        require(!displaySession.isShmActive() && "ZRLE".equals(displaySession.activeTransportLabel()),
                "preflight_zrle_not_active_" + displaySession.activeTransportLabel());
        until(() -> readHudText().contains("ZRLE"), 2_000L);
        String zrleHudText = readHudText();

        // Re-confirm fixed resolution after transport switches.
        negotiateFixedDisplayMode(bridge, renderer, targetWidth, targetHeight);

        float refreshHz = resolveDisplayRefreshHz(desktop);
        return new JSONObject()
                .put("target_width", targetWidth)
                .put("target_height", targetHeight)
                .put("active_frame_width", frontAfterMode.width())
                .put("active_frame_height", frontAfterMode.height())
                .put("viewport_width", renderer.getViewportWidth())
                .put("viewport_height", renderer.getViewportHeight())
                .put("display_refresh_hz", W04ProcSampler.round2(refreshHz))
                .put("shm_verified", true)
                .put("shm_preflight_switch_ms", shmSwitchMs)
                .put("shm_hud_text", sanitizeText(shmHudText, 256))
                .put("shm_desktop_screenshot_saved", shmDesktopShotSaved)
                .put("zrle_verified", true)
                .put("zrle_preflight_switch_ms", zrleSwitchMs)
                .put("zrle_hud_text", sanitizeText(zrleHudText, 256));
    }

    private BridgeClient requireReadyBridge() throws ProbeFailure {
        long deadline = SystemClock.elapsedRealtime() + 10_000L;
        while (SystemClock.elapsedRealtime() < deadline) {
            BridgeClient bridge = session != null ? session.bridgeClient() : null;
            if (bridge != null && bridge.isReady()) {
                return bridge;
            }
            SystemClock.sleep(100L);
        }
        throw new ProbeFailure("bridge_unavailable");
    }

    private void negotiateFixedDisplayMode(
            BridgeClient bridge,
            DoubleBufferedRenderer renderer,
            int width,
            int height) throws Exception {
        DisplayChannel.FrameData current = renderer.getFrontBuffer();
        if (current != null && current.width() == width && current.height() == height) {
            return;
        }
        BridgeClient.Result modeRes = bridge.displayMode(width, height, 1.0);
        if (!modeRes.accepted()) {
            modeRes = bridge.displayResize(width, height);
        }
        require(modeRes.accepted(), "display_mode_rejected_" + modeRes.responseKind());

        long deadline = SystemClock.elapsedRealtime() + MODE_SETTLE_TIMEOUT_MS;
        long nextNudge = SystemClock.elapsedRealtime() + 800L;
        while (SystemClock.elapsedRealtime() < deadline) {
            DisplayChannel.FrameData front = renderer.getFrontBuffer();
            if (front != null && front.width() == width && front.height() == height) {
                return;
            }
            if (SystemClock.elapsedRealtime() >= nextNudge) {
                nudgePointer(width, height);
                nextNudge = SystemClock.elapsedRealtime() + 1_000L;
            }
            SystemClock.sleep(50L);
        }
        DisplayChannel.FrameData front = renderer.getFrontBuffer();
        require(front != null && front.width() == width && front.height() == height,
                "display_mode_timeout_"
                        + (front == null ? "null" : (front.width() + "x" + front.height())));
    }

    private double switchTransportAndVerify(String mode) throws Exception {
        String expectedLabel = "shm".equals(mode) ? "SHM" : "ZRLE";
        DesktopEntryPolicy.setQaUmlDisplayTransportOverride(mode);

        AtomicBoolean armed = new AtomicBoolean(false);
        AtomicLong firstFrameNs = new AtomicLong(0L);
        DisplayChannel.FrameListener latch = frame -> {
            if (armed.get() && frame != null) {
                firstFrameNs.compareAndSet(0L, System.nanoTime());
            }
        };
        displaySession.registerFrameListener(latch);
        long switchStartNs;
        try {
            switchStartNs = System.nanoTime();
            armed.set(true);
            boolean ok = session.reconnectDisplay(true, true, true);
            require(ok, "reconnect_display_failed_" + mode);

            if ("shm".equals(mode)) {
                String actualLabel = displaySession.activeTransportLabel();
                require(displaySession.isShmActive()
                                && "SHM".equals(actualLabel)
                                && !displaySession.wasShmFallbackTriggered(),
                        "shm_transport_fallback_or_mismatch_" + actualLabel
                                + "_" + sanitizeText(displaySession.lastFallbackReason(), 64));
            } else {
                // RfbDisplayChannel.connect() handshakes asynchronously; verify RFB was selected
                // immediately, then validate activeTransportLabel() == "ZRLE" after first frame.
                require(displaySession.activeTransport() == UmlDisplaySession.ActiveTransport.RFB
                                && !displaySession.isShmActive(),
                        "zrle_transport_not_selected_" + displaySession.activeTransport());
            }

            long deadline = SystemClock.elapsedRealtime() + TRANSPORT_SWITCH_TIMEOUT_MS;
            long nextNudge = SystemClock.elapsedRealtime() + 600L;
            while (firstFrameNs.get() == 0L && SystemClock.elapsedRealtime() < deadline) {
                if (SystemClock.elapsedRealtime() >= nextNudge) {
                    nudgePointer(targetWidth, targetHeight);
                    nextNudge = SystemClock.elapsedRealtime() + 800L;
                }
                SystemClock.sleep(15L);
            }
            require(firstFrameNs.get() > 0L, "switch_first_frame_timeout_" + expectedLabel);

            String connectedLabel = displaySession.activeTransportLabel();
            if ("shm".equals(mode)) {
                require(displaySession.isShmActive()
                                && "SHM".equals(connectedLabel)
                                && !displaySession.wasShmFallbackTriggered(),
                        "shm_transport_fallback_after_first_frame_" + connectedLabel
                                + "_" + sanitizeText(displaySession.lastFallbackReason(), 64));
            } else {
                require(displaySession.isConnected()
                                && !displaySession.isShmActive()
                                && "ZRLE".equals(connectedLabel),
                        "zrle_transport_mismatch_" + connectedLabel);
            }
        } finally {
            displaySession.unregisterFrameListener(latch);
        }
        return W04ProcSampler.round2(Math.max(0L, firstFrameNs.get() - switchStartNs) / 1_000_000.0);
    }

    // ------------------------------------------------------------------ 4. Blender 4.3.2 Workload Staging

    private JSONObject prepareBlenderWorkload() throws Exception {
        stage = "blender_prepare";
        W04GuestShell.CommandResult checkBlender = guestShell.run(
                "dpkg-query -W -f='${Package} ${Version}\\n' blender 2>/dev/null || true", 10_000L);
        boolean wasInstalled = checkBlender.completed() && checkBlender.output().trim().startsWith("blender ");
        if (!wasInstalled) {
            W04GuestShell.CommandResult installRes = guestShell.run(
                    "DEBIAN_FRONTEND=noninteractive apt-get update -qq >/dev/null 2>&1 "
                            + "&& DEBIAN_FRONTEND=noninteractive apt-get install -y blender >/dev/null 2>&1",
                    600_000L);
            require(installRes.completed() && installRes.exitCode() == 0, "blender_apt_install_failed");
            checkBlender = guestShell.run(
                    "dpkg-query -W -f='${Package} ${Version}\\n' blender 2>/dev/null || true", 10_000L);
        }
        blenderPackageVersion = checkBlender.completed() ? checkBlender.output().trim() : "";
        require(blenderPackageVersion.startsWith("blender "), "blender_not_installed");

        // Honestly select software llvmpipe when host GPU tier lacks GL>=4.3 / Vulkan>=1.2
        // (e.g. device-4k physical Vulkan 1.1.128 lacks multiViewport/dynamic_rendering).
        UmlGpuCapabilityEvaluator.RuntimeVerdict verdict = session.umlGpuRuntimeVerdict();
        blenderSoftwareLlvmpipe = verdict == null || !verdict.productivityGl43OrVk12Ready();

        guestShell.run(W04GuestShell.asDesktopUser("mkdir -p " + BLENDER_WORK_DIR), 10_000L);
        String rotateScript = buildBlenderRotateScript();
        stageGuestTextFile(BLENDER_ROTATE_SCRIPT, rotateScript);

        return new JSONObject()
                .put("package_version", sanitizeText(blenderPackageVersion, 128))
                .put("was_already_installed", wasInstalled)
                .put("backend_mode", blenderSoftwareLlvmpipe ? "llvmpipe" : "hardware")
                .put("script_path", BLENDER_ROTATE_SCRIPT);
    }

    private static String buildBlenderRotateScript() {
        return "import bpy, math, os, time\n"
                + "from mathutils import Euler, Vector\n"
                + "DURATION = float(os.environ.get('W0410_ROTATE_SECONDS', '35'))\n"
                + "READY_FILE = os.environ.get('W0410_READY_FILE', '" + BLENDER_READY_FILE + "')\n"
                + "def _find_view():\n"
                + "    wins = bpy.context.window_manager.windows\n"
                + "    if not wins:\n"
                + "        return None, None, None\n"
                + "    win = wins[0]\n"
                + "    area = next((a for a in win.screen.areas if a.type == 'VIEW_3D'), None)\n"
                + "    if area is None:\n"
                + "        return win, None, None\n"
                + "    reg = next((r for r in area.regions if r.type == 'WINDOW'), area.regions[0])\n"
                + "    return win, area, reg\n"
                + "def _make_mat(name, rgba):\n"
                + "    mat = bpy.data.materials.new(name=name)\n"
                + "    mat.diffuse_color = rgba\n"
                + "    mat.metallic = 0.35\n"
                + "    mat.roughness = 0.28\n"
                + "    return mat\n"
                + "def _run():\n"
                + "    win, area, reg = _find_view()\n"
                + "    if win is None or area is None or reg is None:\n"
                + "        return 0.2\n"
                + "    frames = 0\n"
                + "    try:\n"
                + "        with bpy.context.temp_override(window=win, area=area, region=reg):\n"
                + "            for obj in list(bpy.data.objects):\n"
                + "                if obj.type == 'MESH':\n"
                + "                    bpy.data.objects.remove(obj, do_unlink=True)\n"
                + "            bpy.ops.mesh.primitive_monkey_add(size=2.1, location=(0.0, 0.0, 0.0))\n"
                + "            suz = bpy.context.active_object\n"
                + "            if suz:\n"
                + "                bpy.ops.object.shade_smooth()\n"
                + "                suz.data.materials.append(_make_mat('BlueMat', (0.16, 0.52, 0.94, 1.0)))\n"
                + "            bpy.ops.mesh.primitive_cube_add(size=1.35, location=(-2.2, 0.4, -0.2))\n"
                + "            cube = bpy.context.active_object\n"
                + "            if cube:\n"
                + "                cube.data.materials.append(_make_mat('OrangeMat', (0.95, 0.46, 0.14, 1.0)))\n"
                + "            bpy.ops.mesh.primitive_torus_add(major_radius=0.85, minor_radius=0.32, location=(2.2, -0.3, 0.25))\n"
                + "            torus = bpy.context.active_object\n"
                + "            if torus:\n"
                + "                bpy.ops.object.shade_smooth()\n"
                + "                torus.data.materials.append(_make_mat('EmeraldMat', (0.14, 0.78, 0.48, 1.0)))\n"
                + "            space = area.spaces.active\n"
                + "            space.shading.type = 'SOLID'\n"
                + "            space.shading.light = 'STUDIO'\n"
                + "            space.shading.color_type = 'MATERIAL'\n"
                + "            space.show_region_toolbar = False\n"
                + "            space.show_region_ui = False\n"
                + "            space.show_region_hud = False\n"
                + "        r3d = area.spaces.active.region_3d\n"
                + "        r3d.view_location = Vector((0.0, 0.0, 0.0))\n"
                + "        r3d.view_distance = 5.8\n"
                + "        r3d.view_rotation = Euler((math.radians(64), 0.0, 0.0), 'XYZ').to_quaternion()\n"
                + "        with bpy.context.temp_override(window=win, area=area, region=reg):\n"
                + "            bpy.ops.wm.redraw_timer(type='DRAW_WIN_SWAP', iterations=2)\n"
                + "        with open(READY_FILE, 'w', encoding='utf-8') as fh:\n"
                + "            fh.write('READY\\n')\n"
                + "        end_time = time.monotonic() + DURATION\n"
                + "        angle = 0.0\n"
                + "        while time.monotonic() < end_time:\n"
                + "            angle += 0.10\n"
                + "            r3d.view_rotation = Euler((math.radians(62.0 + 8.0 * math.sin(angle * 0.6)), 0.0, angle), 'XYZ').to_quaternion()\n"
                + "            r3d.view_distance = 5.6 + 0.5 * math.sin(angle * 0.4)\n"
                + "            with bpy.context.temp_override(window=win, area=area, region=reg):\n"
                + "                bpy.ops.wm.redraw_timer(type='DRAW_WIN_SWAP', iterations=1)\n"
                + "            frames += 1\n"
                + "        print('W0410_BLENDER_DONE frames=' + str(frames), flush=True)\n"
                + "    except Exception as exc:\n"
                + "        print('W0410_BLENDER_ERR', type(exc).__name__, exc, flush=True)\n"
                + "    try:\n"
                + "        bpy.ops.wm.quit_blender()\n"
                + "    except Exception:\n"
                + "        os._exit(0)\n"
                + "    return None\n"
                + "bpy.app.timers.register(_run, first_interval=0.8)\n";
    }

    private void runOptionalDemoShowcase(int dwellSec) throws Exception {
        stage = "demo_showcase";
        switchTransportAndVerify("shm");
        int dur = dwellSec + 4;
        guestShell.run(W04GuestShell.asDesktopUser(
                "setsid -f foot --app-id w04-probe-foot -e sh -c 'end=$(($(date +%s)+" + dur + ")); i=0; "
                        + "while [ \"$(date +%s)\" -lt \"$end\" ]; do "
                        + "c=$(( (i % 200) + 16 )); "
                        + "printf \"\\033[38;5;%dmW0410_SHM_DEMO_%06d\\033[0m\\n\" \"$c\" \"$i\"; "
                        + "i=$((i+1)); done' </dev/null >/dev/null 2>&1"), 8_000L);
        SystemClock.sleep(600L);
        Path flagPath = target.getFilesDir().toPath().resolve(DEMO_READY_FLAG_NAME);
        Files.write(flagPath, "READY\n".getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        try {
            SystemClock.sleep(dwellSec * 1_000L);
        } finally {
            deleteFlagQuietly(DEMO_READY_FLAG_NAME);
            stopBenchWorkloads();
            SystemClock.sleep(1_000L);
        }
    }

    // ------------------------------------------------------------------ 5. Paired AB/BA Execution

    private void runPairedAbBaMatrix(JSONArray runsArray, JSONObject screenshots) throws Exception {
        DesktopActivity desktop = requireDesktop();
        DoubleBufferedRenderer renderer = rendererOf(desktop);
        BridgeClient bridge = requireReadyBridge();

        for (String scenario : scenarios) {
            for (int round = 1; round <= rounds; round++) {
                boolean abOrder = (round % 2) == 1;
                String pairOrder = abOrder ? "AB" : "BA";
                String[] modes = abOrder ? new String[] {"shm", "zrle"} : new String[] {"zrle", "shm"};

                for (int pos = 0; pos < modes.length; pos++) {
                    String mode = modes[pos];
                    stage = "bench_" + scenario + "_r" + round + "_" + mode;
                    Log.i(TAG, "starting " + stage + " pair_order=" + pairOrder);

                    stopBenchWorkloads();
                    SystemClock.sleep(400L);

                    double switchToFirstFrameMs = switchTransportAndVerify(mode);
                    negotiateFixedDisplayMode(bridge, renderer, targetWidth, targetHeight);

                    JSONObject runRecord = executeSingleRun(
                            scenario, round, pairOrder, pos, mode, switchToFirstFrameMs, renderer, screenshots);
                    runsArray.put(runRecord);
                    appendJsonlLine(runRecord);

                    stopBenchWorkloads();
                    if (cooldownSeconds > 0) {
                        SystemClock.sleep(cooldownSeconds * 1_000L);
                    }
                }
            }
        }
    }

    private JSONObject executeSingleRun(
            String scenario,
            int round,
            String pairOrder,
            int positionInPair,
            String mode,
            double switchToFirstFrameMs,
            DoubleBufferedRenderer renderer,
            JSONObject screenshots) throws Exception {
        String expectedLabel = "shm".equals(mode) ? "SHM" : "ZRLE";

        // 1. Launch scenario workload inside UML guest.
        if ("static".equals(scenario)) {
            stopBenchWorkloads();
            SystemClock.sleep(500L);
        } else if ("terminal".equals(scenario)) {
            int duration = benchSeconds + 5;
            guestShell.run(W04GuestShell.asDesktopUser(
                    "setsid -f foot --app-id w04-probe-foot -e sh -c 'end=$(($(date +%s)+" + duration + ")); i=0; "
                            + "while [ \"$(date +%s)\" -lt \"$end\" ]; do "
                            + "c=$(( (i % 200) + 16 )); "
                            + "printf \"\\033[38;5;%dmW0410_LINE_%06d %s\\033[0m\\n\" \"$c\" \"$i\" \"$(date +%s.%N)\"; "
                            + "i=$((i+1)); done' </dev/null >/dev/null 2>&1"), 8_000L);
            SystemClock.sleep(900L);
        } else if ("drag".equals(scenario)) {
            int duration = benchSeconds + 6;
            guestShell.run(W04GuestShell.asDesktopUser(
                    "setsid -f foot --app-id w04-probe-foot -e sh -c 'echo W0410_DRAG_WINDOW; sleep " + duration + "' </dev/null >/dev/null 2>&1"),
                    8_000L);
            SystemClock.sleep(1_000L);
        } else if ("blender_3d".equals(scenario)) {
            launchBlenderAndWaitReady(benchSeconds + 15);
        }

        // 2. Prepare measurement collectors & before-snapshots.
        List<Long> frameArrivalNs = new ArrayList<>(Math.max(256, benchSeconds * 70));
        List<Double> presentSamplesMs = new ArrayList<>(Math.max(256, benchSeconds * 70));
        List<Double> dragInputToDisplayMs = new ArrayList<>(Math.max(256, benchSeconds * 65));
        AtomicBoolean armed = new AtomicBoolean(false);
        AtomicLong pendingInputSendNs = new AtomicLong(0L);

        DisplayChannel.FrameListener listener = frame -> {
            if (!armed.get() || frame == null) {
                return;
            }
            long ts = System.nanoTime();
            synchronized (frameArrivalNs) {
                frameArrivalNs.add(ts);
            }
            long sentNs = pendingInputSendNs.getAndSet(0L);
            if (sentNs > 0L && ts >= sentNs) {
                synchronized (dragInputToDisplayMs) {
                    dragInputToDisplayMs.add((ts - sentNs) / 1_000_000.0);
                }
            }
            float pMs = renderer.getLastPresentTimeMs();
            if (Float.isFinite(pMs) && pMs >= 0f) {
                synchronized (presentSamplesMs) {
                    presentSamplesMs.add((double) pMs);
                }
            }
        };

        UmlShmDisplayChannel.Statistics shmBefore = displaySession.shmStatistics();
        int renderedBefore = renderer.getRenderedFrameCount();
        int droppedBefore = renderer.getDroppedFrameCount();
        long gpuPid = session.getGpuDaemonPid();
        HostProcSample procBefore = sampleHostProcs(gpuPid);
        double thermalStartC = readThermalMaxC();
        double thermalPeakC = thermalStartC;

        displaySession.registerFrameListener(listener);
        long startNs = System.nanoTime();
        armed.set(true);

        boolean blenderShotTaken = false;
        try {
            long endMs = SystemClock.elapsedRealtime() + benchSeconds * 1_000L;
            long nextThermalMs = SystemClock.elapsedRealtime() + 2_000L;

            if ("drag".equals(scenario)) {
                double baseX = targetWidth * 0.5;
                double baseY = targetHeight * 0.5;
                double ampX = Math.max(80.0, targetWidth * 0.20);
                double ampY = Math.max(40.0, targetHeight * 0.14);
                long ts = System.nanoTime();
                displaySession.sendInputEvent(PointerEvent.motion(baseX, baseY, 0.0, 0.0, ts));
                displaySession.sendInputEvent(io.github.nyzeep.orchestella.runtime.contract.KeyEvent.press(
                        LINUX_KEY_LEFTALT, io.github.nyzeep.orchestella.runtime.contract.KeyEvent.MOD_ALT, ts + 500L));
                displaySession.sendInputEvent(PointerEvent.buttonDown(baseX, baseY, PointerEvent.BUTTON_LEFT, ts + 1_000L));
                double prevX = baseX;
                double prevY = baseY;
                int step = 0;
                try {
                    long nextTickNs = System.nanoTime();
                    while (SystemClock.elapsedRealtime() < endMs) {
                        double angle = step * 0.10;
                        double nextX = Math.max(40.0, Math.min(targetWidth - 40.0, baseX + Math.sin(angle) * ampX));
                        double nextY = Math.max(40.0, Math.min(targetHeight - 40.0, baseY + Math.cos(angle * 1.5) * ampY));
                        long motionSendNs = System.nanoTime();
                        pendingInputSendNs.compareAndSet(0L, motionSendNs);
                        displaySession.sendInputEvent(
                                PointerEvent.motion(nextX, nextY, nextX - prevX, nextY - prevY, motionSendNs));
                        prevX = nextX;
                        prevY = nextY;
                        step++;
                        long nowMs = SystemClock.elapsedRealtime();
                        if (nowMs >= nextThermalMs) {
                            thermalPeakC = maxThermal(thermalPeakC, readThermalMaxC());
                            nextThermalMs = nowMs + 2_000L;
                        }
                        nextTickNs += 16_666_667L;
                        long sleepMs = (nextTickNs - System.nanoTime()) / 1_000_000L;
                        if (sleepMs > 0L) {
                            SystemClock.sleep(Math.min(sleepMs, 17L));
                        } else if (sleepMs < -50L) {
                            nextTickNs = System.nanoTime();
                        }
                    }
                } finally {
                    long endTs = System.nanoTime();
                    displaySession.sendInputEvent(PointerEvent.buttonUp(prevX, prevY, PointerEvent.BUTTON_LEFT, endTs));
                    displaySession.sendInputEvent(io.github.nyzeep.orchestella.runtime.contract.KeyEvent.release(
                            LINUX_KEY_LEFTALT, 0, endTs + 500L));
                }
            } else {
                while (SystemClock.elapsedRealtime() < endMs) {
                    SystemClock.sleep(200L);
                    long nowMs = SystemClock.elapsedRealtime();
                    if (nowMs >= nextThermalMs) {
                        thermalPeakC = maxThermal(thermalPeakC, readThermalMaxC());
                        nextThermalMs = nowMs + 2_000L;
                    }
                }
            }
        } finally {
            armed.set(false);
            displaySession.unregisterFrameListener(listener);
        }

        long endNs = System.nanoTime();
        UmlShmDisplayChannel.Statistics shmAfter = displaySession.shmStatistics();
        int renderedAfter = renderer.getRenderedFrameCount();
        int droppedAfter = renderer.getDroppedFrameCount();
        HostProcSample procAfter = sampleHostProcs(gpuPid);
        W04ProcSampler.MemorySnapshot mem = W04ProcSampler.sampleMemory();
        double thermalEndC = readThermalMaxC();
        thermalPeakC = maxThermal(thermalPeakC, thermalEndC);

        // Capture Blender 3D screenshot while Blender is still actively rotating (round 1 for each transport).
        if ("blender_3d".equals(scenario) && round == 1) {
            String shotName = "shm".equals(mode) ? SHOT_SHM_BLENDER : SHOT_ZRLE_BLENDER;
            blenderShotTaken = captureEvidenceScreenshot(shotName, renderer);
            screenshots.put(shotName, blenderShotTaken);
        }

        // Verify transport did not silently degrade or fall back during the measurement window.
        String actualTransport = displaySession.activeTransportLabel();
        boolean fallbackDuringRun = "shm".equals(mode)
                && (!displaySession.isShmActive()
                        || !"SHM".equals(actualTransport)
                        || displaySession.wasShmFallbackTriggered());
        require(!fallbackDuringRun,
                "shm_fell_back_during_" + scenario + "_r" + round + "_" + actualTransport);
        require(expectedLabel.equals(actualTransport),
                "transport_mismatch_after_" + scenario + "_r" + round + "_" + actualTransport);

        // Stop workload before post-window input-to-display probe so latency probe is clean.
        stopBenchWorkloads();

        // Compute frame timing & overdue-60Hz metrics.
        double elapsedSec = Math.max(0.001, (endNs - startNs) / 1_000_000_000.0);
        long rxFrames;
        double firstFrameMs = 0.0;
        double[] intervalsMs;
        int overdueCount = 0;
        int maxOverdueStreak = 0;
        synchronized (frameArrivalNs) {
            rxFrames = frameArrivalNs.size();
            if (!frameArrivalNs.isEmpty()) {
                firstFrameMs = W04ProcSampler.round2(
                        Math.max(0L, frameArrivalNs.get(0) - startNs) / 1_000_000.0);
            }
            if (frameArrivalNs.size() >= 2) {
                intervalsMs = new double[frameArrivalNs.size() - 1];
                int curStreak = 0;
                for (int i = 1; i < frameArrivalNs.size(); i++) {
                    double dtMs = Math.max(0L, frameArrivalNs.get(i) - frameArrivalNs.get(i - 1)) / 1_000_000.0;
                    intervalsMs[i - 1] = dtMs;
                    if (dtMs > OVERDUE_60HZ_THRESHOLD_MS) {
                        overdueCount++;
                        curStreak++;
                        if (curStreak > maxOverdueStreak) {
                            maxOverdueStreak = curStreak;
                        }
                    } else {
                        curStreak = 0;
                    }
                }
            } else {
                intervalsMs = new double[0];
            }
        }
        double overdue60HzPct = intervalsMs.length > 0
                ? W04ProcSampler.round2((overdueCount * 100.0) / intervalsMs.length)
                : 0.0;

        int presentedFrames = Math.max(0, renderedAfter - renderedBefore);
        int droppedFrames = Math.max(0, droppedAfter - droppedBefore);

        double presentMs;
        synchronized (presentSamplesMs) {
            if (!presentSamplesMs.isEmpty()) {
                double[] arr = new double[presentSamplesMs.size()];
                for (int i = 0; i < presentSamplesMs.size(); i++) arr[i] = presentSamplesMs.get(i);
                presentMs = W04ProcSampler.percentile(arr, 0.50);
            } else {
                float latest = renderer.getLastPresentTimeMs();
                presentMs = Float.isFinite(latest) ? W04ProcSampler.round2(latest) : 0.0;
            }
        }

        double inputToDisplayP50Ms;
        double inputToDisplayP95Ms;
        if ("drag".equals(scenario)) {
            double[] dragLatArr;
            synchronized (dragInputToDisplayMs) {
                dragLatArr = new double[dragInputToDisplayMs.size()];
                for (int i = 0; i < dragInputToDisplayMs.size(); i++) dragLatArr[i] = dragInputToDisplayMs.get(i);
            }
            inputToDisplayP50Ms = W04ProcSampler.percentile(dragLatArr, 0.50);
            inputToDisplayP95Ms = W04ProcSampler.percentile(dragLatArr, 0.95);
        } else {
            double[] probeLatArr = samplePostWindowInputToDisplayLatencyMs(displaySession, targetWidth, targetHeight);
            inputToDisplayP50Ms = W04ProcSampler.percentile(probeLatArr, 0.50);
            inputToDisplayP95Ms = W04ProcSampler.percentile(probeLatArr, 0.95);
        }

        HostCpuDelta cpuDelta = diffHostProcs(procBefore, procAfter);
        DisplayChannel.FrameData frontEnd = renderer.getFrontBuffer();

        JSONObject rec = new JSONObject()
                .put("scenario", scenario)
                .put("round", round)
                .put("pair_order", pairOrder)
                .put("position_in_pair", positionInPair)
                .put("requested_mode", mode)
                .put("actual_transport", actualTransport)
                .put("switch_to_first_frame_ms", switchToFirstFrameMs)
                .put("duration_ms", (endNs - startNs) / 1_000_000L)
                .put("frame_width", frontEnd != null ? frontEnd.width() : targetWidth)
                .put("frame_height", frontEnd != null ? frontEnd.height() : targetHeight)
                .put("rx_frames", rxFrames)
                .put("rx_fps", W04ProcSampler.round2(rxFrames / elapsedSec))
                .put("first_frame_ms", firstFrameMs)
                .put("frame_interval_p50_ms", W04ProcSampler.percentile(intervalsMs, 0.50))
                .put("frame_interval_p95_ms", W04ProcSampler.percentile(intervalsMs, 0.95))
                .put("overdue_60hz_pct", overdue60HzPct)
                .put("max_overdue_streak", maxOverdueStreak)
                .put("presented_frames", presentedFrames)
                .put("presented_fps", W04ProcSampler.round2(presentedFrames / elapsedSec))
                .put("dropped_frames", droppedFrames)
                .put("present_ms", presentMs)
                .put("input_to_display_p50_ms", inputToDisplayP50Ms)
                .put("input_to_display_p95_ms", inputToDisplayP95Ms)
                .put("app_cpu_pct", cpuDelta.appCpuPct())
                .put("uml_cpu_pct", cpuDelta.umlCpuPct())
                .put("gpu_cpu_pct", cpuDelta.gpuCpuPct())
                .put("app_pss_mb", mem.appPssMb())
                .put("uml_rss_mb", mem.umlRssMb())
                .put("total_pss_mb", mem.totalPssMb())
                .put("thermal_start_c", thermalStartC)
                .put("thermal_end_c", thermalEndC)
                .put("thermal_peak_c", thermalPeakC);

        if ("shm".equals(mode)) {
            rec.put("shm_dirty_frames", Math.max(0L, shmAfter.dirtyFrames() - shmBefore.dirtyFrames()))
                    .put("shm_full_frames", Math.max(0L, shmAfter.fullFrames() - shmBefore.fullFrames()))
                    .put("shm_invalid_frames", Math.max(0L, shmAfter.invalidFrames() - shmBefore.invalidFrames()))
                    .put("shm_torn_retries", Math.max(0L, shmAfter.tornRetries() - shmBefore.tornRetries()));
        }
        if ("blender_3d".equals(scenario) && round == 1) {
            rec.put("screenshot_saved", blenderShotTaken);
        }
        return rec;
    }

    private void launchBlenderAndWaitReady(int rotateDurationSec) throws Exception {
        guestShell.run("rm -f " + BLENDER_READY_FILE, 5_000L);
        String envPrefix = blenderSoftwareLlvmpipe
                ? "env -u MESA_GL_VERSION_OVERRIDE -u MESA_GLES_VERSION_OVERRIDE -u VK_ICD_FILENAMES "
                        + "ORCHESTELLA_GPU_DISABLED=1 GALLIUM_DRIVER=llvmpipe "
                : "env -u MESA_GL_VERSION_OVERRIDE -u MESA_GLES_VERSION_OVERRIDE GALLIUM_DRIVER=zink ";
        String cmd = "W0410_ROTATE_SECONDS=" + rotateDurationSec
                + " W0410_READY_FILE=" + BLENDER_READY_FILE + " "
                + "setsid -f " + envPrefix
                + "blender --factory-startup --python " + BLENDER_ROTATE_SCRIPT
                + " </dev/null >/tmp/w0410_blender.log 2>&1";
        W04GuestShell.CommandResult launchRes = guestShell.run(
                asDesktopUserWithGfx(blenderSoftwareLlvmpipe, cmd), 10_000L);
        require(launchRes.completed() && launchRes.exitCode() == 0, "blender_launch_failed");

        // Wait until Blender finishes setup & touches BLENDER_READY_FILE AND frames are arriving.
        long deadline = SystemClock.elapsedRealtime() + BLENDER_READY_TIMEOUT_MS;
        boolean readyFileSeen = false;
        while (SystemClock.elapsedRealtime() < deadline) {
            W04GuestShell.CommandResult check = guestShell.run(
                    "[ -f " + BLENDER_READY_FILE + " ] && echo READY || echo WAIT", 5_000L);
            if (check.completed() && check.output() != null && check.output().contains("READY")) {
                readyFileSeen = true;
                break;
            }
            SystemClock.sleep(500L);
        }
        if (!readyFileSeen) {
            W04GuestShell.CommandResult tail = guestShell.run(
                    "tail -n 20 /tmp/w0410_blender.log 2>/dev/null || true", 5_000L);
            Log.w(TAG, "blender_not_ready_log: " + sanitizeText(tail.output(), 512));
        }
        require(readyFileSeen, "blender_3d_ready_timeout");

        // Wait for at least 3 fresh frames to arrive on displaySession so rotation is visibly active.
        AtomicLong framesAfterReady = new AtomicLong(0L);
        AtomicBoolean armed = new AtomicBoolean(false);
        DisplayChannel.FrameListener readyListener = f -> {
            if (armed.get() && f != null) {
                framesAfterReady.incrementAndGet();
            }
        };
        displaySession.registerFrameListener(readyListener);
        try {
            armed.set(true);
            await(() -> framesAfterReady.get() >= 3L, 10_000L, "blender_3d_redraw_frames");
        } finally {
            displaySession.unregisterFrameListener(readyListener);
        }
    }

    private void stopBenchWorkloads() {
        if (guestShell == null) {
            return;
        }
        try {
            guestShell.run(
                    "pkill -f 'w04-probe-foot' 2>/dev/null || true; "
                            + "pkill -x blender 2>/dev/null || true; "
                            + "rm -f " + BLENDER_READY_FILE + " 2>/dev/null || true",
                    6_000L);
            long deadline = SystemClock.elapsedRealtime() + 4_000L;
            while (SystemClock.elapsedRealtime() < deadline) {
                W04GuestShell.CommandResult alive = guestShell.run(
                        "pgrep -x blender >/dev/null 2>&1 && echo ALIVE || echo GONE", 3_000L);
                if (alive.completed() && alive.output() != null && alive.output().contains("GONE")) {
                    break;
                }
                guestShell.run("pkill -9 -x blender 2>/dev/null || true", 3_000L);
                SystemClock.sleep(200L);
            }
        } catch (Exception ignored) {
            // Best-effort cleanup between benchmark runs.
        }
    }

    /**
     * Measures genuine post-window input-to-display latency using 5 real key taps in a transient
     * foot window timed to the next display frame arrival.
     */
    private double[] samplePostWindowInputToDisplayLatencyMs(DisplayChannel channel, int frameW, int frameH) {
        List<Double> samples = new ArrayList<>(5);
        try {
            guestShell.run(W04GuestShell.asDesktopUser(
                    "setsid -f foot --app-id w04-probe-foot -e sh -c 'cat >/dev/null' </dev/null >/dev/null 2>&1"),
                    6_000L);
            SystemClock.sleep(500L);
            AtomicLong waitSendNs = new AtomicLong(0L);
            AtomicLong arrivedNs = new AtomicLong(0L);
            DisplayChannel.FrameListener latListener = f -> {
                long now = System.nanoTime();
                long s = waitSendNs.get();
                if (s > 0L && now >= s) {
                    arrivedNs.compareAndSet(0L, now);
                }
            };
            channel.registerFrameListener(latListener);
            try {
                long focusTs = System.nanoTime();
                channel.sendInputEvent(PointerEvent.motion(frameW * 0.5, frameH * 0.5, 0.0, 0.0, focusTs));
                channel.sendInputEvent(PointerEvent.buttonDown(frameW * 0.5, frameH * 0.5, PointerEvent.BUTTON_LEFT, focusTs + 500L));
                channel.sendInputEvent(PointerEvent.buttonUp(frameW * 0.5, frameH * 0.5, PointerEvent.BUTTON_LEFT, focusTs + 1_000L));
                SystemClock.sleep(150L);
                for (int i = 0; i < 5; i++) {
                    arrivedNs.set(0L);
                    long t0 = System.nanoTime();
                    waitSendNs.set(t0);
                    sendLinuxKeyTap(channel, LINUX_KEY_D, 0);
                    long deadline = SystemClock.elapsedRealtime() + 800L;
                    while (arrivedNs.get() == 0L && SystemClock.elapsedRealtime() < deadline) {
                        SystemClock.sleep(4L);
                    }
                    long t1 = arrivedNs.get();
                    waitSendNs.set(0L);
                    if (t1 >= t0) {
                        samples.add((t1 - t0) / 1_000_000.0);
                    }
                    SystemClock.sleep(80L);
                }
            } finally {
                channel.unregisterFrameListener(latListener);
                guestShell.run("pkill -f 'w04-probe-foot' 2>/dev/null || true", 5_000L);
            }
        } catch (Exception ignored) {
            // Fall back to empty array if latency probe cannot run.
        }
        double[] out = new double[samples.size()];
        for (int i = 0; i < samples.size(); i++) out[i] = samples.get(i);
        return out;
    }

    // ------------------------------------------------------------------ 6. Clean Teardown

    private JSONObject stopInstanceCleanly() throws Exception {
        stage = "teardown_stop_instance";
        long startMs = SystemClock.elapsedRealtime();
        DesktopEntryPolicy.setQaUmlDisplayTransportOverride(null);

        UmlInstanceLauncher.Session umlSession = session;
        UmlShmDisplayLayout.LayoutPaths layout = umlSession != null ? umlSession.displayShmLayout() : null;
        UmlGpuBackendSupervisor gpuSup = umlSession != null ? umlSession.gpuSupervisorForTest() : null;

        DesktopActivity desktop = activities.desktop;
        if (desktop != null && !desktop.isFinishing() && !desktop.isDestroyed()) {
            onUi(desktop::finish);
            SystemClock.sleep(300L);
        }

        ExecutionSession live = instanceId != null ? ExecutionSessionRegistry.get(instanceId) : umlSession;
        boolean forced = false;
        if (live != null) {
            try {
                TerminalActivity.requestInstancePower(instanceId, live, false);
            } catch (IOException ignored) {
                // Fall back to force stop below if graceful stop does not settle.
            }
            if (!until(() -> ExecutionSessionRegistry.get(instanceId) != live, 15_000L)) {
                forced = true;
                try {
                    TerminalActivity.requestInstancePower(instanceId, live, true);
                } catch (IOException ignored) {
                    // Explicit stopRuntime fallback below.
                }
                if (!until(() -> ExecutionSessionRegistry.get(instanceId) != live, 15_000L)
                        && umlSession != null) {
                    umlSession.stopRuntime(5_000L);
                }
            }
        } else if (umlSession != null && umlSession.isRuntimeAlive()) {
            forced = true;
            umlSession.stopRuntime(5_000L);
        }

        session = null;
        displaySession = null;
        holder = null;
        guestShell = null;

        int sharedUnmapErrno = umlSession != null ? umlSession.lastSharedUnmapErrno() : 0;
        boolean shmDirCleaned = (layout == null || !Files.exists(layout.endpointDir()));
        int gpuResidual = gpuSup != null ? gpuSup.residualProcessCount() : 0;

        return new JSONObject()
                .put("stopped", true)
                .put("forced", forced)
                .put("stop_elapsed_ms", SystemClock.elapsedRealtime() - startMs)
                .put("shared_unmap_errno", sharedUnmapErrno)
                .put("shm_dir_cleaned", shmDirCleaned)
                .put("gpu_residual_process_count", gpuResidual);
    }

    // ------------------------------------------------------------------ 7. Guest Sync & Instance Helpers

    private InstanceLifecycle.Instance findOrCreateDebianDesktopInstance(
            InstanceLifecycle.FileStore store,
            InstanceLifecycle.Controller controller,
            Path filesDir,
            int ramMb) throws IOException {
        Path rootsDir = filesDir.resolve("w04-desktop-roots");
        IsolatedQaExecutionEntry qa = new IsolatedQaExecutionEntry();
        if (requestedInstanceId != null && !requestedInstanceId.isEmpty()) {
            return qa.ensurePersistentDebianInstance(
                    store, controller, rootsDir, requestedInstanceId,
                    ramMb, DEFAULT_DEBIAN_DISK_BYTES,
                    IsolatedQaExecutionEntry.DEFAULT_DEBIAN_QA_HOSTNAME, 2);
        }
        String expectedProfileId = UmlKernelPayloadContract
                .descriptorFor(UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64)
                .profileId();
        for (InstanceLifecycle.Instance candidate : store.list()) {
            if (candidate.executionIdentity().strategy().strategy()
                            == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
                    && expectedProfileId.equals(candidate.kernelProfile())
                    && "debian".equals(candidate.distro().id())) {
                if (candidate.state() == InstanceLifecycle.State.CREATED) {
                    controller.beginProvisioning(candidate.id());
                    return controller.completeProvisioning(candidate.id());
                }
                return candidate;
            }
        }
        return qa.ensurePersistentDebianInstance(
                store, controller, rootsDir, null,
                ramMb, DEFAULT_DEBIAN_DISK_BYTES,
                IsolatedQaExecutionEntry.DEFAULT_DEBIAN_QA_HOSTNAME, 2);
    }

    private void configureOfficialSignedDebianMirror() throws Exception {
        W04GuestShell.CommandResult mirrorRes = guestShell.run(
                "printf 'Acquire::ForceIPv4 \"true\";\\nAcquire::Languages \"none\";\\n' > /etc/apt/apt.conf.d/99orchestella-uml-ipv4 "
                        + "&& printf 'deb http://mirrors.aliyun.com/debian trixie main contrib\\n"
                        + "deb http://mirrors.aliyun.com/debian trixie-updates main contrib\\n"
                        + "deb http://mirrors.aliyun.com/debian-security trixie-security main contrib\\n' > /etc/apt/sources.list "
                        + "&& chmod 0644 /etc/apt/sources.list /etc/apt/apt.conf.d/99orchestella-uml-ipv4 "
                        + "&& grep -q mirrors.aliyun.com /etc/apt/sources.list",
                15_000L);
        require(mirrorRes.completed() && mirrorRes.exitCode() == 0, "configure_signed_mirror_failed");
    }

    private int syncPackagedGuestFeatureBundleIfStale() throws Exception {
        GuestFeatureBundleExtractor.Bundle bundle;
        try (InputStream in = openPackagedGuestInit()) {
            bundle = GuestFeatureBundleExtractor.extract(in);
        }
        W04GuestShell.CommandResult existingRes = guestShell.run(
                "sha256sum /usr/local/lib/orchestella/* 2>/dev/null || true", 15_000L);
        Map<String, String> existingHashes = new HashMap<>();
        if (existingRes.completed() && existingRes.output() != null) {
            for (String line : existingRes.output().split("\n")) {
                String trimmed = line.trim();
                if (trimmed.length() < 66) continue;
                String[] parts = trimmed.split("\\s+", 2);
                if (parts.length == 2) {
                    String fullPath = parts[1].trim();
                    int slash = fullPath.lastIndexOf('/');
                    String name = slash >= 0 ? fullPath.substring(slash + 1) : fullPath;
                    existingHashes.put(name, parts[0].trim());
                }
            }
        }
        int updated = 0;
        for (GuestFeatureBundleExtractor.ExtractedFile file : bundle.files()) {
            String currentHash = existingHashes.get(file.fileName());
            if (file.sha256().equalsIgnoreCase(currentHash)) {
                continue;
            }
            stageGuestBinaryFile(
                    "/usr/local/lib/orchestella/" + file.fileName(),
                    file.content(),
                    String.format(Locale.ROOT, "0%o", file.modeOctal()),
                    file.sha256());
            updated++;
        }
        return updated;
    }

    private boolean syncCredsAndEnsureGuestShmAssets() throws Exception {
        boolean anyUpdated = false;
        byte[] credsBytes = UmlPersistentGuestScripts.debianCredsSetupScript().getBytes(StandardCharsets.UTF_8);
        String expectedCredsSha = W04ProcSampler.sha256Hex(credsBytes);
        W04GuestShell.CommandResult curCreds = guestShell.run(
                "sha256sum /usr/lib/orchestella/setup-creds.sh 2>/dev/null | awk '{print $1}' || true",
                10_000L);
        String actualCredsSha = curCreds.completed() && curCreds.output() != null ? curCreds.output().trim() : "";
        boolean credsUpdated = !expectedCredsSha.equalsIgnoreCase(actualCredsSha);
        if (credsUpdated) {
            stageGuestBinaryFile("/usr/lib/orchestella/setup-creds.sh", credsBytes, "0755", expectedCredsSha);
            anyUpdated = true;
        }

        W04GuestShell.CommandResult shmProbe = guestShell.run(
                "[ -x " + GUEST_SHM_CAPTURE_BIN + " ] && [ -r " + GUEST_SHM_FILE + " ] && echo OK || echo MISSING",
                10_000L);
        if (credsUpdated || !shmProbe.completed() || shmProbe.output() == null || !shmProbe.output().contains("OK")) {
            guestShell.run("/usr/lib/orchestella/setup-creds.sh >/dev/null 2>&1 || true", 20_000L);
            anyUpdated = true;
        }

        // If orchestella-shm-capture is still missing on guest, stage it directly from APK assets.
        W04GuestShell.CommandResult binCheck = guestShell.run(
                "[ -x " + GUEST_SHM_CAPTURE_BIN + " ] && echo OK || echo MISSING", 5_000L);
        if (!binCheck.completed() || binCheck.output() == null || !binCheck.output().contains("OK")) {
            try (InputStream in = target.getAssets().open("uml-display-guest/orchestella-shm-capture")) {
                byte[] binBytes = readAllBytes(in);
                stageGuestBinaryFile(GUEST_SHM_CAPTURE_BIN, binBytes, "0755", W04ProcSampler.sha256Hex(binBytes));
                anyUpdated = true;
            } catch (IOException ignored) {
                // Will be caught by the strict guest_shm_assets_missing assertion.
            }
        }
        return anyUpdated;
    }

    private void stageGuestTextFile(String guestPath, String text) throws Exception {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        stageGuestBinaryFile(guestPath, bytes, "0644", W04ProcSampler.sha256Hex(bytes));
        guestShell.run("chown orchestella:orchestella " + W04GuestShell.shellQuote(guestPath) + " 2>/dev/null || true",
                5_000L);
    }

    private void stageGuestBinaryFile(String destPath, byte[] bytes, String modeOctal, String expectedSha)
            throws Exception {
        String b64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
        String parentDir = destPath.substring(0, Math.max(1, destPath.lastIndexOf('/')));
        W04GuestShell.CommandResult initTmp = guestShell.run(
                "mkdir -p " + W04GuestShell.shellQuote(parentDir)
                        + " && rm -f /tmp/.w0410_stage.b64 && : > /tmp/.w0410_stage.b64",
                10_000L);
        require(initTmp.completed() && initTmp.exitCode() == 0, "stage_init_failed");
        final int chunkSize = 1500;
        for (int off = 0; off < b64.length(); off += chunkSize) {
            String chunk = b64.substring(off, Math.min(b64.length(), off + chunkSize));
            W04GuestShell.CommandResult appendRes = guestShell.run(
                    "printf '%s' '" + chunk + "' >> /tmp/.w0410_stage.b64", 10_000L);
            require(appendRes.completed() && appendRes.exitCode() == 0, "stage_chunk_failed");
        }
        String next = destPath + ".next";
        W04GuestShell.CommandResult installRes = guestShell.run(
                "base64 -d /tmp/.w0410_stage.b64 > " + W04GuestShell.shellQuote(next)
                        + " && chmod " + modeOctal + " " + W04GuestShell.shellQuote(next)
                        + " && mv -f " + W04GuestShell.shellQuote(next) + " " + W04GuestShell.shellQuote(destPath)
                        + " && rm -f /tmp/.w0410_stage.b64"
                        + " && sha256sum " + W04GuestShell.shellQuote(destPath) + " | awk '{print $1}'",
                15_000L);
        require(installRes.completed() && installRes.exitCode() == 0, "stage_install_failed");
        String actualHash = installRes.output() == null ? "" : installRes.output().trim();
        require(expectedSha.equalsIgnoreCase(actualHash), "stage_hash_mismatch");
    }

    private InputStream openPackagedGuestInit() throws IOException {
        try {
            return PackagedAssetStreams.openResource(target, "guest_init");
        } catch (IOException ignored) {
            InputStream fallback = UmlInstanceLauncher.class.getResourceAsStream("/guest_init");
            if (fallback != null) {
                return fallback;
            }
            throw new IOException("guest_init_resource_unavailable");
        }
    }

    // ------------------------------------------------------------------ 8. Desktop, UI & Screenshot Helpers

    private void launchDesktopActivity() throws ProbeFailure {
        Intent desktopIntent = DesktopLaunchIntent.create(target, instanceId, bridgeToken, false)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        target.startActivity(desktopIntent);
        await(() -> activities.desktop != null && !activities.desktopPaused
                        && !activities.desktop.isFinishing() && !activities.desktop.isDestroyed(),
                UI_TIMEOUT_MS, "desktop_activity_resumed");
    }

    private void ensureDesktopForegroundAndConnected() throws Exception {
        if (activities.desktop == null || activities.desktopPaused
                || activities.desktop.isFinishing() || activities.desktop.isDestroyed()) {
            launchDesktopActivity();
        }
        await(() -> {
            DesktopActivity act = activities.desktop;
            if (act == null || act.isFinishing() || act.isDestroyed()) return false;
            DesktopSurfaceController surface = act.surfaceControllerForQa();
            return surface != null && surface.view().getController().getRenderer().getRenderedFrameCount() > 0;
        }, FIRST_FRAME_TIMEOUT_MS, "desktop_connected_frame");
    }

    private JSONObject waitForDesktopReadyState() throws Exception {
        ensureDesktopForegroundAndConnected();
        BridgeClient bridge = session.bridgeClient();
        require(bridge != null, "bridge_unavailable");
        AtomicReference<JSONObject> readyStatusRef = new AtomicReference<>();
        await(() -> {
            try {
                JSONObject st = queryDesktopStatus(bridge);
                if ("ready".equals(st.optString("state"))) {
                    readyStatusRef.set(st);
                    return true;
                }
            } catch (Exception ignored) {
                // Retry within timeout.
            }
            return false;
        }, FIRST_FRAME_TIMEOUT_MS, "guest_status_ready");
        return readyStatusRef.get();
    }

    private String readHudText() {
        DesktopActivity act = activities.desktop;
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            return "";
        }
        try {
            return onUi(() -> {
                DesktopHudController hud = act.hudControllerForQa();
                return hud != null && hud.hudTextView() != null
                        ? String.valueOf(hud.hudTextView().getText()) : "";
            });
        } catch (Exception ignored) {
            return "";
        }
    }

    private boolean captureEvidenceScreenshot(String fileName, DoubleBufferedRenderer renderer) {
        File capFile = new File(target.getFilesDir(), fileName);
        try {
            if (device.takeScreenshot(capFile) && capFile.isFile() && capFile.length() > 0L) {
                return true;
            }
        } catch (Exception ignored) {
            // Fall back to direct host FrameData RGBA -> PNG export.
        }
        return saveFrameDataAsPng(renderer != null ? renderer.getFrontBuffer() : null, capFile);
    }

    private static boolean saveFrameDataAsPng(DisplayChannel.FrameData frame, File dest) {
        if (frame == null || !frame.acquireRead()) {
            return false;
        }
        try {
            return writeFramePng(frame, dest);
        } finally {
            frame.releaseRead();
        }
    }

    private static boolean writeFramePng(DisplayChannel.FrameData frame, File dest) {
        int w = frame.width();
        int h = frame.height();
        int stride = frame.stride();
        ByteBuffer src = frame.asReadOnlyBuffer();
        if (src == null || src.remaining() < stride * h) {
            return false;
        }
        Bitmap bmp = null;
        try {
            int[] argb = new int[w * h];
            for (int y = 0; y < h; y++) {
                int rowBase = y * stride;
                int dstBase = y * w;
                for (int x = 0; x < w; x++) {
                    int off = rowBase + x * 4;
                    int r = src.get(off) & 0xFF;
                    int g = src.get(off + 1) & 0xFF;
                    int b = src.get(off + 2) & 0xFF;
                    argb[dstBase + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
            bmp = Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888);
            try (FileOutputStream out = new FileOutputStream(dest)) {
                return bmp.compress(Bitmap.CompressFormat.PNG, 100, out) && dest.length() > 0L;
            }
        } catch (Exception ignored) {
            return false;
        } finally {
            if (bmp != null && !bmp.isRecycled()) {
                bmp.recycle();
            }
        }
    }

    private float resolveDisplayRefreshHz(DesktopActivity desktop) {
        try {
            return onUi(() -> {
                Display d = desktop.getDisplay();
                return d != null ? d.getRefreshRate() : 60.0f;
            });
        } catch (Exception ignored) {
            return 60.0f;
        }
    }

    private void nudgePointer(int w, int h) {
        if (displaySession == null || !displaySession.isConnected()) return;
        long ts = System.nanoTime();
        double cx = Math.max(20.0, w * 0.5);
        double cy = Math.max(20.0, h * 0.5);
        displaySession.sendInputEvent(PointerEvent.motion(cx, cy, 2.0, 2.0, ts));
        displaySession.sendInputEvent(PointerEvent.motion(cx + 4.0, cy + 4.0, 4.0, 4.0, ts + 4_000_000L));
    }

    private static void sendLinuxKeyTap(DisplayChannel channel, int linuxKey, int modifiers) {
        long ts = System.nanoTime();
        channel.sendInputEvent(io.github.nyzeep.orchestella.runtime.contract.KeyEvent.press(linuxKey, modifiers, ts));
        channel.sendInputEvent(io.github.nyzeep.orchestella.runtime.contract.KeyEvent.release(
                linuxKey, modifiers, ts + 2_000_000L));
    }

    private JSONObject queryDesktopStatus(BridgeClient bridge) throws IOException, JSONException, ProbeFailure {
        BridgeClient.Result res = bridge.feature("STATUS", "desktop-labwc");
        require(res.accepted(), "desktop_status_rejected_" + res.responseKind());
        return new JSONObject(res.payload());
    }

    private DesktopActivity requireDesktop() throws ProbeFailure {
        DesktopActivity desktop = activities.desktop;
        require(desktop != null && !desktop.isFinishing() && !desktop.isDestroyed(), "desktop_activity_missing");
        return desktop;
    }

    private static DoubleBufferedRenderer rendererOf(DesktopActivity desktop) {
        return desktop.surfaceControllerForQa().view().getController().getRenderer();
    }

    private static String asDesktopUserWithGfx(boolean disableGpu, String innerCommand) {
        StringBuilder sb = new StringBuilder();
        if (disableGpu) {
            sb.append("export ORCHESTELLA_GPU_DISABLED=1; ");
        } else {
            sb.append("unset ORCHESTELLA_GPU_DISABLED DROIDLAYER_GPU_DISABLED VIRGL_FORCE_LLVMPIPE; ");
        }
        sb.append("if [ -r /etc/profile.d/10-orchestella-graphics.sh ]; then . /etc/profile.d/10-orchestella-graphics.sh; fi; ");
        sb.append("unset MESA_GL_VERSION_OVERRIDE MESA_GLES_VERSION_OVERRIDE; ");
        sb.append("if [ -S /tmp/.X11-unix/X0 ]; then export DISPLAY=:0; fi; ");
        sb.append(innerCommand);
        return W04GuestShell.asDesktopUser(sb.toString());
    }

    // ------------------------------------------------------------------ 9. Host CPU & Thermal Sampling

    private record HostProcSample(long timestampNs, long appTicks, long umlTicks, long gpuTicks) {}

    private record HostCpuDelta(double appCpuPct, double umlCpuPct, double gpuCpuPct) {}

    private static HostProcSample sampleHostProcs(long gpuPid) {
        long nowNs = System.nanoTime();
        long appTicks = Math.max(0L, readProcCpuTicks(Paths.get("/proc/self/stat")));
        long gpuTicks = gpuPid > 0L
                ? Math.max(0L, readProcCpuTicks(Paths.get("/proc", Long.toString(gpuPid), "stat")))
                : 0L;
        long umlTicks = 0L;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(Paths.get("/proc"))) {
            for (Path pidDir : entries) {
                String name = pidDir.getFileName().toString();
                if (!isNumericPid(name)) continue;
                String cmdline = readCmdline(pidDir);
                if (cmdline == null || !matchesUmlProcess(cmdline)) continue;
                long ticks = readProcCpuTicks(pidDir.resolve("stat"));
                if (ticks > 0L) umlTicks += ticks;
            }
        } catch (IOException | SecurityException ignored) {
            // Best-effort /proc scan.
        }
        return new HostProcSample(nowNs, appTicks, umlTicks, gpuTicks);
    }

    private static HostCpuDelta diffHostProcs(HostProcSample before, HostProcSample after) {
        long elapsedNs = Math.max(1L, after.timestampNs() - before.timestampNs());
        double elapsedSec = elapsedNs / 1_000_000_000.0;
        long clkTck = resolveClockTicksPerSecond();
        double appPct = (Math.max(0L, after.appTicks() - before.appTicks()) / (double) clkTck) / elapsedSec * 100.0;
        double umlPct = (Math.max(0L, after.umlTicks() - before.umlTicks()) / (double) clkTck) / elapsedSec * 100.0;
        double gpuPct = (Math.max(0L, after.gpuTicks() - before.gpuTicks()) / (double) clkTck) / elapsedSec * 100.0;
        return new HostCpuDelta(
                W04ProcSampler.round2(appPct),
                W04ProcSampler.round2(umlPct),
                W04ProcSampler.round2(gpuPct));
    }

    private static double readThermalMaxC() {
        double maxC = -1.0;
        Path thermalDir = Paths.get("/sys/class/thermal");
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(thermalDir, "thermal_zone*")) {
            for (Path zone : entries) {
                Path tempFile = zone.resolve("temp");
                if (!Files.isReadable(tempFile)) continue;
                try {
                    String raw = new String(Files.readAllBytes(tempFile), StandardCharsets.US_ASCII).trim();
                    long val = Long.parseLong(raw);
                    double c = Math.abs(val) > 1000L ? (val / 1000.0) : (double) val;
                    if (c > 0.0 && c < 130.0 && c > maxC) {
                        maxC = c;
                    }
                } catch (Exception ignored) {
                    // Skip unreadable or non-numeric thermal zone.
                }
            }
        } catch (IOException | SecurityException ignored) {
            // SELinux may restrict thermal sysfs on some builds.
        }
        return maxC > 0.0 ? W04ProcSampler.round2(maxC) : -1.0;
    }

    private static double maxThermal(double a, double b) {
        if (a < 0.0) return b;
        if (b < 0.0) return a;
        return Math.max(a, b);
    }

    private static long resolveClockTicksPerSecond() {
        try {
            long tck = Os.sysconf(OsConstants._SC_CLK_TCK);
            if (tck > 0L) return tck;
        } catch (Throwable ignored) {
            // Standard Linux USER_HZ fallback.
        }
        return 100L;
    }

    private static long readProcCpuTicks(Path statPath) {
        try {
            String raw = new String(Files.readAllBytes(statPath), StandardCharsets.US_ASCII);
            int closeParen = raw.lastIndexOf(')');
            if (closeParen < 0 || closeParen + 2 >= raw.length()) return -1L;
            String[] fields = raw.substring(closeParen + 2).trim().split("\\s+");
            if (fields.length <= 12) return -1L;
            return Math.max(0L, Long.parseLong(fields[11])) + Math.max(0L, Long.parseLong(fields[12]));
        } catch (IOException | NumberFormatException | SecurityException ignored) {
            return -1L;
        }
    }

    private static String readCmdline(Path pidDir) {
        try {
            byte[] raw = Files.readAllBytes(pidDir.resolve("cmdline"));
            return raw.length == 0 ? null : new String(raw, StandardCharsets.ISO_8859_1);
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    private static boolean isNumericPid(String name) {
        if (name.isEmpty()) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static boolean matchesUmlProcess(String cmdline) {
        for (String marker : UML_PROC_MARKERS) {
            if (cmdline.contains(marker)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ 10. Persistence, Sanitization & Utils

    private void appendJsonlLine(JSONObject record) throws IOException {
        if (jsonlPath == null || record == null) return;
        byte[] line = (record.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        Files.write(jsonlPath, line,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE);
    }

    private void persistResult(JSONObject payload) throws IOException, JSONException {
        File dir = target.getFilesDir();
        Path dst = dir.toPath().resolve(RESULT_FILE_NAME);
        Path tmp = dir.toPath().resolve(RESULT_FILE_NAME + ".tmp");
        Files.write(tmp, (payload.toString(2) + "\n").getBytes(StandardCharsets.UTF_8));
        Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private void deleteFlagQuietly(String fileName) {
        if (target == null) return;
        try {
            Files.deleteIfExists(target.getFilesDir().toPath().resolve(fileName));
        } catch (IOException ignored) {
            // Best-effort flag cleanup.
        }
    }

    private static List<String> parseScenarios(String raw) {
        Set<String> parsed = new LinkedHashSet<>();
        if (raw != null && !raw.isBlank()) {
            for (String token : raw.split(",")) {
                String cleaned = token.trim().toLowerCase(Locale.ROOT);
                if (VALID_SCENARIOS.contains(cleaned)) {
                    parsed.add(cleaned);
                }
            }
        }
        return new ArrayList<>(parsed);
    }

    private String sanitizeText(String raw, int maxChars) {
        if (raw == null) return "";
        String s = raw.replace("\r", "");
        if (bridgeToken != null && bridgeToken.length() >= 8) {
            s = s.replace(bridgeToken, "[REDACTED_TOKEN]");
        }
        s = HEX_64_PATTERN.matcher(s).replaceAll("[REDACTED_TOKEN64]");
        s = MAC_PATTERN.matcher(s).replaceAll("[REDACTED_MAC]");
        s = TOKEN_KV_PATTERN.matcher(s).replaceAll("$1$2[REDACTED]");
        Matcher ipM = IPV4_PATTERN.matcher(s);
        StringBuffer ipBuf = new StringBuffer();
        while (ipM.find()) {
            String match = ipM.group();
            if ("127.0.0.1".equals(match) || "10.0.2.2".equals(match)) {
                ipM.appendReplacement(ipBuf, Matcher.quoteReplacement(match));
            } else {
                ipM.appendReplacement(ipBuf, "[REDACTED_IP]");
            }
        }
        ipM.appendTail(ipBuf);
        s = ipBuf.toString();
        if (maxChars > 0 && s.length() > maxChars) {
            return s.substring(0, maxChars) + "...[truncated]";
        }
        return s;
    }

    private static byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (n > 0) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static int parseBoundedInt(String raw, int fallback, int min, int max) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            int val = Integer.parseInt(raw.trim());
            return Math.max(min, Math.min(max, val));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static long parseLongSafe(String raw, long fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private <T> T onUi(Supplier<T> operation) {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<RuntimeException> error = new AtomicReference<>();
        runOnMainSync(() -> {
            try {
                result.set(operation.get());
            } catch (RuntimeException failure) {
                error.set(failure);
            }
        });
        if (error.get() != null) throw error.get();
        return result.get();
    }

    private void onUi(Runnable operation) {
        onUi(() -> {
            operation.run();
            return null;
        });
    }

    private static void await(BooleanSupplier condition, long timeoutMs, String label) throws ProbeFailure {
        require(until(condition, timeoutMs), label);
    }

    private static boolean until(BooleanSupplier condition, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        do {
            if (condition.getAsBoolean()) return true;
            SystemClock.sleep(50L);
        } while (SystemClock.elapsedRealtime() < deadline);
        return condition.getAsBoolean();
    }

    private static void require(boolean condition, String label) throws ProbeFailure {
        if (!condition) throw new ProbeFailure(label);
    }

    private static final class ProbeFailure extends Exception {
        ProbeFailure(String label) {
            super(label);
        }
    }

    private static final class ActivityTracker implements Application.ActivityLifecycleCallbacks {
        volatile DesktopActivity desktop;
        volatile boolean desktopPaused;

        @Override
        public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
            if (activity instanceof MainActivity || activity instanceof DesktopActivity) {
                activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        }

        @Override
        public void onActivityResumed(Activity activity) {
            if (activity instanceof DesktopActivity d) {
                desktop = d;
                desktopPaused = false;
            }
        }

        @Override
        public void onActivityPaused(Activity activity) {
            if (activity == desktop) {
                desktopPaused = true;
            }
        }

        @Override public void onActivityStarted(Activity activity) {}
        @Override public void onActivityStopped(Activity activity) {}
        @Override public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

        @Override
        public void onActivityDestroyed(Activity activity) {
            if (activity == desktop) {
                desktop = null;
                desktopPaused = true;
            }
        }
    }
}
