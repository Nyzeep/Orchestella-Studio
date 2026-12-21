package io.github.nyzeep.orchestella;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Debug;
import android.os.Process;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.util.Base64;
import android.util.Log;
import android.view.WindowManager;
import androidx.test.uiautomator.UiDevice;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.DisplayMode;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.runtime.contract.KeyEvent;
import io.github.nyzeep.orchestella.runtime.contract.PointerEvent;
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig;
import io.github.nyzeep.orchestella.runtime.engineuml.GuestFeatureBundleExtractor;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuBackendSupervisor;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlKernelPayloadContract;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlPersistentGuestScripts;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Isolated QA acceptance instrumentation for Wave 04.09 real-device UML GPU acceleration,
 * paired 3D benchmarks, Blender productivity workflow, sustained thermal/memory stress, and
 * SIGKILL host GPU fault-injection verification in {@code io.github.nyzeep.orchestella.qa.w04}.
 *
 * <p>Strictly enforces Orchestella honesty and sanitization policies:
 * <ul>
 *   <li>NEVER sets {@code MESA_GL_VERSION_OVERRIDE} or {@code MESA_GLES_VERSION_OVERRIDE}.</li>
 *   <li>NEVER logs or serializes {@code bridgeToken}, {@code gpu.token}, device serials,
 *       OEM/model strings, IP/MAC addresses, or clipboard plaintext.</li>
 *   <li>Reports host Tier 2 rejections honestly without faking hardware acceleration.</li>
 * </ul>
 */
public final class W04GpuBlenderAcceptanceProbe extends Instrumentation {
    private static final String TAG = "W04GpuBlenderProbe";
    private static final String QA_PACKAGE = "io.github.nyzeep.orchestella.qa.w04";
    private static final String SCHEMA = "orchestella-w04-09-gpu-blender-probe-v1";
    private static final String RESULT_FILE_NAME = "w04-09-probe-result.json";
    private static final String RESULT_BUNDLE_KEY = "w04_09_result";

    private static final String SHOT_HUD_HW = "w04-09-hud-hw.png";
    private static final String SHOT_BENCH_ACTIVE = "w04-09-bench-active.png";
    private static final String SHOT_BLENDER_GUI = "w04-09-blender-gui.png";
    private static final String SHOT_SUZANNE_EEVEE = "w04-09-suzanne-eevee.png";
    private static final String SHOT_SUZANNE_CYCLES = "w04-09-suzanne-cycles.png";
    private static final String SHOT_HUD_FALLBACK = "w04-09-hud-fallback.png";

    private static final int MIN_BLENDER_RAM_MB = 3072;
    private static final long DEFAULT_DEBIAN_DESKTOP_DISK_BYTES = 6L * 1024L * 1024L * 1024L;
    private static final int DEFAULT_STRESS_SECONDS = 300;
    private static final int DEFAULT_BENCH_SECONDS = 15;
    private static final long BOOT_TIMEOUT_MS = 720_000L;
    private static final long INSTALL_TIMEOUT_MS = 1_200_000L;
    private static final long DESKTOP_START_TIMEOUT_MS = 120_000L;
    private static final long FIRST_FRAME_TIMEOUT_MS = 45_000L;
    private static final long UI_TIMEOUT_MS = 15_000L;
    private static final long FAULT_FALLBACK_TIMEOUT_MS = 6_000L;
    private static final int MAX_RAW_TEXT_CHARS = 4096;
    private static final int LINUX_KEY_LEFTALT = 56;

    private static final Set<String> VALID_PHASES = Set.of(
            "all", "driver_truth", "paired_bench", "blender", "stress_fault",
            "host_present", "host_composite_ab", "host_composite_soak", "host_composite_scene",
            "host_composite_window", "host_composite_recovery", "host_composite_app",
            "host_composite_desktop");

    private static final String[] UML_PROC_MARKERS = {
        "libuml_kernel", "libuml_stub", "libuml_net", "libuml_passt"
    };

    private static final byte[] PNG_MAGIC = new byte[] {
        (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };

    private static final Pattern HEX_64_PATTERN = Pattern.compile("\\b[0-9a-fA-F]{64}\\b");
    private static final Pattern MAC_PATTERN = Pattern.compile(
            "\\b(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}\\b");
    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "\\b(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}\\b");
    private static final Pattern TOKEN_KV_PATTERN = Pattern.compile(
            "(?i)(token|secret|password)\\s*([=:])\\s*([^\\s\"',;]+)");
    private static final Pattern GLMARK2_SCORE_PATTERN = Pattern.compile(
            "glmark2\\s+Score:\\s*([0-9]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern GLMARK2_SCENE_PATTERN = Pattern.compile(
            "\\[([^\\]]+)\\]\\s+([^\\n]*?):(?:[^\\n]*\\n)?\\s*FPS:\\s*([0-9]+(?:\\.[0-9]+)?)\\s+FrameTime:\\s*([0-9]+(?:\\.[0-9]+)?)\\s*ms");

    private Bundle arguments;
    private Context target;
    private UiDevice device;
    private String runToken;
    private String phase;
    private String requestedInstanceId;
    private String abWorkloadsArg;
    private int abRounds;
    private int abWarmupSeconds;
    private int soakMinutes;
    private int soakWarmupSeconds;
    private int stressSeconds;
    private int benchSeconds;
    private boolean skipStop;

    private String stage = "arguments";
    private String instanceId;
    private String bridgeToken; // Session-only memory; never logged or serialized.
    private UmlInstanceLauncher.Session session;
    private PersistentTerminalSessionPool.SessionHolder holder;
    private W04GuestShell guestShell;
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
            phase = arguments.getString("phase", "all");
            requestedInstanceId = arguments.getString("instance_id", "");
            abWorkloadsArg = arguments.getString("workloads", "vkcube");
            abRounds = parseBoundedInt(arguments.getString("rounds", ""), 10, 1, 50);
            abWarmupSeconds = parseBoundedInt(arguments.getString("warmup_seconds", ""), 120, 0, 300);
            soakMinutes = parseBoundedInt(arguments.getString("soak_minutes", ""), 30, 1, 60);
            soakWarmupSeconds = parseBoundedInt(arguments.getString("soak_warmup_seconds", ""), 120, 0, 300);
            stressSeconds = parseBoundedInt(
                    arguments.getString("stress_seconds", ""), DEFAULT_STRESS_SECONDS, 30, 360);
            benchSeconds = parseBoundedInt(
                    arguments.getString("bench_seconds", ""), DEFAULT_BENCH_SECONDS, 5, 60);
            skipStop = Boolean.parseBoolean(arguments.getString("skip_stop", "false"));

            require(runToken.matches("[0-9a-f]{32}"), "run_token");
            require(VALID_PHASES.contains(phase), "phase");
            require(requestedInstanceId.isEmpty() || requestedInstanceId.matches("[A-Za-z0-9._-]{1,64}"),
                    "instance_id");

            payload.put("schema", SCHEMA)
                    .put("run_token", runToken)
                    .put("phase", phase)
                    .put("stress_seconds", stressSeconds)
                    .put("bench_seconds", benchSeconds)
                    .put("skip_stop", skipStop)
                    .put("serials_recorded", false)
                    .put("models_recorded", false)
                    .put("tokens_recorded", false);

            JSONObject phases = new JSONObject();
            payload.put("phases", phases);
            executePipeline(phases, payload);

            payload.put("instance_id", instanceId == null ? JSONObject.NULL : instanceId)
                    .put("status", "ok")
                    .put("phases", phases);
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
                        .put("phase", phase == null ? "" : phase)
                        .put("instance_id", instanceId == null ? JSONObject.NULL : instanceId)
                        .put("status", "error")
                        .put("failed_stage", stage)
                        .put("error", sanitizeText(errorLabel, 256));
                persistResult(payload);
            } catch (Exception ignored) {
                // Best-effort error artifact capture.
            }
            result.putString("w04_09_stage", stage);
            result.putString("w04_09_error", sanitizeText(errorLabel, 256));
            result.putString(RESULT_BUNDLE_KEY, payload.toString());
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void executePipeline(JSONObject results, JSONObject payload) throws Exception {
        device = UiDevice.getInstance(this);
        Application application = (Application) target.getApplicationContext();
        SettingsManager settings = new SettingsManager(target);
        boolean previousKeepScreenOn = settings.isTerminalKeepScreenOn();
        boolean previousClipboardSync = settings.isDesktopClipboardSyncEnabled();
        String previousTransport = DesktopEntryPolicy.getQaUmlDisplayTransportOverride();
        boolean hostCompositePhase = "host_present".equals(phase) || phase.startsWith("host_composite_");

        application.registerActivityLifecycleCallbacks(activities);
        try {
            wakeAndUnlock();
            settings.setTerminalKeepScreenOn(true);
            if (!usesPreparedWaylandInstance()) settings.setDesktopClipboardSyncEnabled(true);

            boolean runAll = "all".equals(phase);
            if (hostCompositePhase) {
                DesktopEntryPolicy.setQaUmlDisplayTransportOverride("shm");
            }
            results.put("boot_and_desktop", ensureDesktopReady(true));

            if (runAll || "driver_truth".equals(phase)) {
                results.put("driver_truth", runDriverTruthPhase());
            } else {
                ensureDesktopForegroundAndConnected();
            }

            if (runAll || "paired_bench".equals(phase)) {
                results.put("paired_bench", runPairedBenchPhase());
            }

            // Deliberately excluded from "all" and from desktop readiness gate.
            if ("host_present".equals(phase)) {
                runHostPresent(results);
            } else if ("host_composite_scene".equals(phase)) {
                results.put(phase, runHostCompositeScene());
            } else if ("host_composite_window".equals(phase) || "host_composite_recovery".equals(phase)) {
                results.put(phase, runHostCompositeWindow("host_composite_recovery".equals(phase)));
            } else if ("host_composite_app".equals(phase)) {
                results.put(phase, runWaylandApp());
            } else if ("host_composite_desktop".equals(phase)) {
                results.put(phase, runDesktopBlend());
            } else if ("host_composite_ab".equals(phase)) {
                runHostCompositeAb(results, payload);
            } else if ("host_composite_soak".equals(phase)) {
                runHostCompositeSoak(results, payload);
            }

            if (runAll || "blender".equals(phase)) {
                runBlenderPhase(results);
            }

            if (runAll || "stress_fault".equals(phase)) {
                results.put("stress_fault", runStressAndFaultPhase());
            }

            if (!skipStop && session != null && ExecutionSessionRegistry.get(instanceId) == session) {
                results.put("stop", stopInstanceCleanly());
            } else if (results.has("stress_fault")
                    && results.getJSONObject("stress_fault").has("clean_shutdown")) {
                results.put("stop", results.getJSONObject("stress_fault").getJSONObject("clean_shutdown"));
            } else if (!results.has("stop")) {
                results.put("stop", new JSONObject().put("skipped", skipStop).put("stopped", !skipStop));
            }
        } finally {
            try {
                device.unfreezeRotation();
            } catch (Exception ignored) {
                // Best-effort rotation restore.
            }
            if (hostCompositePhase) {
                DesktopEntryPolicy.setQaUmlDisplayTransportOverride(previousTransport);
            }
            application.unregisterActivityLifecycleCallbacks(activities);
            settings.setTerminalKeepScreenOn(previousKeepScreenOn);
            settings.setDesktopClipboardSyncEnabled(previousClipboardSync);
            if (!skipStop && session != null
                    && ExecutionSessionRegistry.get(instanceId) == session) {
                try {
                    stopInstanceCleanly();
                } catch (Exception ignored) {
                    // Best-effort cleanup after unexpected failure.
                }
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

    // ------------------------------------------------------------------ 2. Instance Prep & Boot

    private boolean usesPreparedWaylandInstance() {
        return "host_composite_app".equals(phase) || "host_composite_recovery".equals(phase)
                || "host_composite_desktop".equals(phase);
    }

    private JSONObject ensureDesktopReady(boolean requireGpuEnabled) throws Exception {
        stage = "ensure_instance";
        long bootStartMs = SystemClock.elapsedRealtime();
        Path filesDir = target.getFilesDir().toPath();
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(filesDir.resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        boolean preparedOnly = usesPreparedWaylandInstance();
        if (preparedOnly) require(!requestedInstanceId.isEmpty() && !skipStop, "app_explicit_instance");
        InstanceLifecycle.Instance instance = preparedOnly ? store.load(requestedInstanceId)
                : findOrCreateDebianDesktopInstance(store, controller, filesDir);
        instanceId = instance.id();

        VmHardwareConfig currentHw = instance.hardwareConfig();
        int ramBeforeMb = currentHw.ramMegabytes();
        boolean gpuBefore = currentHw.gpuAccelerationEnabled();
        boolean needsRamUpgrade = ramBeforeMb < MIN_BLENDER_RAM_MB;
        boolean needsGpuToggle = gpuBefore != requireGpuEnabled;

        ExecutionSession existing = ExecutionSessionRegistry.get(instanceId);
        if (preparedOnly) {
            require(existing == null && instance.state() == InstanceLifecycle.State.STOPPED
                    && instance.executionIdentity().strategy().strategy()
                            == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
                    && "debian".equals(instance.distro().id()) && gpuBefore, "app_requires_stopped_gpu_uml");
        }
        if (existing != null && (needsRamUpgrade || needsGpuToggle)) {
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
        boolean hardwareUpdated = false;
        if (!preparedOnly && existing == null && (currentHw.ramMegabytes() < MIN_BLENDER_RAM_MB
                || currentHw.gpuAccelerationEnabled() != requireGpuEnabled)) {
            VmHardwareConfig upgraded = currentHw
                    .withRamMegabytes(Math.max(MIN_BLENDER_RAM_MB, currentHw.ramMegabytes()))
                    .withGpuAcceleration(requireGpuEnabled);
            instance = controller.updateHardwareConfig(instanceId, upgraded);
            hardwareUpdated = true;
            Log.i(TAG, "upgraded instance hardware ram_mb=" + upgraded.ramMegabytes()
                    + " gpu_enabled=" + upgraded.gpuAccelerationEnabled());
        }

        bridgeToken = instance.bridgeToken();
        require(bridgeToken != null && !bridgeToken.isBlank(), "missing_bridge_token");

        DesktopEntryPolicy.setQaDesktopEntryEnabled(true);
        DesktopEntryPolicy.setQaExperimentalZrleEnabled(true);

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

        stage = "await_bridge_and_pty";
        await(() -> {
            BridgeClient bc = session.bridgeClient();
            return bc != null && bc.isReady();
        }, BOOT_TIMEOUT_MS, "bridge_ready");

        await(() -> (holder = PersistentTerminalSessionPool.getInstance().getHolder(instanceId)) != null,
                UI_TIMEOUT_MS, "terminal_holder");
        await(() -> holder.getScreenModel().hasObservedShellPrompt(), BOOT_TIMEOUT_MS, "shell_prompt");
        guestShell = new W04GuestShell(holder, runToken);

        int syncedGuestScripts = 0;
        boolean syncedGraphicsScript = false;
        if ("host_composite_desktop".equals(phase)) {
            stage = "desktop_blend_sync";
            syncedGuestScripts = syncDesktopBlendScripts();
        }
        if (!preparedOnly) {
            configureOfficialSignedDebianMirror();
            // Clear stale interrupted bootstrap state if no bootstrap worker is alive.
            guestShell.run(
                    "if [ -f /var/lib/orchestella/features/bootstrap-desktop-labwc.json ] && [ ! -f /var/lib/orchestella/features/desktop-labwc.json ]; then "
                            + "pid=$(cat /var/lib/orchestella/features/python-bootstrap.lock/pid 2>/dev/null || echo 0); "
                            + "if [ \"$pid\" -le 0 ] 2>/dev/null || ! kill -0 \"$pid\" 2>/dev/null; then "
                            + "rm -rf /var/lib/orchestella/features/python-bootstrap.lock /var/lib/orchestella/features/bootstrap-desktop-labwc.json; "
                            + "fi; fi",
                    10_000L);
            syncedGuestScripts = syncPackagedGuestFeatureBundleIfStale();
            syncedGraphicsScript = syncPackagedGraphicsProfileIfStale();
        }
        Log.i(TAG, "guest_sync updated_files=" + syncedGuestScripts
                + " graphics_script_updated=" + syncedGraphicsScript);

        stage = "desktop_feature_status";
        BridgeClient bridge = session.bridgeClient();
        require(bridge != null, "bridge_unavailable");
        JSONObject statusJson = queryDesktopStatus(bridge);
        boolean wasAlreadyInstalled = statusJson.optBoolean("installed", false);
        long installElapsedMs = 0L;

        if (!wasAlreadyInstalled || "planned".equals(statusJson.optString("state"))
                || "failed".equals(statusJson.optString("state"))
                || "cancelled".equals(statusJson.optString("state"))) {
            require(!preparedOnly, "app_requires_installed_desktop");
            stage = "desktop_feature_install";
            guestShell.run("DEBIAN_FRONTEND=noninteractive dpkg --configure -a >/dev/null 2>&1 || true", 120_000L);
            long installStart = SystemClock.elapsedRealtime();
            if (!"installing".equals(statusJson.optString("state"))) {
                BridgeClient.Result installRes = bridge.feature("INSTALL", "desktop-labwc");
                require(installRes.accepted(), "desktop_install_rejected_" + installRes.responseKind());
            }
            long installDeadline = SystemClock.elapsedRealtime() + INSTALL_TIMEOUT_MS;
            int transientUnavailable = 0;
            while (SystemClock.elapsedRealtime() < installDeadline) {
                try {
                    statusJson = queryDesktopStatus(bridge);
                    transientUnavailable = 0;
                } catch (ProbeFailure transientStatus) {
                    if (transientStatus.getMessage() != null
                            && transientStatus.getMessage().contains("features-unavailable")
                            && ++transientUnavailable <= 10) {
                        SystemClock.sleep(3_000L);
                        continue;
                    }
                    throw transientStatus;
                }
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
            installElapsedMs = SystemClock.elapsedRealtime() - installStart;
        }

        stage = "desktop_feature_start";
        long startBegin = SystemClock.elapsedRealtime();
        String currentState = statusJson.optString("state");
        if (("host_composite_scene".equals(phase) || "host_composite_desktop".equals(phase))
                && syncedGuestScripts > 0 && !reusedRunningSession
                && ("awaiting-frame".equals(currentState) || "ready".equals(currentState))) {
            // A warm QA image may already be running the old single-stream relay.
            require(bridge.feature("STOP", "desktop-labwc").accepted(), "scene_relay_restart");
            currentState = "stopped";
        }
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
        long desktopStartMs = SystemClock.elapsedRealtime() - startBegin;
        session.markDesktopFeatureReady(true);

        stage = "launch_desktop_activity";
        launchDesktopActivity();
        waitForDesktopReadyState();

        VmHardwareConfig finalHw = store.load(instanceId).hardwareConfig();
        return new JSONObject()
                .put("instance_id", instanceId)
                .put("reused_running_session", reusedRunningSession)
                .put("ram_mb_before", ramBeforeMb)
                .put("ram_mb_active", finalHw.ramMegabytes())
                .put("gpu_enabled_before", gpuBefore)
                .put("gpu_enabled_active", finalHw.gpuAccelerationEnabled())
                .put("hardware_updated", hardwareUpdated)
                .put("guest_pid", session.guestPid())
                .put("gpu_daemon_pid", session.getGpuDaemonPid())
                .put("gpu_host_state", session.umlGpuHostState().name())
                .put("kernel_profile", session.kernelProfile())
                .put("was_already_installed", wasAlreadyInstalled)
                .put("install_elapsed_ms", installElapsedMs)
                .put("desktop_start_ms", desktopStartMs)
                .put("boot_and_ready_ms", SystemClock.elapsedRealtime() - bootStartMs)
                .put("synced_guest_scripts", syncedGuestScripts)
                .put("synced_graphics_script", syncedGraphicsScript);
    }

    private InstanceLifecycle.Instance findOrCreateDebianDesktopInstance(
            InstanceLifecycle.FileStore store,
            InstanceLifecycle.Controller controller,
            Path filesDir) throws IOException {
        Path rootsDir = filesDir.resolve("w04-desktop-roots");
        IsolatedQaExecutionEntry qa = new IsolatedQaExecutionEntry();
        if (requestedInstanceId != null && !requestedInstanceId.isEmpty()) {
            return qa.ensurePersistentDebianInstance(
                    store, controller, rootsDir, requestedInstanceId,
                    MIN_BLENDER_RAM_MB, DEFAULT_DEBIAN_DESKTOP_DISK_BYTES,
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
                MIN_BLENDER_RAM_MB, DEFAULT_DEBIAN_DESKTOP_DISK_BYTES,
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

    // ------------------------------------------------------------------ 3. Phase 1: driver_truth

    private JSONObject runDriverTruthPhase() throws Exception {
        stage = "driver_truth";
        ensureDesktopForegroundAndConnected();
        JSONObject readyStatus = waitForDesktopReadyState();

        // Allow HUD 500ms tick to settle with updated GPU runtime verdict.
        AtomicReference<String> hudTextRef = new AtomicReference<>("");
        until(() -> {
            String text = readHudText();
            hudTextRef.set(text);
            return text.contains("UML") && text.contains("Wayland");
        }, 5_000L);
        String hudText = hudTextRef.get();

        boolean hudHwShotSaved = captureScreenshot(SHOT_HUD_HW);

        // Cross-check profilectl status desktop-labwc inside guest.
        W04GuestShell.CommandResult profilectlRes = guestShell.run(
                "python3 /usr/local/lib/orchestella/profilectl.py status desktop-labwc 2>/dev/null || true",
                15_000L);
        JSONObject profilectlJson = tryParseJsonObject(profilectlRes.output());

        // Install official Debian 13 graphics/benchmark packages if missing.
        stage = "driver_truth_apt_packages";
        JSONObject installedPackages = ensureGraphicsBenchPackages();

        // Inspect /run/orchestella/gpu.probe.json and graphics env (strictly excluding token contents).
        stage = "driver_truth_env_probe";
        W04GuestShell.CommandResult probeJsonRes = guestShell.run(
                "cat /run/orchestella/gpu.probe.json 2>/dev/null || true", 10_000L);
        JSONObject gpuProbeJson = tryParseJsonObject(probeJsonRes.output());

        W04GuestShell.CommandResult envRes = guestShell.run(
                asDesktopUserWithGfx(false,
                        "env | grep -E '^(ORCHESTELLA_VK|ORCHESTELLA_GPU|ORCHESTELLA_GRAPHICS|ORCHESTELLA_BLENDER|GALLIUM|VK_ICD|MESA|WAYLAND_DISPLAY|DISPLAY)=' | grep -vE 'TOKEN=' | sort || true"),
                15_000L);
        JSONObject graphicsEnv = parseEnvLines(envRes.output());
        boolean mesaGlOverrideUnset = !graphicsEnv.has("MESA_GL_VERSION_OVERRIDE")
                && !graphicsEnv.has("MESA_GLES_VERSION_OVERRIDE");
        require(mesaGlOverrideUnset, "mesa_gl_version_override_must_be_unset");

        // Run vulkaninfo --summary.
        stage = "driver_truth_vulkaninfo";
        W04GuestShell.CommandResult vkRes = guestShell.run(
                asDesktopUserWithGfx(false, "timeout 30 vulkaninfo --summary 2>&1"),
                35_000L);
        String vkRaw = sanitizeText(vkRes.output(), MAX_RAW_TEXT_CHARS);
        String vkApiVersion = extractFirstGroup(vkRaw, Pattern.compile("apiVersion\\s*=\\s*([0-9]+\\.[0-9]+\\.[0-9]+(?:\\.[0-9]+)?)"));
        String vkDeviceType = extractFirstGroup(vkRaw, Pattern.compile("deviceType\\s*=\\s*([^\\s\\n]+)"));
        String vkDeviceName = extractFirstGroup(vkRaw, Pattern.compile("deviceName\\s*=\\s*([^\\n]+)"));
        boolean vkNonCpu = vkRes.completed()
                && vkRes.exitCode() == 0
                && !vkDeviceName.isEmpty()
                && !UmlGpuCapabilityEvaluator.isSoftwareRendererToken(vkDeviceType)
                && !UmlGpuCapabilityEvaluator.isSoftwareRendererToken(vkDeviceName);

        W04GuestShell.CommandResult vkCapRes = guestShell.run(
                asDesktopUserWithGfx(false,
                        "timeout 30 vulkaninfo 2>&1 | grep -E 'multiViewport|VK_KHR_dynamic_rendering' | head -n 16 || true"),
                35_000L);
        String vkCapRaw = sanitizeText(vkCapRes.output(), 2048);
        boolean vkMultiViewport = Pattern.compile("\\bmultiViewport\\s*=\\s*(true|1)\\b", Pattern.CASE_INSENSITIVE)
                .matcher(vkCapRaw).find();
        boolean vkDynamicRendering = vkCapRaw.contains("VK_KHR_dynamic_rendering");

        JSONObject vulkanInfoObj = new JSONObject()
                .put("completed", vkRes.completed())
                .put("exit_code", vkRes.exitCode())
                .put("api_version", vkApiVersion)
                .put("device_type", vkDeviceType)
                .put("device_name", vkDeviceName)
                .put("non_cpu_confirmed", vkNonCpu)
                .put("multi_viewport", vkMultiViewport)
                .put("dynamic_rendering", vkDynamicRendering)
                .put("raw_output", vkRaw);

        // Run eglinfo -B with GALLIUM_DRIVER=zink and MESA_GL_VERSION_OVERRIDE explicitly unset.
        stage = "driver_truth_eglinfo";
        W04GuestShell.CommandResult eglRes = guestShell.run(
                asDesktopUserWithGfx(false,
                        "env -u MESA_GL_VERSION_OVERRIDE -u MESA_GLES_VERSION_OVERRIDE GALLIUM_DRIVER=zink "
                                + "timeout 30 eglinfo -B -p wayland 2>&1"),
                35_000L);
        String eglRaw = sanitizeText(eglRes.output(), MAX_RAW_TEXT_CHARS);
        String eglRenderer = extractFirstGroup(eglRaw, Pattern.compile("OpenGL(?:\\s+ES)?\\s+(?:core\\s+profile\\s+)?renderer(?:\\s+string)?:\\s*([^\\n]+)"));
        String eglGlVersion = extractFirstGroup(eglRaw, Pattern.compile("OpenGL\\s+(?:core\\s+profile\\s+)?version(?:\\s+string)?:\\s*([^\\n]+)"));
        String eglGlesVersion = extractFirstGroup(eglRaw, Pattern.compile("OpenGL\\s+ES\\s+(?:profile\\s+)?version(?:\\s+string)?:\\s*([^\\n]+)"));

        JSONObject eglInfoObj = new JSONObject()
                .put("completed", eglRes.completed())
                .put("exit_code", eglRes.exitCode())
                .put("mesa_gl_version_override_unset", true)
                .put("gl_renderer", eglRenderer)
                .put("gl_version", eglGlVersion)
                .put("gles_version", eglGlesVersion)
                .put("raw_output", eglRaw);

        // Preserve the report schema for older validators. There is no GLX
        // display in this Wayland session, so never attempt a GLX connection.
        JSONObject glxInfoObj = new JSONObject()
                .put("completed", false)
                .put("xwayland_display_available", false)
                .put("skipped", "wayland_only");

        return new JSONObject()
                .put("gpu_daemon_pid", session.getGpuDaemonPid())
                .put("gpu_host_state", session.umlGpuHostState().name())
                .put("gpu_runtime_verdict", serializeVerdict(session.umlGpuRuntimeVerdict()))
                .put("hud_text", sanitizeText(hudText, 512))
                .put("hud_hw_screenshot_saved", hudHwShotSaved)
                .put("hud_hw_screenshot_file", SHOT_HUD_HW)
                .put("display_status", sanitizeDisplayStatus(readyStatus))
                .put("profilectl_status", profilectlJson != null ? sanitizeDisplayStatus(profilectlJson) : JSONObject.NULL)
                .put("gpu_probe_json", gpuProbeJson != null ? gpuProbeJson : sanitizeText(probeJsonRes.output(), 2048))
                .put("graphics_env", graphicsEnv)
                .put("mesa_gl_version_override_unset", mesaGlOverrideUnset)
                .put("installed_packages", installedPackages)
                .put("vulkaninfo", vulkanInfoObj)
                .put("eglinfo", eglInfoObj)
                .put("glxinfo", glxInfoObj);
    }

    private JSONObject ensureGraphicsBenchPackages() throws Exception {
        // Determine which glmark2 Wayland packages exist in Debian 13 APT before installing.
        W04GuestShell.CommandResult checkApt = guestShell.run(
                "DEBIAN_FRONTEND=noninteractive apt-get update -qq >/dev/null 2>&1; "
                        + "PKGS='vulkan-tools mesa-utils mesa-utils-bin libwayland-client0'; "
                        + "for p in glmark2-es2-wayland glmark2-wayland; do "
                        + "  if apt-cache show \"$p\" >/dev/null 2>&1; then PKGS=\"$PKGS $p\"; fi; "
                        + "done; "
                        + "MISSING=''; "
                        + "for p in $PKGS; do "
                        + "  if ! dpkg-query -W -f='${Status}\\n' \"$p\" 2>/dev/null | grep -q 'install ok installed'; then "
                        + "    MISSING=\"$MISSING $p\"; "
                        + "  fi; "
                        + "done; "
                        + "if [ -n \"$MISSING\" ]; then "
                        + "  DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends $MISSING >/dev/null 2>&1; "
                        + "fi; "
                        + "dpkg-query -W -f='${Package}=${Version}\\n' $PKGS 2>/dev/null || true",
                300_000L);
        return parseKeyValueLines(checkApt.output());
    }

    // ------------------------------------------------------------------ 4. Phase 2: paired_bench

    private void runHostPresent(JSONObject results) throws Exception {
        stage = "host_present";
        waitForDesktopReadyState();
        long pid = session.getGpuDaemonPid();
        require(pid > 0 && pid <= Integer.MAX_VALUE, "qa_present_no_daemon");
        require(session.displayChannel() instanceof UmlDisplaySession, "qa_present_no_display");
        UmlDisplaySession display = (UmlDisplaySession) session.displayChannel();
        require(display.isShmActive() && !display.wasShmFallbackTriggered(), "qa_present_requires_shm");
        HostCompositorBridge compositorBridge = session.hostCompositorBridge();
        require(compositorBridge != null && compositorBridge.isSocketListening(),
                "qa_present_compositor_socket_missing");

        W04GuestShell.CommandResult find = guestShell.run(
                "if command -v vkcube-wayland >/dev/null; then echo CUBE_WL; "
                        + "elif command -v vkcube >/dev/null; then echo CUBE_GENERIC; else false; fi",
                5000);
        require(find.completed() && find.exitCode() == 0, "qa_present_missing_cube");
        String cube = find.output().contains("CUBE_WL") ? "vkcube-wayland" : "vkcube --wsi wayland";
        JSONArray samples = new JSONArray();
        results.put("host_present", samples);

        for (String mode : List.of("readback", "direct", "direct", "readback", "disconnect")) {
            boolean direct = !"readback".equals(mode);
            int stopAfter = "disconnect".equals(mode) ? 20 : 0;
            require(session.getGpuDaemonPid() == pid && activities.desktop != null && !activities.desktopPaused,
                    "qa_present_generation_changed");
            DesktopActivity owner = activities.desktop;
            DoubleBufferedRenderer renderer =
                    owner.surfaceControllerForQa().view().getController().getRenderer();
            int beforeFrames = renderer.getRenderedFrameCount();
            W04HostPresent overlay = direct ? onUi(() -> new W04HostPresent(owner, compositorBridge)) : null;
            try {
                if (overlay != null) {
                    await(overlay::ready, UI_TIMEOUT_MS, "qa_present_surface");
                    overlay.start(stopAfter);
                }
                String command = "ORCHESTELLA_VK_HOST_COMPOSITE=" + (direct ? "1" : "0")
                        + " VK_ICD_FILENAMES=/etc/orchestella/vulkan/orchestella_icd.json timeout 45 "
                        + cube + " --c 120 --width 800 --height 600 2>&1";
                ProcSample before = sampleHostProcs(pid);
                long started = SystemClock.elapsedRealtime();
                W04GuestShell.CommandResult run = guestShell.run(asDesktopUserWithGfx(false, command), 55_000L);
                long elapsed = SystemClock.elapsedRealtime() - started;
                JSONObject sample = new JSONObject()
                        .put("mode", mode)
                        .put("elapsed_ms", elapsed)
                        .put("host_metrics", diffHostProcs(before, sampleHostProcs(pid)));
                samples.put(sample);
                require(run.completed() && run.exitCode() == 0, "qa_present_cube_failed");
                int ack = overlay == null ? 0 : overlay.frames();
                int desktopFrames = renderer.getRenderedFrameCount() - beforeFrames;
                HostCompositorBridge.Stats compStats = compositorBridge.getStats();
                sample.put("egl_acks", ack)
                        .put("desktop_frames", desktopFrames)
                        .put("composite_frames_total", compStats.compositeFrames())
                        .put("ahb_cache_hits", compStats.ahbCacheHits())
                        .put("ahb_errors", compStats.ahbErrors())
                        .put("transport", display.activeTransportLabel());
                require(display.isShmActive() && !display.wasShmFallbackTriggered(),
                        "qa_present_shm_lost");
                if (direct) {
                    int expectedMin = stopAfter > 0 ? stopAfter : 60;
                    require(ack >= expectedMin, "qa_present_insufficient_composite_frames");
                }
                require(session.getGpuDaemonPid() == pid && activities.desktop == owner && !activities.desktopPaused,
                        "qa_present_generation_changed");
            } finally {
                if (overlay != null) {
                    onUi(overlay::remove);
                }
            }
        }
    }

    /** Only these packaged scripts need refreshing on a pre-existing W04 image. No apt or network. */
    private int syncDesktopBlendScripts() throws Exception {
        GuestFeatureBundleExtractor.Bundle bundle;
        try (InputStream in = openPackagedGuestInit()) {
            bundle = GuestFeatureBundleExtractor.extract(in);
        }
        String root = "/usr/local/lib/orchestella/";
        int updated = 0;
        for (var file : bundle.files()) {
            if (!Set.of("profilectl.py", "display-relay.py", "feature-session.py").contains(file.fileName())) continue;
            String destination = root + file.fileName();
            var existing = guestShell.run("test ! -L " + destination + " && test -f " + destination
                    + " && sha256sum " + destination + " | cut -d' ' -f1", 5000L);
            require(existing.completed() && existing.exitCode() == 0, "desktop_blend_requires_installed");
            if (file.sha256().equals(existing.output().trim())) continue;
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (var gzip = new java.util.zip.GZIPOutputStream(bytes)) { gzip.write(file.content()); }
            String temp = root + ".desktop-" + runToken;
            byte[] packed = bytes.toByteArray();
            try {
                stageGuestBinaryFile(temp + ".gz", packed, "0600", W04ProcSampler.sha256Hex(packed), temp + ".b64");
                var install = guestShell.run("(umask 077; gzip -dc " + temp + ".gz > " + temp
                        + " && test \"$(sha256sum " + temp + " | cut -d' ' -f1)\" = " + file.sha256()
                        + " && chmod 0755 " + temp + " && mv -f " + temp + " " + destination + ")", 10000L);
                require(install.completed() && install.exitCode() == 0, "desktop_blend_script_digest");
                updated++;
            } finally {
                guestShell.run("rm -f " + temp + " " + temp + ".gz " + temp + ".gz.next " + temp + ".b64", 5000L);
            }
        }
        return updated;
    }

    private JSONObject runDesktopBlend() throws Exception {
        stage = "desktop_blend_preflight";
        JSONObject status = waitForDesktopReadyState();
        requireWaylandOnly();
        require("pixman".equals(status.optString("compositor_renderer")), "desktop_blend_base");
        require(session.displayChannel() instanceof UmlDisplaySession, "desktop_blend_display");
        UmlDisplaySession display = (UmlDisplaySession) session.displayChannel();
        require(display.isShmActive() && session.getGpuDaemonPid() > 0, "desktop_blend_requires_gpu_shm");
        var check = guestShell.run(W04GuestShell.asDesktopUser(
                "test ! -d /dev/dri && test -S \"$XDG_RUNTIME_DIR/orchestella/desktop-blend.sock\""
                + " && command -v foot >/dev/null && command -v timeout >/dev/null || exit 1; "
                + "python3 -IB -c 'import json, os, pathlib as p; "
                + "d=json.loads((p.Path(os.environ[\"XDG_RUNTIME_DIR\"])/\"orchestella/desktop-clients.json\").read_text()); "
                + "a=(p.Path(\"/proc\")/str(int(d[\"waybar\"]))/\"cmdline\").read_bytes().split(b\"\\0\"); "
                + "v=d.get(\"panel\",\"classic\"); print(v if v in (\"night\",\"day\") and "
                + "any(x.endswith((\"/\"+v+\".json\").encode()) for x in a) else \"classic\")' 2>/dev/null || true"), 5000L);
        require(check.completed() && check.exitCode() == 0, "desktop_blend_no_drm_socket");
        String panel = check.output().trim();
        if (!Set.of("night", "day", "classic").contains(panel)) panel = "unknown";
        require(!display.layerBlendActive(), "desktop_blend_unexpected_default");
        require(display.requestLayerBlend(true), "desktop_blend_opt_in");
        DesktopLayerBlend blend = display.desktopBlend();
        require(blend != null, "desktop_blend_worker_missing");
        await(() -> "ready".equals(blend.stage()) || !blend.live(), 8000, "desktop_blend_handshake");
        require(blend.live(), "desktop_blend_" + blend.stage());
        // An ordinary wl_shm client with real translucent content. No AHB, cube,
        // synthetic layer metadata, screenshots or application Vulkan required.
        String terminal = "timeout 12 foot --app-id=orchestella-blend --override=colors.alpha=0.72 "
                + "--window-size-chars=22x6 /bin/sh -c 'i=0; while [ \"$i\" -lt 14 ]; do "
                + "printf \"\\033[2J\\033[HWayland %s\\n\" \"$i\"; i=$((i+1)); sleep .15; done' >/dev/null 2>&1";
        stage = "desktop_blend_foot";
        var before = blend.stats();
        JSONObject accelerated = measureDesktopTerminal(terminal);
        var after = blend.stats();
        require(blend.live() && display.desktopBlend() == blend, "desktop_blend_lost_" + blend.stage());
        require(before.generation() == after.generation(), "desktop_blend_generation_changed");
        long applied = after.applied() - before.applied();
        long area = after.pixels() - before.pixels();
        require(applied > 0 && area > 0 && display.desktopVulkanBlends() > 0, "desktop_blend_no_ack");
        accelerated.put("applied_blends", applied).put("processed_pixels", area)
                .put("staging_bytes", DesktopLayerBlend.STAGING_BYTES)
                .put("acked_payload_bytes", after.payloadBytes() - before.payloadBytes())
                .put("acked_compute_ns", after.computeNs() - before.computeNs())
                .put("acked_first_byte_to_ack_ns", after.exchangeNs() - before.exchangeNs());
        stage = "desktop_blend_fallback";
        require(display.requestLayerBlend(false), "desktop_blend_opt_out");
        long stoppedAt = blend.applied();
        JSONObject fallback = measureDesktopTerminal(terminal);
        require(display.isShmActive() && display.desktopBlend() == null && !display.layerBlendActive()
                && display.desktopVulkanBlends() == 0
                && blend.applied() == stoppedAt
                && session.getGpuDaemonPid() > 0, "desktop_blend_fallback");
        requireWaylandOnly();
        return new JSONObject().put("base_renderer", "pixman").put("host_blend", "vulkan_compute")
                .put("waybar_panel", panel)
                .put("client", "foot").put("drm", false).put("applied_blends", applied)
                .put("processed_pixels", area).put("desktop_frames", accelerated.getInt("desktop_frames"))
                .put("fallback_frames", fallback.getInt("desktop_frames"))
                .put("vulkan", accelerated).put("pixman", fallback)
                .put("fallback_gpu_blends", display.desktopVulkanBlends());
    }

    /** Same workload, display and process sampler for both arms. End samples are not peak memory. */
    private JSONObject measureDesktopTerminal(String terminal) throws Exception {
        var renderer = activities.desktop.surfaceControllerForQa().view().getController().getRenderer();
        var cpu = W04ProcSampler.sampleCpu();
        int frames = renderer.getRenderedFrameCount();
        var run = guestShell.run(W04GuestShell.asDesktopUser(terminal), 16000L);
        require(run.completed() && run.exitCode() == 0, stage + "_terminal");
        await(() -> renderer.getRenderedFrameCount() > frames, 3000L, stage + "_no_frame");
        int delta = renderer.getRenderedFrameCount() - frames;
        var usage = W04ProcSampler.diffCpu(cpu, W04ProcSampler.sampleCpu());
        var end = W04ProcSampler.sampleMemory();
        return new JSONObject().put("desktop_frames", delta).put("elapsed_ms", usage.wallMs())
                .put("app_cpu_pct", usage.appCpuPct()).put("uml_cpu_pct", usage.umlCpuPct())
                .put("uml_cpu_processes", usage.umlProcCount()).put("app_end_pss_mb", end.appPssMb())
                .put("uml_end_rss_mb", end.umlRssMb()).put("uml_end_processes", end.umlProcCount());
    }

    /** Guest-owned LAYERS stream, two Wayland swapchains and sampled output. No screenshot files. */
    private JSONObject runHostCompositeScene() throws Exception {
        stage = "scene_preflight";
        long daemon = session.getGpuDaemonPid();
        HostCompositorBridge bridge = session.hostCompositorBridge();
        require(daemon > 0 && bridge != null && bridge.isSocketListening(), "scene_gpu_unavailable");
        require(session.displayChannel() instanceof UmlDisplaySession, "scene_display_missing");
        UmlDisplaySession display = (UmlDisplaySession) session.displayChannel();
        require(display.isShmActive() && !display.wasShmFallbackTriggered(), "scene_requires_shm");
        DesktopActivity owner = activities.desktop;
        WaylandSurfaceView view = owner.surfaceControllerForQa().view();
        ViewportAspectCalculator.ViewportMapping mapping = onUi(() ->
                view.getController().getRenderer().presentedViewport(view.getWidth(), view.getHeight()));
        require(mapping != null, "scene_viewport");
        String digest = arguments.getString("scene_sha256", "");
        Path client = target.getCacheDir().toPath().resolve("gfx-wayland-scene");
        require(digest.matches("[0-9a-f]{64}") && Files.isRegularFile(client)
                && !Files.isSymbolicLink(client) && Files.size(client) <= 131072, "scene_client");
        byte[] binary = Files.readAllBytes(client);
        require(W04ProcSampler.sha256Hex(binary).equals(digest), "scene_client_digest");
        W04GuestShell.CommandResult relay = guestShell.run(
                "grep -q 'ORCHESTELLA/LAYERS 1' /usr/local/lib/orchestella/display-relay.py", 5000);
        require(relay.completed() && relay.exitCode() == 0, "scene_relay_outdated");
        String program = "/run/orchestella/w04-scene-" + runToken;
        String output = "$XDG_RUNTIME_DIR/orchestella/w04-scene-" + runToken + ".log";
        HostCompositorBridge.Stats before = bridge.getStats();
        stage = "scene_stage";
        stageGuestBinaryFile(program, binary, "0755", digest);
        try {
            stage = "scene_launch";
            W04SceneSamples samples = new W04SceneSamples(view, mapping);
            String launch = "umask 077; export ORCHESTELLA_VK_HOST_COMPOSITE=1 "
                    + "VK_ICD_FILENAMES=/etc/orchestella/vulkan/orchestella_icd.json; "
                    + "setsid -f timeout 40 " + program + " " + mapping.contentWidth() + " "
                    + mapping.contentHeight() + " </dev/null >" + output + " 2>&1; "
                    + "i=0; while [ $i -lt 100 ]; do grep -q '^GFX_READY' " + output + " && exit 0; "
                    + "grep -q '^GFX_FAIL' " + output + " && break; i=$((i+1)); sleep .1; done; "
                    + "tail -c 256 " + output + "; exit 1";
            W04GuestShell.CommandResult started = guestShell.run(asDesktopUserWithGfx(false, launch), 20_000);
            require(started.completed() && started.exitCode() == 0,
                    "scene_start_" + sceneFailureCode(started.output()));
            stage = "scene_layers";
            // Initial session attachment predates our optional guest producer.
            // Reopen only the metadata connection after the socket is listening.
            display.reconnectSceneLayers();
            int matched = samples.observe(bridge);
            W04GuestShell.CommandResult result = guestShell.run(W04GuestShell.asDesktopUser(
                    "i=0; while [ $i -lt 50 ]; do grep -q '^GFX_WAYLAND_OK' " + output + " && break; "
                            + "grep -q '^GFX_FAIL' " + output + " && break; i=$((i+1)); sleep .1; done; "
                            + "tail -c 256 " + output), 10_000);
            Matcher ok = Pattern.compile("GFX_WAYLAND_OK ([0-9]+)").matcher(result.output());
            require(result.completed() && ok.find(), "scene_guest_" + sceneFailureCode(result.output()));
            HostCompositorBridge.Stats after = bridge.getStats();
            require(matched == 5, "scene_pixels_matched_" + matched);
            require(session.getGpuDaemonPid() == daemon && activities.desktop == owner
                    && !activities.desktopPaused && display.isShmActive() && !display.wasShmFallbackTriggered(),
                    "scene_generation_changed");
            require(after.activeLayers() == 0 && after.ahbErrors() == before.ahbErrors()
                    && after.ahbCacheHits() > before.ahbCacheHits()
                    && after.compositeFrames() > before.compositeFrames(), "scene_ahb_stats");
            return new JSONObject().put("wayland_surfaces", 2).put("swapchains", 2)
                    .put("scene_source", "guest_probe").put("matched_stages", matched)
                    .put("guest_queue_presents", Integer.parseInt(ok.group(1)))
                    .put("composite_frames", after.compositeFrames() - before.compositeFrames())
                    .put("ahb_cache_hits", after.ahbCacheHits() - before.ahbCacheHits())
                    .put("ahb_errors", after.ahbErrors() - before.ahbErrors());
        } finally {
            bridge.clearSceneLayers();
            guestShell.run("rm -f " + program + " && " + W04GuestShell.asDesktopUser("rm -f " + output), 5000);
        }
    }

    private static String sceneFailureCode(String text) {
        Matcher error = Pattern.compile("GFX_FAIL_([a-zA-Z0-9_]+)").matcher(text);
        return error.find() ? error.group(1) : "timeout";
    }

    private void stageWindowArtifact(String dir, String name) throws Exception {
        String digest = arguments.getString("window_" + name + "_sha256", "");
        Path cache = target.getCacheDir().toPath().resolve("gfx-window-" + name + ".gz");
        require(digest.matches("[0-9a-f]{64}") && Files.isRegularFile(cache)
                && !Files.isSymbolicLink(cache) && Files.size(cache) <= 131072, "window_" + name);
        byte[] bytes = Files.readAllBytes(cache);
        require(W04ProcSampler.sha256Hex(bytes).equals(digest), "window_digest_" + name);
        stageGuestBinaryFile(dir + "/" + name + ".gz", bytes, "0644", digest,
                dir + "/stage.b64");
    }

    /** Test the actual launcher provided at boot, without writing to the user's home. */
    private JSONObject runWaylandApp() throws Exception {
        stage = "app_preflight";
        long daemon = session.getGpuDaemonPid();
        HostCompositorBridge bridge = session.hostCompositorBridge();
        require(daemon > 0 && bridge != null && bridge.isSocketListening(), "app_gpu");
        require(session.displayChannel() instanceof UmlDisplaySession, "app_display");
        UmlDisplaySession display = (UmlDisplaySession) session.displayChannel();
        require(display.isShmActive() && !display.wasShmFallbackTriggered(), "app_requires_shm");
        DesktopActivity owner = activities.desktop;
        WaylandSurfaceView view = owner.surfaceControllerForQa().view();
        ViewportAspectCalculator.ViewportMapping mapping = onUi(() ->
                view.getController().getRenderer().presentedViewport(view.getWidth(), view.getHeight()));
        require(mapping != null, "app_viewport");
        String exe = "/run/orchestella/bin/wl-vk";
        String socket = "$XDG_RUNTIME_DIR/orchestella/orchestella-layers.sock";
        String stop = "$XDG_RUNTIME_DIR/orchestella/wl-vk-stop.sock";
        String hash = arguments.getString("window_app_sha256", "");
        require(hash.matches("[0-9a-f]{64}"), "app_digest");
        W04GuestShell.CommandResult prepared = guestShell.run(
                "grep -q 'ORCHESTELLA/LAYERS 1' /usr/local/lib/orchestella/display-relay.py "
                        + "&& command -v wlr-randr && command -v python3 && command -v timeout "
                        + "&& (command -v vkcube-wayland || command -v vkcube)", 5000);
        require(prepared.completed() && prepared.exitCode() == 0, "app_dependencies");
        boolean launched = false;
        try {
            stage = "app_boot_launcher";
            W04GuestShell.CommandResult boot = guestShell.run(W04GuestShell.asDesktopUser(
                    "test -x " + exe + " && test ! -L " + exe
                            + " && test \"$(sha256sum " + exe + " | cut -d' ' -f1)\" = " + hash), 5000);
            require(boot.completed() && boot.exitCode() == 0, "app_boot_mismatch");
            requireWaylandOnly();
            HostCompositorBridge.Stats before = bridge.getStats();
            require(before.activeLayers() == 0 && display.setWindowComposition(false), "app_existing_scene");
            stage = "app_start";
            // Wait for the first stable output after Android switches to the
            // physical viewport. Retry only the read-only probe, never a client.
            W04GuestShell.CommandResult ready = guestShell.run(asDesktopUserWithGfx(false,
                    "umask 077; unset DISPLAY WAYLAND_SOCKET; export LC_ALL=C.UTF-8; "
                            + "test ! -e " + socket + " || exit 31; test ! -e " + stop + " || exit 32; "
                            + "test -r /run/orchestella/gpu.token || exit 33; "
                            + "test -S \"$XDG_RUNTIME_DIR/$WAYLAND_DISPLAY\" || exit 34; "
                            + "i=0; while [ $i -lt 5 ]; do " + exe + " --check && exit 0; "
                            + "i=$((i+1)); sleep .5; done; "
                            + "test \"${ORCHESTELLA_GPU_HARDWARE_ACCELERATED:-}\" != 0 || exit 35; "
                            + "wlr-randr >/dev/null 2>&1 || exit 36; exit 37"), 20_000);
            require(ready.completed() && ready.exitCode() == 0, switch (ready.exitCode()) {
                case 31 -> "app_layers_in_use";
                case 32 -> "app_stop_in_use";
                case 33 -> "app_gpu_credential";
                case 34 -> "app_wayland_socket";
                case 35 -> "app_renderer_fallback";
                case 36 -> "app_output_unavailable";
                case 37 -> "app_output_ineligible";
                default -> "app_preflight_timeout";
            });
            W04GuestShell.CommandResult started = guestShell.run(asDesktopUserWithGfx(false,
                    "umask 077; unset DISPLAY WAYLAND_SOCKET; export LC_ALL=C.UTF-8; "
                            + "setsid -f timeout -k 3 75 " + exe + " </dev/null >/dev/null 2>&1 || exit 38; "
                            + "i=0; while [ $i -lt 100 ]; do test -S " + socket + " && exit 0; "
                            + "i=$((i+1)); sleep .1; done; test ! -S " + stop + " || exit 39; exit 40"), 16_000);
            launched = started.completed() && (started.exitCode() == 0 || started.exitCode() == 39);
            require(started.completed() && started.exitCode() == 0, switch (started.exitCode()) {
                case 38 -> "app_spawn";
                case 39 -> "app_shm_only";
                case 40 -> "app_no_layers";
                default -> "app_launch_timeout";
            });
            stage = "app_attach";
            require(display.setWindowComposition(true), "app_connect");
            int changes = new W04WindowSamples(view, mapping).observe(bridge, before.compositeFrames());
            require(changes >= 2 && bridge.getStats().activeLayers() == 1, "app_motion");
            requireWaylandOnly();
            stage = "app_detach";
            require(display.setWindowComposition(false), "app_disconnect");
            await(() -> bridge.getStats().activeLayers() == 0, 4000, "app_stale_layer");
            long received = display.totalReceivedFrames();
            long paused = bridge.getStats().compositeFrames();
            await(() -> display.totalReceivedFrames() >= received + 3, 6000, "app_desktop_stalled");
            require(bridge.getStats().compositeFrames() == paused, "app_not_paused");
            stage = "app_reattach";
            require(display.setWindowComposition(true), "app_reconnect");
            int resumed = new W04WindowSamples(view, mapping).observe(bridge, paused);
            require(resumed >= 2 && bridge.getStats().activeLayers() == 1, "app_reconnect_motion");
            stage = "app_exit";
            W04GuestShell.CommandResult exited = guestShell.run(W04GuestShell.asDesktopUser(
                    exe + " --stop || exit 1; i=0; while [ $i -lt 50 ]; do test ! -e " + socket
                            + " && test ! -e " + stop + " && exit 0; i=$((i+1)); sleep .1; done; exit 1"), 10_000);
            require(exited.completed() && exited.exitCode() == 0, "app_stop");
            launched = false;
            boolean released = until(() -> !display.hasSceneStream() && bridge.getStats().activeLayers() == 0, 4000);
            require(released, display.hasSceneStream() ? "app_exit_stream" : "app_exit_layers");
            HostCompositorBridge.Stats finished = bridge.getStats();
            require(finished.ahbErrors() == before.ahbErrors() && finished.ahbCacheHits() > before.ahbCacheHits()
                    && session.getGpuDaemonPid() == daemon && activities.desktop == owner && !activities.desktopPaused
                    && session.hostCompositorBridge() == bridge && display.isShmActive()
                    && !display.wasShmFallbackTriggered(), "app_generation");
            requireWaylandOnly();
            return new JSONObject().put("boot_launcher_verified", true).put("wayland_only_checked", true)
                    .put("scene_stream_closed", !display.hasSceneStream())
                    .put("pixel_changes", changes)
                    .put("resumed_pixel_changes", resumed).put("final_layers", finished.activeLayers())
                    .put("composite_frames", finished.compositeFrames() - before.compositeFrames())
                    .put("ahb_errors", finished.ahbErrors() - before.ahbErrors());
        } finally {
            if (launched) guestShell.run(W04GuestShell.asDesktopUser(exe + " --stop"), 5000);
        }
    }

    /** One unmodified application. labwc supplies the fullscreen configure and focus changes.
     * Only this launch sees the temporary driver. The installed guest ICD is left untouched. */
    private JSONObject runHostCompositeWindow(boolean recover) throws Exception {
        stage = "window_preflight";
        long daemon = session.getGpuDaemonPid();
        HostCompositorBridge bridge = session.hostCompositorBridge();
        require(daemon > 0 && bridge != null && bridge.isSocketListening(), "window_gpu");
        require(session.displayChannel() instanceof UmlDisplaySession, "window_display");
        UmlDisplaySession display = (UmlDisplaySession) session.displayChannel();
        require(display.isShmActive() && !display.wasShmFallbackTriggered(), "window_requires_shm");
        DesktopActivity owner = activities.desktop;
        WaylandSurfaceView view = owner.surfaceControllerForQa().view();
        DoubleBufferedRenderer renderer = view.getController().getRenderer();
        ViewportAspectCalculator.ViewportMapping mapping = onUi(() ->
                renderer.presentedViewport(view.getWidth(), view.getHeight()));
        require(mapping != null, "window_viewport");
        int w = mapping.contentWidth(), h = mapping.contentHeight();
        String dir = "/run/orchestella/w04-window-" + runToken;
        String output = "$XDG_RUNTIME_DIR/orchestella/w04-window-" + runToken + ".log";
        String ack = "$XDG_RUNTIME_DIR/orchestella/w04-window-" + runToken + ".ack";
        W04GuestShell.CommandResult check = guestShell.run(
                "grep -q 'ORCHESTELLA/LAYERS 1' /usr/local/lib/orchestella/display-relay.py "
                        + "&& command -v foot && command -v gzip && command -v python3 "
                        + "&& (command -v vkcube-wayland || command -v vkcube) "
                        + "&& mkdir -m 0755 " + dir, 5000);
        require(check.completed() && check.exitCode() == 0, "window_dependencies");
        String cube = check.output().contains("vkcube-wayland") ? "vkcube-wayland" : "vkcube --wsi wayland";
        try {
            stage = "window_stage";
            stageWindowArtifact(dir, "icd");
            stageWindowArtifact(dir, "launcher");
            String json = "{\"file_format_version\":\"1.0.0\",\"ICD\":{\"library_path\":\""
                    + dir + "/icd.so\",\"api_version\":\"1.3.0\"}}";
            W04GuestShell.CommandResult unpack = guestShell.run(
                    "(cd " + dir + " && umask 022 && ulimit -f 512 && gzip -dc icd.gz > icd.so "
                            + "&& gzip -dc launcher.gz > window.py && printf '%s' '" + json + "' > icd.json)",
                    10_000);
            require(unpack.completed() && unpack.exitCode() == 0, "window_unpack");
            stage = "window_launch";
            requireWaylandOnly();
            HostCompositorBridge.Stats before = bridge.getStats();
            require(before.activeLayers() == 0, "window_existing_layers");
            String launch = "umask 077; unset DISPLAY WAYLAND_SOCKET; export VK_ICD_FILENAMES=" + dir + "/icd.json "
                    + "VK_DRIVER_FILES=" + dir + "/icd.json; "
                    + "setsid -f timeout -k 3 90 python3 -IB " + dir + "/window.py "
                    + (recover ? "--recover " : "") + "--exercise "
                    + "w04-window-" + runToken + ".ack "
                    + w + " " + h + " " + cube + " --width " + w + " --height " + h
                    + " </dev/null >" + output + " 2>&1; "
                    + "i=0; while [ $i -lt 100 ]; do grep -q '^GFX_READY' " + output + " && exit 0; "
                    + "grep -q '^GFX_FAIL' " + output + " && break; i=$((i+1)); sleep .1; done; "
                    + "tail -c 256 " + output + "; exit 1";
            W04GuestShell.CommandResult started = guestShell.run(W04GuestShell.asDesktopUser(
                    "unset DISPLAY; . /etc/profile.d/10-orchestella-graphics.sh; " + launch), 20_000);
            require(started.completed() && started.exitCode() == 0,
                    "window_start_" + sceneFailureCode(started.output()));
            stage = "window_map";
            display.reconnectSceneLayers();
            int changes = new W04WindowSamples(view, mapping).observe(bridge, before.compositeFrames());
            requireWaylandOnly();
            stage = "window_revoke";
            W04GuestShell.CommandResult live = guestShell.run(W04GuestShell.asDesktopUser(
                    "i=0; while [ $i -lt 150 ]; do grep -Eq '^GFX_(SHM_LIVE|FAIL)' " + output
                            + " && break; i=$((i+1)); sleep .1; done; tail -c 512 " + output), 20_000);
            Matcher active = Pattern.compile("GFX_ACTIVE (\\d+) (\\d+) (\\d+)").matcher(live.output());
            Matcher resumed = Pattern.compile("GFX_REVOKED\\s+GFX_SHM_LIVE (\\d+)").matcher(live.output());
            require(live.completed() && active.find(), "window_map_" + sceneFailureCode(live.output()));
            require(Integer.parseInt(active.group(1)) == w && Integer.parseInt(active.group(2)) == h
                    && Integer.parseInt(active.group(3)) > 0, "window_extent");
            require(resumed.find() && Integer.parseInt(resumed.group(1)) >= 3,
                    "window_revoke_" + sceneFailureCode(live.output()));
            stage = "window_live_fallback";
            // The guest keeps both clients alive until the host has actually seen SHM
            // advance without any AHB layer. A premature exit can never produce the ack.
            await(() -> bridge.getStats().activeLayers() == 0, 3000, "window_stale_layer");
            long received = display.totalReceivedFrames();
            int drawn = renderer.getRenderedFrameCount();
            long lastComposite = bridge.getStats().compositeFrames();
            await(() -> display.totalReceivedFrames() > received && renderer.getRenderedFrameCount() > drawn,
                    5000, "window_no_live_desktop");
            HostCompositorBridge.Stats after = bridge.getStats();
            long liveFrames = display.totalReceivedFrames() - received;
            require(after.activeLayers() == 0 && after.compositeFrames() == lastComposite,
                    "window_layer_reappeared");
            require(session.getGpuDaemonPid() == daemon && activities.desktop == owner
                    && session.hostCompositorBridge() == bridge && !activities.desktopPaused
                    && display.isShmActive() && !display.wasShmFallbackTriggered(), "window_generation");
            require(after.ahbErrors() == before.ahbErrors() && after.ahbCacheHits() > before.ahbCacheHits()
                    && after.compositeFrames() >= before.compositeFrames() + 4, "window_ahb");
            require(changes >= 2, "window_pixels");
            stage = "window_ack";
            W04GuestShell.CommandResult done = guestShell.run(W04GuestShell.asDesktopUser(
                    "umask 077; (set -C; : > " + ack + ") || exit 1; "
                            + "i=0; while [ $i -lt 90 ]; do grep -Eq '^GFX_("
                            + (recover ? "RESUMED" : "WINDOW_OK") + "|FAIL)' " + output
                            + " && break; i=$((i+1)); sleep .1; done; tail -c 512 " + output), 13_000);
            int restoredChanges = 0;
            long restoredFrames = 0;
            if (recover) {
                stage = "window_recovery";
                require(done.completed() && done.exitCode() == 0 && done.output().contains("GFX_RESUMED"),
                        "window_resume_" + sceneFailureCode(done.output()));
                restoredChanges = new W04WindowSamples(view, mapping).observe(bridge, lastComposite);
                HostCompositorBridge.Stats restored = bridge.getStats();
                restoredFrames = restored.compositeFrames() - lastComposite;
                require(restoredChanges >= 2 && restoredFrames >= 4 && restored.activeLayers() == 1
                        && restored.ahbCacheHits() > after.ahbCacheHits()
                        && restored.ahbErrors() == before.ahbErrors(), "window_no_fresh_ahb");
                stage = "window_exit";
                done = guestShell.run(W04GuestShell.asDesktopUser(
                        "rm -f " + ack + " || exit 1; i=0; while [ $i -lt 65 ]; do "
                                + "grep -Eq '^GFX_(WINDOW_OK|FAIL)' " + output
                                + " && break; i=$((i+1)); sleep .1; done; tail -c 512 " + output), 10_000);
            }
            Matcher ok = Pattern.compile("GFX_WINDOW_OK (\\d+)").matcher(done.output());
            require(done.completed() && done.exitCode() == 0 && ok.find()
                            && Integer.parseInt(ok.group(1)) > Integer.parseInt(resumed.group(1)),
                    "window_ack_" + sceneFailureCode(done.output()));
            await(() -> bridge.getStats().activeLayers() == 0, 3000, "window_exit_stale_layer");
            HostCompositorBridge.Stats finished = bridge.getStats();
            require(session.getGpuDaemonPid() == daemon && activities.desktop == owner
                    && session.hostCompositorBridge() == bridge && !activities.desktopPaused
                    && display.isShmActive() && !display.wasShmFallbackTriggered()
                    && finished.ahbErrors() == before.ahbErrors(), "window_exit_generation");
            requireWaylandOnly();
            return new JSONObject().put("scene_source", "labwc_xdg_fullscreen").put("client", cube)
                    .put("wayland_only_checked", true)
                    .put("width", w).put("height", h).put("pixel_changes", changes)
                    .put("initial_shm_commits", Integer.parseInt(active.group(3)))
                    .put("unfocused_shm_commits", Integer.parseInt(ok.group(1)))
                    .put("live_desktop_frames", liveFrames).put("live_fallback_confirmed", true)
                    .put("resumed_composite_frames", restoredFrames).put("resumed_pixel_changes", restoredChanges)
                    .put("final_layers", finished.activeLayers())
                    .put("composite_frames", finished.compositeFrames() - before.compositeFrames())
                    .put("ahb_cache_hits", finished.ahbCacheHits() - before.ahbCacheHits())
                    .put("ahb_errors", finished.ahbErrors() - before.ahbErrors());
        } finally {
            bridge.clearSceneLayers();
            guestShell.run("rm -f " + dir + "/stage.b64 " + dir + "/icd.gz.next " + dir + "/launcher.gz.next "
                    + dir + "/icd.gz " + dir + "/launcher.gz " + dir + "/icd.so "
                    + dir + "/window.py " + dir + "/icd.json; rmdir " + dir + "; "
                    + W04GuestShell.asDesktopUser("rm -f " + output + " " + ack), 5000);
        }
    }

    /**
     * Paired alternating AB/BA host-composite sign-off phase invoked by
     * {@code tools/device-validation/gfx_host_composite_ab.py} with {@code -e phase host_composite_ab}.
     */
    private void runHostCompositeAb(JSONObject results, JSONObject payload) throws Exception {
        stage = "host_composite_ab";
        waitForDesktopReadyState();
        long pid = session.getGpuDaemonPid();
        require(pid > 0 && pid <= Integer.MAX_VALUE, "ab_no_daemon");
        require(session.displayChannel() instanceof UmlDisplaySession, "ab_no_display");
        UmlDisplaySession display = (UmlDisplaySession) session.displayChannel();
        require(display.isShmActive() && !display.wasShmFallbackTriggered(), "ab_requires_shm");
        HostCompositorBridge compositorBridge = session.hostCompositorBridge();
        require(compositorBridge != null && compositorBridge.isSocketListening(),
                "ab_compositor_socket_missing");

        W04GuestShell.CommandResult find = guestShell.run(
                "if command -v vkcube-wayland >/dev/null; then echo CUBE_WL; "
                        + "elif command -v vkcube >/dev/null; then echo CUBE_GENERIC; else false; fi",
                5_000L);
        require(find.completed() && find.exitCode() == 0, "ab_missing_cube");
        String cube = find.output().contains("CUBE_WL") ? "vkcube-wayland" : "vkcube --wsi wayland";

        List<String> workloads = new ArrayList<>();
        for (String token : (abWorkloadsArg == null ? "vkcube" : abWorkloadsArg).split(",")) {
            String cleaned = token.trim().toLowerCase(Locale.ROOT);
            if (!cleaned.isEmpty() && !workloads.contains(cleaned)) {
                workloads.add(cleaned);
            }
        }
        if (workloads.isEmpty()) {
            workloads.add("vkcube");
        }

        if (abWarmupSeconds > 0) {
            long warmupEnd = SystemClock.elapsedRealtime() + (abWarmupSeconds * 1000L);
            while (SystemClock.elapsedRealtime() < warmupEnd) {
                long remainingSec = Math.max(5L, Math.min(30L, (warmupEnd - SystemClock.elapsedRealtime()) / 1000L));
                String warmCmd = "ORCHESTELLA_VK_HOST_COMPOSITE=1"
                        + " VK_ICD_FILENAMES=/etc/orchestella/vulkan/orchestella_icd.json timeout "
                        + remainingSec + " " + cube + " --c 120 --width 800 --height 600 >/dev/null 2>&1 || true";
                guestShell.run(asDesktopUserWithGfx(false, warmCmd), (remainingSec + 10L) * 1000L);
            }
            SystemClock.sleep(250L);
        }

        JSONArray runs = new JSONArray();
        for (String workload : workloads) {
            for (int round = 1; round <= abRounds; round++) {
                List<String> pairOrder = (round % 2 == 0)
                        ? List.of("CANDIDATE_HOST_COMPOSITE", "BASELINE_SHM_READBACK")
                        : List.of("BASELINE_SHM_READBACK", "CANDIDATE_HOST_COMPOSITE");
                for (String mode : pairOrder) {
                    boolean candidate = "CANDIDATE_HOST_COMPOSITE".equals(mode);
                    require(session.getGpuDaemonPid() == pid && activities.desktop != null
                            && !activities.desktopPaused, "ab_generation_changed");
                    DesktopActivity owner = activities.desktop;
                    DoubleBufferedRenderer renderer =
                            owner.surfaceControllerForQa().view().getController().getRenderer();
                    NativeGlesSurfacePresenter glesPresenter =
                            (renderer.getPresenter() instanceof NativeGlesSurfacePresenter p) ? p : null;
                    require(glesPresenter != null, "ab_requires_present_timestamps");

                    int targetFrames = 120;
                    boolean isTwoWindow = "two_window_vulkan_terminal".equals(workload);
                    boolean isDrag = "desktop_compositor_drag".equals(workload);

                    List<Long> compositePresentNs = new ArrayList<>(256);
                    List<Long> allPresentNs = new ArrayList<>(256);
                    List<Double> inputToDisplaySamplesMs = new ArrayList<>(256);
                    AtomicLong pendingInputSendNs = new AtomicLong(0L);
                    AtomicInteger dragEventsSent = new AtomicInteger(0);
                    AtomicBoolean dragStop = new AtomicBoolean(false);
                    AtomicBoolean firstFrameSeen = new AtomicBoolean(false);

                    LongConsumer onPresented = tsNs -> {
                        if (candidate) return;
                        synchronized (allPresentNs) {
                            allPresentNs.add(tsNs);
                            if (allPresentNs.size() >= 2) {
                                firstFrameSeen.set(true);
                            }
                        }
                        long sentNs = pendingInputSendNs.getAndSet(0L);
                        if (sentNs > 0L && tsNs >= sentNs) {
                            synchronized (inputToDisplaySamplesMs) {
                                inputToDisplaySamplesMs.add((tsNs - sentNs) / 1_000_000.0);
                            }
                        }
                    };
                    LongConsumer onCompositePresented = tsNs -> {
                        if (!candidate) return;
                        firstFrameSeen.set(true);
                        synchronized (compositePresentNs) {
                            compositePresentNs.add(tsNs);
                        }
                        long sentNs = pendingInputSendNs.getAndSet(0L);
                        if (sentNs > 0L && tsNs >= sentNs) {
                            synchronized (inputToDisplaySamplesMs) {
                                inputToDisplaySamplesMs.add((tsNs - sentNs) / 1_000_000.0);
                            }
                        }
                    };

                    String terminalLauncher = "";
                    if (isTwoWindow) {
                        guestShell.run("pkill -f 'w04-ab-term' 2>/dev/null || true; rm -f /tmp/w04-ab-term.sh /tmp/w04-ab-term.log", 5_000L);
                        terminalLauncher = "cat > /tmp/w04-ab-term.sh <<'W04EOF'\n"
                                + "#!/bin/sh\n"
                                + "i=0\n"
                                + "while [ \"$i\" -lt 300 ]; do printf 'W04_AB_TERM_%04d %s\\n' \"$i\" \"$(date +%s.%N)\"; i=$((i+1)); sleep 0.05; done\n"
                                + "W04EOF\n"
                                + "chmod +x /tmp/w04-ab-term.sh && "
                                + "if command -v foot >/dev/null 2>&1; then "
                                + "setsid -f foot --app-id=w04-ab-term /tmp/w04-ab-term.sh </dev/null >/tmp/w04-ab-term.log 2>&1; "
                                + "elif command -v weston-terminal >/dev/null 2>&1; then "
                                + "setsid -f weston-terminal --shell=/tmp/w04-ab-term.sh </dev/null >/tmp/w04-ab-term.log 2>&1; "
                                + "elif command -v xterm >/dev/null 2>&1; then "
                                + "setsid -f xterm -T w04-ab-term -e /tmp/w04-ab-term.sh </dev/null >/tmp/w04-ab-term.log 2>&1; "
                                + "else exit 127; fi";
                        W04GuestShell.CommandResult termStart =
                                guestShell.run(asDesktopUserWithGfx(false, terminalLauncher), 8_000L);
                        require(termStart.completed() && termStart.exitCode() == 0,
                                "ab_two_window_terminal_launch_failed");
                        W04GuestShell.CommandResult termAlive = guestShell.run(
                                "sh -c 'i=0; while [ \"$i\" -lt 20 ]; do "
                                        + "if pgrep -f \"w04-ab-term\" >/dev/null 2>&1 "
                                        + "|| ps -ef 2>/dev/null | grep -v grep | grep -q \"w04-ab-term\"; then exit 0; fi; "
                                        + "i=$((i+1)); sleep 0.1; done; exit 1'",
                                5_000L);
                        if (!termAlive.completed() || termAlive.exitCode() != 0) {
                            W04GuestShell.CommandResult termLog = guestShell.run(
                                    "cat /tmp/w04-ab-term.log 2>/dev/null || true", 3_000L);
                            Log.w(TAG, "ab_two_window_terminal_diag completed=" + termAlive.completed()
                                    + " rc=" + termAlive.exitCode()
                                    + " log=" + sanitizeText(termLog.output(), 512));
                        }
                        require(termAlive.completed() && termAlive.exitCode() == 0,
                                "ab_two_window_terminal_not_running");
                        SystemClock.sleep(400L);
                    }

                    int cubeW = isDrag ? 640 : 800;
                    int cubeH = isDrag ? 480 : 600;
                    String command = "ORCHESTELLA_VK_HOST_COMPOSITE=" + (candidate ? "1" : "0")
                            + " VK_ICD_FILENAMES=/etc/orchestella/vulkan/orchestella_icd.json timeout 45 "
                            + cube + " --c " + targetFrames + " --width " + cubeW + " --height " + cubeH + " 2>&1";

                    int desktopFramesBefore = renderer.getRenderedFrameCount();
                    HostCompositorBridge.Stats compBefore = compositorBridge.getStats();
                    glesPresenter.setPresentationTimestampListener(onPresented);
                    compositorBridge.setCompositePresentedListener(onCompositePresented);

                    Thread dragThread = null;
                    if (isDrag) {
                        DisplayMode currentMode = display.currentMode();
                        int frameW = Math.max(320, currentMode.width());
                        int frameH = Math.max(240, currentMode.height());
                        dragThread = new Thread(() -> {
                            // Wait until the active Vulkan window has rendered its first frame so
                            // input-to-display samples measure live window drag latency rather than
                            // vkcube process cold-start time.
                            long readyDeadline = SystemClock.elapsedRealtime() + 4_000L;
                            while (!dragStop.get() && !firstFrameSeen.get()
                                    && SystemClock.elapsedRealtime() < readyDeadline) {
                                SystemClock.sleep(15L);
                            }
                            if (dragStop.get()) return;
                            double baseX = frameW * 0.5;
                            double baseY = frameH * 0.5;
                            double ampX = Math.max(80.0, frameW * 0.18);
                            double ampY = Math.max(40.0, frameH * 0.12);
                            long ts = System.nanoTime();
                            display.sendInputEvent(PointerEvent.motion(baseX, baseY, 0.0, 0.0, ts));
                            display.sendInputEvent(KeyEvent.press(LINUX_KEY_LEFTALT, KeyEvent.MOD_ALT, ts + 500L));
                            display.sendInputEvent(PointerEvent.buttonDown(baseX, baseY, PointerEvent.BUTTON_LEFT, ts + 1_000L));
                            double prevX = baseX;
                            double prevY = baseY;
                            int step = 0;
                            try {
                                while (!dragStop.get()) {
                                    double angle = step * 0.20;
                                    double nextX = Math.max(40.0, Math.min(frameW - 40.0, baseX + Math.sin(angle) * ampX));
                                    double nextY = Math.max(40.0, Math.min(frameH - 40.0, baseY + Math.cos(angle) * ampY));
                                    long motionSendNs = System.nanoTime();
                                    if (display.sendInputEvent(PointerEvent.motion(
                                            nextX, nextY, nextX - prevX, nextY - prevY, motionSendNs))) {
                                        pendingInputSendNs.compareAndSet(0L, motionSendNs);
                                        dragEventsSent.incrementAndGet();
                                    }
                                    prevX = nextX;
                                    prevY = nextY;
                                    step++;
                                    SystemClock.sleep(33L);
                                }
                            } finally {
                                long endTs = System.nanoTime();
                                display.sendInputEvent(PointerEvent.buttonUp(prevX, prevY, PointerEvent.BUTTON_LEFT, endTs));
                                display.sendInputEvent(KeyEvent.release(LINUX_KEY_LEFTALT, 0, endTs + 500L));
                            }
                        }, "w04-ab-drag-injector");
                        dragThread.setDaemon(true);
                    }

                    ProcSample procBefore = sampleHostProcs(pid);
                    long startMs = SystemClock.elapsedRealtime();
                    W04GuestShell.CommandResult run;
                    long elapsedMs;
                    JSONObject hostMetrics;
                    try {
                        if (dragThread != null) {
                            dragThread.start();
                        }
                        run = guestShell.run(asDesktopUserWithGfx(false, command), 55_000L);
                        elapsedMs = Math.max(1L, SystemClock.elapsedRealtime() - startMs);
                        hostMetrics = diffHostProcs(procBefore, sampleHostProcs(pid));
                    } finally {
                        dragStop.set(true);
                        if (dragThread != null) {
                            try {
                                dragThread.join(2_000L);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        compositorBridge.setCompositePresentedListener(null);
                        glesPresenter.setPresentationTimestampListener(null);
                        if (isTwoWindow) {
                            guestShell.run("pkill -f 'w04-ab-term' 2>/dev/null || true; rm -f /tmp/w04-ab-term.sh /tmp/w04-ab-term.log", 5_000L);
                        }
                    }
                    require(run.completed() && run.exitCode() == 0, "ab_workload_failed_" + workload + "_" + mode);
                    require(session.getGpuDaemonPid() == pid && activities.desktop == owner
                            && !activities.desktopPaused && display.isShmActive()
                            && !display.wasShmFallbackTriggered()
                            && session.hostCompositorBridge() == compositorBridge, "ab_generation_changed");

                    HostCompositorBridge.Stats compAfter = compositorBridge.getStats();
                    long compDelta = Math.max(0L, compAfter.compositeFrames() - compBefore.compositeFrames());
                    int desktopDelta = Math.max(0, renderer.getRenderedFrameCount() - desktopFramesBefore);
                    long measuredFrames = candidate ? compDelta : desktopDelta;

                    List<Long> primaryTimestamps;
                    if (candidate) {
                        synchronized (compositePresentNs) {
                            primaryTimestamps = new ArrayList<>(compositePresentNs);
                        }
                    } else {
                        synchronized (allPresentNs) {
                            primaryTimestamps = new ArrayList<>(allPresentNs);
                        }
                    }
                    double[] intervalsMs = computePositiveIntervalsMs(primaryTimestamps);
                    Log.i(TAG, String.format(Locale.US,
                            "ab_round workload=%s round=%d mode=%s elapsedMs=%d desktopDelta=%d compDelta=%d "
                                    + "allPresent=%d compPresent=%d intervals=%d glesReady=%b presentCalls=%d "
                                    + "dropped=%d activeLayers=%d ahbHits=%d ahbErr=%d",
                            workload, round, mode, elapsedMs, desktopDelta, compDelta,
                            allPresentNs.size(), compositePresentNs.size(), intervalsMs.length,
                            glesPresenter.isReady(), glesPresenter.getPresentCallCount(),
                            renderer.getDroppedFrameCount(), compAfter.activeLayers(),
                            compAfter.ahbCacheHits(), compAfter.ahbErrors()));
                    if (intervalsMs.length < 1) {
                        W04GuestShell.CommandResult diag = guestShell.run(
                                "ps -eo pid,ppid,stat,comm | grep -E 'labwc|shm|display|vkcube' || true; "
                                        + "echo '---'; ls -la /run/user/1000/orchestella 2>/dev/null || true",
                                5_000L);
                        Log.e(TAG, "ab_zero_intervals_diag output=" + sanitizeText(diag.output(), 512)
                                + " workloadOut=" + sanitizeText(run.output(), 256));
                    }
                    require(candidate ? compDelta >= 2 : compDelta == 0, "ab_unexpected_composite_count");
                    require(compAfter.ahbErrors() == compBefore.ahbErrors(), "ab_ahb_errors");
                    require(intervalsMs.length >= 1,
                            "ab_no_frame_interval_samples_" + workload + "_" + mode
                                    + "[desktopDelta=" + desktopDelta
                                    + ",compDelta=" + compDelta
                                    + ",allPresent=" + allPresentNs.size()
                                    + ",compPresent=" + compositePresentNs.size()
                                    + ",activeLayers=" + compAfter.activeLayers()
                                    + ",glesReady=" + glesPresenter.isReady() + "]");
                    double intervalP50Ms = W04ProcSampler.percentile(intervalsMs, 0.50);
                    double intervalP95Ms = W04ProcSampler.percentile(intervalsMs, 0.95);
                    double fpsMedian;
                    if (intervalsMs.length >= 2 && intervalP50Ms > 0.0) {
                        fpsMedian = W04ProcSampler.round2(1000.0 / intervalP50Ms);
                    } else if (primaryTimestamps.size() >= 2) {
                        long spanNs = Math.max(1L,
                                primaryTimestamps.get(primaryTimestamps.size() - 1) - primaryTimestamps.get(0));
                        fpsMedian = W04ProcSampler.round2(
                                ((primaryTimestamps.size() - 1) * 1_000_000_000.0) / (double) spanNs);
                    } else {
                        fpsMedian = W04ProcSampler.round2((double) measuredFrames / (elapsedMs / 1000.0));
                    }

                    double[] inputLatArr;
                    synchronized (inputToDisplaySamplesMs) {
                        inputLatArr = new double[inputToDisplaySamplesMs.size()];
                        for (int k = 0; k < inputToDisplaySamplesMs.size(); k++) {
                            inputLatArr[k] = inputToDisplaySamplesMs.get(k);
                        }
                    }
                    if (isDrag) {
                        require(dragEventsSent.get() > 0 && inputLatArr.length > 0,
                                "ab_drag_no_input_latency_samples_" + mode);
                    }
                    boolean hasInputSamples = inputLatArr.length > 0;
                    double p50Ms = hasInputSamples
                            ? W04ProcSampler.percentile(inputLatArr, 0.50)
                            : intervalP50Ms;
                    double p95Ms = hasInputSamples
                            ? W04ProcSampler.percentile(inputLatArr, 0.95)
                            : intervalP95Ms;
                    double totalCpuPct = W04ProcSampler.round2(
                            hostMetrics.optDouble("app_cpu_pct", 0.0)
                                    + hostMetrics.optDouble("gpu_daemon_cpu_pct", 0.0)
                                    + hostMetrics.optDouble("uml_cpu_pct", 0.0));
                    String actualTier = (candidate && compDelta > 0L
                            && display.presentationPolicyDecision().tier()
                                    == HostCompositePolicy.PresentationTier.HOST_COMPOSITE_ACTIVE)
                            ? HostCompositePolicy.PresentationTier.HOST_COMPOSITE_ACTIVE.name()
                            : (display.isShmActive()
                                    ? HostCompositePolicy.PresentationTier.FALLBACK_SHM.name()
                                    : HostCompositePolicy.PresentationTier.FALLBACK_ZRLE.name());

                    runs.put(new JSONObject()
                            .put("workload", workload)
                            .put("round", round)
                            .put("mode", mode)
                            .put("actual_tier", actualTier)
                            .put("fps_median", fpsMedian)
                            .put("frame_interval_p50_ms", intervalP50Ms)
                            .put("frame_interval_p95_ms", intervalP95Ms)
                            .put("input_to_display_p50_ms", p50Ms)
                            .put("input_to_display_p95_ms", p95Ms)
                            .put("latency_source", hasInputSamples ? "input_to_present" : "frame_interval")
                            .put("latency_sample_count", hasInputSamples ? inputLatArr.length : intervalsMs.length)
                            .put("drag_events_sent", dragEventsSent.get())
                            .put("total_cpu_pct", totalCpuPct)
                            .put("elapsed_ms", elapsedMs)
                            .put("target_frames", targetFrames)
                            .put("presented_frames", measuredFrames)
                            .put("composite_frames", compDelta)
                            .put("desktop_frames", desktopDelta)
                            .put("ahb_errors", compAfter.ahbErrors() - compBefore.ahbErrors()));
                }
            }
        }
        payload.put("runs", runs);
        results.put("host_composite_ab", new JSONObject()
                .put("workloads", new JSONArray(workloads))
                .put("rounds", abRounds)
                .put("warmup_seconds", abWarmupSeconds)
                .put("runs_count", runs.length()));
    }

    /**
     * Sustained host-composite soak phase invoked with {@code -e phase host_composite_soak}.
     * Keeps {@code ORCHESTELLA_VK_HOST_COMPOSITE=1} active across mixed {@code vkcube},
     * {@code w04-ab-term}, and periodic Alt+drag input while recording baseline, periodic,
     * and end samples of RSS/PSS, FD counts, AHB errors, presented/composite counts, tier,
     * and GPU stop evidence. Host-side logcat monitors ANR and EGL/VK error counts.
     */
    private void runHostCompositeSoak(JSONObject results, JSONObject payload) throws Exception {
        stage = "host_composite_soak";
        waitForDesktopReadyState();
        long pid = session.getGpuDaemonPid();
        require(pid > 0 && pid <= Integer.MAX_VALUE, "soak_no_daemon");
        require(session.displayChannel() instanceof UmlDisplaySession, "soak_no_display");
        UmlDisplaySession display = (UmlDisplaySession) session.displayChannel();
        require(display.isShmActive() && !display.wasShmFallbackTriggered(), "soak_requires_shm");
        HostCompositorBridge compositorBridge = session.hostCompositorBridge();
        require(compositorBridge != null && compositorBridge.isSocketListening(),
                "soak_compositor_socket_missing");

        DesktopActivity owner = activities.desktop;
        require(owner != null && !activities.desktopPaused, "soak_desktop_not_active");
        DoubleBufferedRenderer renderer =
                owner.surfaceControllerForQa().view().getController().getRenderer();
        NativeGlesSurfacePresenter glesPresenter =
                (renderer.getPresenter() instanceof NativeGlesSurfacePresenter p) ? p : null;
        require(glesPresenter != null, "soak_requires_present_timestamps");

        W04GuestShell.CommandResult find = guestShell.run(
                "if command -v vkcube-wayland >/dev/null; then echo CUBE_WL; "
                        + "elif command -v vkcube >/dev/null; then echo CUBE_GENERIC; else false; fi",
                5_000L);
        require(find.completed() && find.exitCode() == 0, "soak_missing_cube");
        String cube = find.output().contains("CUBE_WL") ? "vkcube-wayland" : "vkcube --wsi wayland";

        if (soakWarmupSeconds > 0) {
            long warmupEnd = SystemClock.elapsedRealtime() + (soakWarmupSeconds * 1000L);
            while (SystemClock.elapsedRealtime() < warmupEnd) {
                long remainingSec = Math.max(5L, Math.min(30L, (warmupEnd - SystemClock.elapsedRealtime()) / 1000L));
                String warmCmd = "ORCHESTELLA_VK_HOST_COMPOSITE=1"
                        + " VK_ICD_FILENAMES=/etc/orchestella/vulkan/orchestella_icd.json timeout "
                        + remainingSec + " " + cube + " --c 120 --width 800 --height 600 >/dev/null 2>&1 || true";
                guestShell.run(asDesktopUserWithGfx(false, warmCmd), (remainingSec + 10L) * 1000L);
            }
        }

        // Launch persistent updating terminal alongside Vulkan workload for mixed multi-layer churn.
        guestShell.run("pkill -f 'w04-ab-term' 2>/dev/null || true; rm -f /tmp/w04-ab-term.sh /tmp/w04-ab-term.log", 5_000L);
        String terminalLauncher = "cat > /tmp/w04-ab-term.sh <<'W04EOF'\n"
                + "#!/bin/sh\n"
                + "i=0\n"
                + "while true; do printf 'W04_SOAK_TERM_%06d %s\\n' \"$i\" \"$(date +%s.%N)\"; i=$((i+1)); sleep 0.2; done\n"
                + "W04EOF\n"
                + "chmod +x /tmp/w04-ab-term.sh && "
                + "if command -v foot >/dev/null 2>&1; then "
                + "setsid -f foot --app-id=w04-ab-term /tmp/w04-ab-term.sh </dev/null >/tmp/w04-ab-term.log 2>&1; "
                + "elif command -v weston-terminal >/dev/null 2>&1; then "
                + "setsid -f weston-terminal --shell=/tmp/w04-ab-term.sh </dev/null >/tmp/w04-ab-term.log 2>&1; "
                + "elif command -v xterm >/dev/null 2>&1; then "
                + "setsid -f xterm -T w04-ab-term -e /tmp/w04-ab-term.sh </dev/null >/tmp/w04-ab-term.log 2>&1; "
                + "else exit 127; fi";
        W04GuestShell.CommandResult termStart =
                guestShell.run(asDesktopUserWithGfx(false, terminalLauncher), 8_000L);
        require(termStart.completed() && termStart.exitCode() == 0, "soak_terminal_launch_failed");

        AtomicLong desktopPresentedCount = new AtomicLong(0L);
        AtomicLong compositePresentedCount = new AtomicLong(0L);
        LongConsumer onPresented = tsNs -> desktopPresentedCount.incrementAndGet();
        glesPresenter.setPresentationTimestampListener(onPresented);
        compositorBridge.setCompositePresentedListener(tsNs -> compositePresentedCount.incrementAndGet());

        JSONArray samples = new JSONArray();
        long soakStartMs = SystemClock.elapsedRealtime();
        long soakEndMs = soakStartMs + (soakMinutes * 60_000L);
        long nextPeriodicMs = soakStartMs + 60_000L;
        int cycle = 0;
        JSONObject baselineSample;
        JSONObject endSample;

        try {
            baselineSample = sampleSoakPoint(
                    pid, compositorBridge, display, desktopPresentedCount, compositePresentedCount,
                    soakStartMs, "baseline");
            samples.put(baselineSample);
            endSample = baselineSample;
            DisplayMode currentMode = display.currentMode();
            int frameW = Math.max(320, currentMode.width());
            int frameH = Math.max(240, currentMode.height());
            while (SystemClock.elapsedRealtime() < soakEndMs) {
                require(session.getGpuDaemonPid() == pid && activities.desktop == owner
                        && !activities.desktopPaused && display.isShmActive()
                        && !display.wasShmFallbackTriggered()
                        && session.hostCompositorBridge() == compositorBridge, "soak_generation_changed");

                boolean doDrag = (cycle % 3 == 0);
                AtomicBoolean dragStop = new AtomicBoolean(false);
                Thread dragThread = null;
                if (doDrag) {
                    dragThread = new Thread(() -> {
                        double baseX = frameW * 0.5;
                        double baseY = frameH * 0.5;
                        double ampX = Math.max(80.0, frameW * 0.16);
                        double ampY = Math.max(40.0, frameH * 0.10);
                        long ts = System.nanoTime();
                        display.sendInputEvent(PointerEvent.motion(baseX, baseY, 0.0, 0.0, ts));
                        display.sendInputEvent(KeyEvent.press(LINUX_KEY_LEFTALT, KeyEvent.MOD_ALT, ts + 500L));
                        display.sendInputEvent(PointerEvent.buttonDown(baseX, baseY, PointerEvent.BUTTON_LEFT, ts + 1_000L));
                        double prevX = baseX;
                        double prevY = baseY;
                        int step = 0;
                        try {
                            while (!dragStop.get() && step < 40) {
                                double angle = step * 0.25;
                                double nextX = Math.max(40.0, Math.min(frameW - 40.0, baseX + Math.sin(angle) * ampX));
                                double nextY = Math.max(40.0, Math.min(frameH - 40.0, baseY + Math.cos(angle) * ampY));
                                display.sendInputEvent(PointerEvent.motion(
                                        nextX, nextY, nextX - prevX, nextY - prevY, System.nanoTime()));
                                prevX = nextX;
                                prevY = nextY;
                                step++;
                                SystemClock.sleep(50L);
                            }
                        } finally {
                            long endTs = System.nanoTime();
                            display.sendInputEvent(PointerEvent.buttonUp(prevX, prevY, PointerEvent.BUTTON_LEFT, endTs));
                            display.sendInputEvent(KeyEvent.release(LINUX_KEY_LEFTALT, 0, endTs + 500L));
                        }
                    }, "w04-soak-drag");
                    dragThread.setDaemon(true);
                    dragThread.start();
                }

                long remSec = Math.max(3L, Math.min(20L, (soakEndMs - SystemClock.elapsedRealtime() + 999L) / 1000L));
                String cmd = "ORCHESTELLA_VK_HOST_COMPOSITE=1"
                        + " VK_ICD_FILENAMES=/etc/orchestella/vulkan/orchestella_icd.json timeout "
                        + remSec + " " + cube + " --c 120 --width 800 --height 600 >/dev/null 2>&1 || true";
                try {
                    guestShell.run(asDesktopUserWithGfx(false, cmd), (remSec + 10L) * 1000L);
                } finally {
                    dragStop.set(true);
                    if (dragThread != null) {
                        try {
                            dragThread.join(2_000L);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
                cycle++;

                long nowMs = SystemClock.elapsedRealtime();
                if (nowMs >= nextPeriodicMs && nowMs < soakEndMs) {
                    JSONObject periodic = sampleSoakPoint(
                            pid, compositorBridge, display, desktopPresentedCount, compositePresentedCount,
                            soakStartMs, "periodic_" + samples.length());
                    samples.put(periodic);
                    Log.i(TAG, "soak_sample " + periodic.toString());
                    nextPeriodicMs = nowMs + 60_000L;
                }
            }
            endSample = sampleSoakPoint(
                    pid, compositorBridge, display, desktopPresentedCount, compositePresentedCount,
                    soakStartMs, "end");
            samples.put(endSample);
            Log.i(TAG, "soak_end " + endSample.toString());
        } finally {
            compositorBridge.setCompositePresentedListener(null);
            glesPresenter.setPresentationTimestampListener(null);
            guestShell.run("pkill -f 'w04-ab-term' 2>/dev/null || true; rm -f /tmp/w04-ab-term.sh /tmp/w04-ab-term.log", 5_000L);
        }

        double durationMin = W04ProcSampler.round2((SystemClock.elapsedRealtime() - soakStartMs) / 60_000.0);
        long appRssBase = baselineSample.optLong("app_rss_kb", -1L);
        long appRssEnd = endSample.optLong("app_rss_kb", -1L);
        long gpuRssBase = baselineSample.optLong("gpu_rss_kb", -1L);
        long gpuRssEnd = endSample.optLong("gpu_rss_kb", -1L);
        long appPssBase = baselineSample.optLong("app_pss_kb", -1L);
        long appPssEnd = endSample.optLong("app_pss_kb", -1L);
        long gpuPssBase = baselineSample.optLong("gpu_pss_kb", -1L);
        long gpuPssEnd = endSample.optLong("gpu_pss_kb", -1L);
        long appFdBase = baselineSample.optLong("app_fd_count", -1L);
        long appFdEnd = endSample.optLong("app_fd_count", -1L);
        long gpuFdBase = baselineSample.optLong("gpu_fd_count", -1L);
        long gpuFdEnd = endSample.optLong("gpu_fd_count", -1L);
        require(appRssBase >= 0L && appRssEnd >= 0L && gpuRssBase >= 0L && gpuRssEnd >= 0L,
                "soak_unreadable_rss");
        require(appPssBase >= 0L && appPssEnd >= 0L && gpuPssBase >= 0L && gpuPssEnd >= 0L,
                "soak_unreadable_pss");
        require(appFdBase >= 0L && appFdEnd >= 0L && gpuFdBase >= 0L && gpuFdEnd >= 0L,
                "soak_unreadable_fd_count");

        long appRssDeltaKb = appRssEnd - appRssBase;
        long gpuRssDeltaKb = gpuRssEnd - gpuRssBase;
        long rssDeltaKb = appRssDeltaKb + gpuRssDeltaKb;
        long appPssDeltaKb = appPssEnd - appPssBase;
        long gpuPssDeltaKb = gpuPssEnd - gpuPssBase;
        long pssDeltaKb = appPssDeltaKb + gpuPssDeltaKb;
        long appFdDelta = appFdEnd - appFdBase;
        long gpuFdDelta = gpuFdEnd - gpuFdBase;
        long fdDelta = Math.max(appFdDelta, gpuFdDelta);

        String gpuStopResult = "skipped";
        if (!skipStop && session != null && ExecutionSessionRegistry.get(instanceId) == session) {
            JSONObject stopEv = stopInstanceCleanly();
            results.put("stop", stopEv);
            gpuStopResult = stopEv.optString("gpu_stop_result", "unknown");
        }

        JSONObject soakObj = new JSONObject()
                .put("duration_minutes", durationMin)
                .put("soak_minutes_requested", soakMinutes)
                .put("warmup_seconds", soakWarmupSeconds)
                .put("cycles_completed", cycle)
                .put("app_rss_growth_mb", W04ProcSampler.round2(appRssDeltaKb / 1024.0))
                .put("gpu_rss_growth_mb", W04ProcSampler.round2(gpuRssDeltaKb / 1024.0))
                .put("rss_growth_mb", W04ProcSampler.round2(rssDeltaKb / 1024.0))
                .put("app_pss_growth_mb", W04ProcSampler.round2(appPssDeltaKb / 1024.0))
                .put("gpu_pss_growth_mb", W04ProcSampler.round2(gpuPssDeltaKb / 1024.0))
                .put("pss_growth_mb", W04ProcSampler.round2(pssDeltaKb / 1024.0))
                .put("app_fd_delta", appFdDelta)
                .put("gpu_fd_delta", gpuFdDelta)
                .put("fd_delta", fdDelta)
                .put("ahb_errors", Math.max(0L, endSample.optLong("ahb_errors", 0L) - baselineSample.optLong("ahb_errors", 0L)))
                .put("presented_frames", endSample.optLong("presented_frames", 0L))
                .put("composite_presented_frames", endSample.optLong("composite_presented_frames", 0L))
                .put("composite_frames", Math.max(0L, endSample.optLong("composite_frames", 0L) - baselineSample.optLong("composite_frames", 0L)))
                .put("actual_tier", endSample.optString("actual_tier", "UNKNOWN"))
                .put("gpu_stop_result", gpuStopResult)
                .put("anr_count_source", "external_logcat_required")
                .put("egl_vk_error_count_source", "external_logcat_required")
                .put("samples", samples);
        results.put("host_composite_soak", soakObj);
        payload.put("host_composite_soak", soakObj);
    }

    private JSONObject sampleSoakPoint(
            long gpuPid,
            HostCompositorBridge bridge,
            UmlDisplaySession display,
            AtomicLong desktopPresentedCount,
            AtomicLong compositePresentedCount,
            long soakStartMs,
            String label) throws JSONException {
        Debug.MemoryInfo memInfo = new Debug.MemoryInfo();
        Debug.getMemoryInfo(memInfo);
        long appPssKb = memInfo.getTotalPss();
        if (appPssKb <= 0L) appPssKb = Math.max(0L, Debug.getPss());
        long appRssKb = readVmRssKb(Paths.get("/proc/self/status"));
        long gpuPssKb = gpuPid > 0L ? readSmapsRollupPssKb(Paths.get("/proc", Long.toString(gpuPid), "smaps_rollup")) : -1L;
        long gpuRssKb = gpuPid > 0L ? readVmRssKb(Paths.get("/proc", Long.toString(gpuPid), "status")) : -1L;
        long appFdCount = countOpenFds(Paths.get("/proc/self/fd"));
        long gpuFdCount = gpuPid > 0L ? countOpenFds(Paths.get("/proc", Long.toString(gpuPid), "fd")) : -1L;
        HostCompositorBridge.Stats st = bridge.getStats();
        String actualTier = display.presentationPolicyDecision().tier().name();
        return new JSONObject()
                .put("label", label)
                .put("elapsed_ms", Math.max(0L, SystemClock.elapsedRealtime() - soakStartMs))
                .put("app_rss_kb", appRssKb)
                .put("app_pss_kb", appPssKb)
                .put("gpu_rss_kb", gpuRssKb)
                .put("gpu_pss_kb", gpuPssKb)
                .put("app_fd_count", appFdCount)
                .put("gpu_fd_count", gpuFdCount)
                .put("ahb_errors", st.ahbErrors())
                .put("presented_frames", desktopPresentedCount.get())
                .put("composite_presented_frames", compositePresentedCount.get())
                .put("composite_frames", st.compositeFrames())
                .put("actual_tier", actualTier);
    }

    private static long countOpenFds(Path fdDir) {
        long count = 0L;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(fdDir)) {
            for (Path ignored : entries) {
                count++;
            }
            return count;
        } catch (IOException | SecurityException ignored) {
            return -1L;
        }
    }

    private static double[] computePositiveIntervalsMs(List<Long> timestampsNs) {
        if (timestampsNs == null || timestampsNs.size() < 2) {
            return new double[0];
        }
        List<Double> out = new ArrayList<>(timestampsNs.size() - 1);
        for (int i = 1; i < timestampsNs.size(); i++) {
            long deltaNs = timestampsNs.get(i) - timestampsNs.get(i - 1);
            if (deltaNs > 0L) {
                out.add(deltaNs / 1_000_000.0);
            }
        }
        double[] arr = new double[out.size()];
        for (int i = 0; i < out.size(); i++) {
            arr[i] = out.get(i);
        }
        return arr;
    }

    private JSONObject runPairedBenchPhase() throws Exception {
        stage = "paired_bench";
        ensureDesktopForegroundAndConnected();
        ensureGraphicsBenchPackages();

        JSONObject result = new JSONObject();
        result.put("window_size", "800x600");
        result.put("bench_seconds", benchSeconds);

        // Locate lavapipe ICD if installed on guest for software Vulkan comparison.
        W04GuestShell.CommandResult lvpRes = guestShell.run(
                "ls /usr/share/vulkan/icd.d/lvp_icd*.json 2>/dev/null | head -n1 || true", 5_000L);
        String lavapipeIcd = lvpRes.completed() ? lvpRes.output().trim() : "";
        result.put("lavapipe_icd_path", lavapipeIcd);

        // 1. vkcube-wayland / vkcube --wsi wayland Hardware vs Lavapipe (if installed).
        stage = "paired_bench_vkcube";
        W04GuestShell.CommandResult hasVkcube = guestShell.run(
                "if command -v vkcube-wayland >/dev/null 2>&1; then echo VKCUBE_WAYLAND; "
                        + "elif command -v vkcube >/dev/null 2>&1; then echo VKCUBE; "
                        + "else echo NO; fi", 5_000L);
        String vkcubeKind = hasVkcube.completed() && hasVkcube.output() != null ? hasVkcube.output().trim() : "NO";
        boolean vkcubeAvailable = vkcubeKind.contains("VKCUBE");
        String vkcubeBin = vkcubeKind.contains("VKCUBE_WAYLAND") ? "vkcube-wayland" : "vkcube --wsi wayland";
        JSONObject vkcubeSection = new JSONObject()
                .put("available", vkcubeAvailable)
                .put("binary", vkcubeAvailable ? vkcubeBin : "");
        boolean benchActiveShotSaved = false;
        if (vkcubeAvailable) {
            AtomicBoolean vkShotFlag = new AtomicBoolean(false);
            vkcubeSection.put("hardware_vulkan", runVkcubeMode(vkcubeBin, "hardware_vulkan", false, "", vkShotFlag));
            benchActiveShotSaved = vkShotFlag.get();
            if (!lavapipeIcd.isEmpty()) {
                vkcubeSection.put("software_lavapipe", runVkcubeMode(vkcubeBin, "software_lavapipe", true, lavapipeIcd, null));
            } else {
                vkcubeSection.put("software_lavapipe",
                        new JSONObject().put("skipped", true).put("reason", "lvp_icd_not_installed"));
            }
        }
        result.put("vkcube_wayland", vkcubeSection);

        // 2. glmark2-es2-wayland Hardware Zink vs Software llvmpipe (windowed 800x600 + shader-heavy + offscreen).
        stage = "paired_bench_glmark2_es2";
        W04GuestShell.CommandResult hasGlmark2Es2 = guestShell.run(
                "command -v glmark2-es2-wayland >/dev/null 2>&1 && echo YES || echo NO", 5_000L);
        boolean glmark2Es2Available = hasGlmark2Es2.completed() && hasGlmark2Es2.output().contains("YES");
        JSONObject glmark2Es2Section = new JSONObject().put("available", glmark2Es2Available);
        if (glmark2Es2Available) {
            AtomicBoolean shotFlag = benchActiveShotSaved ? null : new AtomicBoolean(false);
            JSONObject hwRun = runGlmark2Mode("glmark2-es2-wayland", false, shotFlag, null);
            if (shotFlag != null && shotFlag.get()) {
                benchActiveShotSaved = true;
            }
            JSONObject swRun = runGlmark2Mode("glmark2-es2-wayland", true, null, null);
            glmark2Es2Section.put("hardware_zink", hwRun);
            glmark2Es2Section.put("software_llvmpipe", swRun);
            int hwScore = hwRun.optInt("score", 0);
            int swScore = swRun.optInt("score", 0);
            if (hwScore > 0 && swScore > 0) {
                glmark2Es2Section.put("speedup_ratio", W04ProcSampler.round2((double) hwScore / (double) swScore));
            }
            // Shader-heavy GPU-bound scenes (windowed 800x600; excludes refract/ideas which hit
            // host Vulkan 1.1.128 vkCreateGraphicsPipelines VK_ERROR_UNKNOWN on Tier 2 GPUs).
            String heavyScenes = "--size 800x600 -b terrain:duration=3 -b jellyfish:duration=3 "
                    + "-b shadow:duration=3 -b shading:shading=phong:duration=3 -b bump:bump-render=high-poly:duration=3";
            JSONObject hwHeavy = runGlmark2Mode("glmark2-es2-wayland", false, null, heavyScenes);
            JSONObject swHeavy = runGlmark2Mode("glmark2-es2-wayland", true, null, heavyScenes);
            JSONObject heavySection = new JSONObject()
                    .put("hardware_zink", hwHeavy)
                    .put("software_llvmpipe", swHeavy);
            if (hwHeavy.optInt("score", 0) > 0 && swHeavy.optInt("score", 0) > 0) {
                heavySection.put("speedup_ratio",
                        W04ProcSampler.round2((double) hwHeavy.optInt("score") / (double) swHeavy.optInt("score")));
            }
            glmark2Es2Section.put("shader_heavy_windowed", heavySection);

            // Pure GPU rendering throughput (--off-screen, isolates Vulkan/Zink GPU vs llvmpipe CPU without wl_shm readback)
            String offscreenScenes = "--size 800x600 --off-screen -b terrain:duration=3 -b jellyfish:duration=3 "
                    + "-b shadow:duration=3 -b shading:shading=phong:duration=3 -b bump:bump-render=high-poly:duration=3";
            JSONObject hwOff = runGlmark2Mode("glmark2-es2-wayland", false, null, offscreenScenes);
            JSONObject swOff = runGlmark2Mode("glmark2-es2-wayland", true, null, offscreenScenes);
            JSONObject offSection = new JSONObject()
                    .put("hardware_zink", hwOff)
                    .put("software_llvmpipe", swOff);
            if (hwOff.optInt("score", 0) > 0 && swOff.optInt("score", 0) > 0) {
                offSection.put("speedup_ratio",
                        W04ProcSampler.round2((double) hwOff.optInt("score") / (double) swOff.optInt("score")));
            }
            glmark2Es2Section.put("shader_heavy_offscreen", offSection);
        }
        result.put("glmark2_es2_wayland", glmark2Es2Section);
        result.put("bench_active_screenshot_saved", benchActiveShotSaved);
        result.put("bench_active_screenshot_file", SHOT_BENCH_ACTIVE);

        // 3. Optional glmark2-wayland (desktop OpenGL) if installed.
        stage = "paired_bench_glmark2_gl";
        W04GuestShell.CommandResult hasGlmark2Gl = guestShell.run(
                "command -v glmark2-wayland >/dev/null 2>&1 && echo YES || echo NO", 5_000L);
        boolean glmark2GlAvailable = hasGlmark2Gl.completed() && hasGlmark2Gl.output().contains("YES");
        JSONObject glmark2GlSection = new JSONObject().put("available", glmark2GlAvailable);
        if (glmark2GlAvailable) {
            JSONObject hwGl = runGlmark2Mode("glmark2-wayland", false, null, null);
            JSONObject swGl = runGlmark2Mode("glmark2-wayland", true, null, null);
            glmark2GlSection.put("hardware_zink", hwGl);
            glmark2GlSection.put("software_llvmpipe", swGl);
            int hwScore = hwGl.optInt("score", 0);
            int swScore = swGl.optInt("score", 0);
            if (hwScore > 0 && swScore > 0) {
                glmark2GlSection.put("speedup_ratio", W04ProcSampler.round2((double) hwScore / (double) swScore));
            }
        }
        result.put("glmark2_wayland", glmark2GlSection);

        return result;
    }

    private JSONObject runVkcubeMode(
            String vkcubeCmd,
            String label,
            boolean softwareLavapipe,
            String lavapipeIcd,
            AtomicBoolean captureActiveShotOut)
            throws Exception {
        long gpuPid = session.getGpuDaemonPid();
        ProcSample before = sampleHostProcs(gpuPid);
        long startMs = SystemClock.elapsedRealtime();

        int targetFrames = captureActiveShotOut != null ? 180 : 120;
        int timeoutSec = Math.max(25, benchSeconds);
        String envPrefix = softwareLavapipe
                ? "ORCHESTELLA_GPU_DISABLED=1 VK_ICD_FILENAMES=" + W04GuestShell.shellQuote(lavapipeIcd) + " "
                : "env -u MESA_GL_VERSION_OVERRIDE -u MESA_GLES_VERSION_OVERRIDE ";
        String innerCmd = envPrefix
                + "timeout " + timeoutSec + " " + vkcubeCmd + " --c " + targetFrames + " --width 800 --height 600 2>&1 "
                + "|| { rc=$?; if [ $rc -ne 124 ]; then "
                + envPrefix + "timeout " + timeoutSec + " " + vkcubeCmd + " --c " + targetFrames + " 2>&1; else exit $rc; fi; }";

        Thread shotThread = null;
        if (captureActiveShotOut != null) {
            shotThread = new Thread(() -> {
                SystemClock.sleep(2_500L);
                captureActiveShotOut.set(captureScreenshot(SHOT_BENCH_ACTIVE));
            }, "w04-09-vkcube-shot");
            shotThread.start();
        }

        W04GuestShell.CommandResult res;
        try {
            res = guestShell.run(
                    asDesktopUserWithGfx(softwareLavapipe, innerCmd),
                    (timeoutSec + 15L) * 1000L);
        } finally {
            if (shotThread != null) {
                try {
                    shotThread.join(5_000L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        long elapsedMs = Math.max(1L, SystemClock.elapsedRealtime() - startMs);
        ProcSample after = sampleHostProcs(gpuPid);
        JSONObject hostStats = diffHostProcs(before, after);

        double effectiveFps = (res.completed() && res.exitCode() == 0)
                ? W04ProcSampler.round2((double) targetFrames / (elapsedMs / 1000.0))
                : 0.0;
        return new JSONObject()
                .put("mode", label)
                .put("completed", res.completed())
                .put("exit_code", res.exitCode())
                .put("frames_target", targetFrames)
                .put("elapsed_ms", elapsedMs)
                .put("effective_fps", effectiveFps)
                .put("host_metrics", hostStats)
                .put("output_tail", sanitizeText(res.output(), 1024));
    }

    private JSONObject runGlmark2Mode(
            String binaryName,
            boolean softwareLlvmpipe,
            AtomicBoolean captureActiveShotOut,
            String customArgs) throws Exception {
        long gpuPid = session.getGpuDaemonPid();
        int perSceneSec = Math.max(2, benchSeconds / 5);
        int cmdTimeoutSec = Math.max(60, perSceneSec * 5 + 45);

        String envSetup = softwareLlvmpipe
                ? "env -u MESA_GL_VERSION_OVERRIDE -u MESA_GLES_VERSION_OVERRIDE -u VK_ICD_FILENAMES "
                        + "ORCHESTELLA_GPU_DISABLED=1 GALLIUM_DRIVER=llvmpipe "
                : "env -u MESA_GL_VERSION_OVERRIDE -u MESA_GLES_VERSION_OVERRIDE "
                        + "GALLIUM_DRIVER=zink VK_ICD_FILENAMES=/etc/orchestella/vulkan/orchestella_icd.json ";

        String scenes = customArgs != null ? customArgs : String.format(
                Locale.ROOT,
                "--size 800x600 "
                        + "-b build:use-vbo=true:duration=%d "
                        + "-b texture:texture-filter=linear:duration=%d "
                        + "-b shading:shading=gouraud:duration=%d "
                        + "-b shading:shading=phong:duration=%d "
                        + "-b bump:bump-render=high-poly:duration=%d",
                perSceneSec, perSceneSec, perSceneSec, perSceneSec, perSceneSec);

        Thread shotThread = null;
        if (captureActiveShotOut != null) {
            shotThread = new Thread(() -> {
                SystemClock.sleep(4_500L);
                captureActiveShotOut.set(captureScreenshot(SHOT_BENCH_ACTIVE));
            }, "w04-09-bench-shot");
            shotThread.start();
        }

        ProcSample before = sampleHostProcs(gpuPid);
        long startMs = SystemClock.elapsedRealtime();
        W04GuestShell.CommandResult res;
        try {
            res = guestShell.run(
                    asDesktopUserWithGfx(softwareLlvmpipe,
                            "timeout " + cmdTimeoutSec + " " + envSetup + binaryName + " " + scenes + " 2>&1"),
                    (cmdTimeoutSec + 15L) * 1000L);
        } finally {
            if (shotThread != null) {
                try {
                    shotThread.join(5_000L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        long elapsedMs = Math.max(1L, SystemClock.elapsedRealtime() - startMs);
        ProcSample after = sampleHostProcs(gpuPid);

        String raw = sanitizeText(res.output(), MAX_RAW_TEXT_CHARS);
        int score = 0;
        Matcher scoreM = GLMARK2_SCORE_PATTERN.matcher(raw);
        if (scoreM.find()) {
            try {
                score = Integer.parseInt(scoreM.group(1));
            } catch (NumberFormatException ignored) {
                score = 0;
            }
        }

        JSONArray sceneResults = new JSONArray();
        List<Double> frameTimesMs = new ArrayList<>();
        Matcher sceneM = GLMARK2_SCENE_PATTERN.matcher(raw);
        while (sceneM.find()) {
            double ftMs = parseDoubleSafe(sceneM.group(4));
            if (ftMs > 0.0) {
                frameTimesMs.add(ftMs);
            }
            sceneResults.put(new JSONObject()
                    .put("scene", sceneM.group(1).trim())
                    .put("options", sceneM.group(2).trim())
                    .put("fps", parseDoubleSafe(sceneM.group(3)))
                    .put("frame_time_ms", ftMs));
        }
        double frameTimeP95Ms = 0.0;
        if (!frameTimesMs.isEmpty()) {
            Collections.sort(frameTimesMs);
            int idx = Math.min(frameTimesMs.size() - 1, (int) Math.ceil(frameTimesMs.size() * 0.95) - 1);
            frameTimeP95Ms = W04ProcSampler.round2(frameTimesMs.get(Math.max(0, idx)));
        }

        String glRenderer = extractFirstGroup(raw, Pattern.compile("GL_RENDERER:\\s*([^\\n]+)"));
        String glVersion = extractFirstGroup(raw, Pattern.compile("GL_VERSION:\\s*([^\\n]+)"));

        return new JSONObject()
                .put("binary", binaryName)
                .put("mode", softwareLlvmpipe ? "software_llvmpipe" : "hardware_zink")
                .put("completed", res.completed())
                .put("exit_code", res.exitCode())
                .put("elapsed_ms", elapsedMs)
                .put("score", score)
                .put("frame_time_p95_ms", frameTimeP95Ms)
                .put("gl_renderer", glRenderer)
                .put("gl_version", glVersion)
                .put("scenes", sceneResults)
                .put("host_metrics", diffHostProcs(before, after))
                .put("raw_output", raw);
    }

    // ------------------------------------------------------------------ 5. Phase 3: blender

    private void runBlenderPhase(JSONObject results) throws Exception {
        stage = "blender_install";
        ensureDesktopForegroundAndConnected();

        long installStartMs = SystemClock.elapsedRealtime();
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
        long installElapsedMs = wasInstalled ? 0L : (SystemClock.elapsedRealtime() - installStartMs);
        String blenderPackageVersion = checkBlender.completed() ? checkBlender.output().trim() : "";
        require(blenderPackageVersion.startsWith("blender "), "blender_not_installed");

        W04GuestShell.CommandResult depCountRes = guestShell.run(
                "apt-cache depends --installed blender 2>/dev/null | grep -Ec '^\\s*Depends:' || echo 0",
                15_000L);
        int depCount = parseIntSafe(depCountRes.output().trim(), 0);

        // Step 2: Honest hardware probes (NEVER set MESA_GL_VERSION_OVERRIDE!).
        // Schedule quit via bpy.app.timers with window override so Blender 4.3+
        // exits cleanly after WM_main initializes its Wayland/GL context.
        stage = "blender_hw_probes";
        String probeScriptPath = "/tmp/w04-09-probe-quit.py";
        String probeScriptBody =
                "import bpy, gpu, os\n"
                        + "tag = os.environ.get('ORCHESTELLA_PROBE_TAG', 'BLENDER_GL_INFO')\n"
                        + "print(tag + ':', gpu.platform.renderer_get(), '|', gpu.platform.version_get(), flush=True)\n"
                        + "def _q():\n"
                        + "    try:\n"
                        + "        w = bpy.context.window_manager.windows[0]\n"
                        + "        with bpy.context.temp_override(window=w):\n"
                        + "            bpy.ops.wm.quit_blender()\n"
                        + "    except Exception:\n"
                        + "        bpy.ops.wm.quit_blender()\n"
                        + "    return None\n"
                        + "bpy.app.timers.register(_q, first_interval=1.0)\n";
        stageGuestTextFile(probeScriptPath, probeScriptBody);
        W04GuestShell.CommandResult zinkProbe = guestShell.run(
                asDesktopUserWithGfx(false,
                        "timeout 60 env -u MESA_GL_VERSION_OVERRIDE -u MESA_GLES_VERSION_OVERRIDE "
                                + "ORCHESTELLA_PROBE_TAG=BLENDER_GL_INFO GALLIUM_DRIVER=zink "
                                + "blender --factory-startup --debug-gpu --python " + probeScriptPath + " 2>&1"),
                75_000L);
        String zinkOut = sanitizeText(zinkProbe.output(), MAX_RAW_TEXT_CHARS);
        boolean zinkHwOk = zinkProbe.completed()
                && zinkProbe.exitCode() == 0
                && zinkOut.contains("BLENDER_GL_INFO:")
                && !UmlGpuCapabilityEvaluator.isSoftwareRendererToken(
                        extractFirstGroup(zinkOut, Pattern.compile("BLENDER_GL_INFO:\\s*([^\\n]+)")));

        W04GuestShell.CommandResult vkProbe = guestShell.run(
                asDesktopUserWithGfx(false,
                        "timeout 30 env -u MESA_GL_VERSION_OVERRIDE -u MESA_GLES_VERSION_OVERRIDE "
                                + "ORCHESTELLA_PROBE_TAG=BLENDER_VK_INFO "
                                + "blender --factory-startup --gpu-backend vulkan --debug-gpu --python "
                                + probeScriptPath + " 2>&1"),
                45_000L);
        String vkOut = sanitizeText(vkProbe.output(), MAX_RAW_TEXT_CHARS);
        boolean vkHwOk = vkProbe.completed()
                && vkProbe.exitCode() == 0
                && vkOut.contains("BLENDER_VK_INFO:")
                && !UmlGpuCapabilityEvaluator.isSoftwareRendererToken(
                        extractFirstGroup(vkOut, Pattern.compile("BLENDER_VK_INFO:\\s*([^\\n]+)")));

        boolean hwBlockedByTier2 = !zinkHwOk && !vkHwOk;
        String hwBlockReason = "";
        if (hwBlockedByTier2) {
            hwBlockReason = summarizeBlenderBlockReason(zinkOut, vkOut);
        }

        JSONObject result = new JSONObject()
                .put("package_version", blenderPackageVersion)
                .put("was_already_installed", wasInstalled)
                .put("install_elapsed_ms", installElapsedMs)
                .put("dependency_count", depCount)
                .put("mesa_gl_version_override_unset", true)
                .put("probe_zink_gl", new JSONObject()
                        .put("completed", zinkProbe.completed())
                        .put("exit_code", zinkProbe.exitCode())
                        .put("hardware_succeeded", zinkHwOk)
                        .put("raw_output", zinkOut))
                .put("probe_native_vulkan", new JSONObject()
                        .put("completed", vkProbe.completed())
                        .put("exit_code", vkProbe.exitCode())
                        .put("hardware_succeeded", vkHwOk)
                        .put("raw_output", vkOut))
                .put("hw_blender_blocked_by_host_tier2", hwBlockedByTier2)
                .put("hw_block_diagnostic_reason", hwBlockReason);

        // Preserve both probes if a later render or restart fails.
        results.put("blender", result);
        // Step 3: Execute 4-step Blender productivity loop honestly.
        if (!hwBlockedByTier2) {
            String hwBackend = vkHwOk ? "vulkan" : "zink";
            result.put("hardware_workflow", runBlenderFourStepWorkflow(hwBackend, false, true, true));
            result.put("software_llvmpipe_workflow", runBlenderFourStepWorkflow("llvmpipe", true, true, false));
        } else {
            result.put("software_llvmpipe_workflow", runBlenderFourStepWorkflow("llvmpipe", true, true, true));
        }

    }

    private JSONObject runBlenderFourStepWorkflow(
            String modeLabel,
            boolean softwareLlvmpipe,
            boolean runPersistence,
            boolean pullArtifacts) throws Exception {
        // A timed out run must not inherit a previous backend's metrics.
        String workDir = "/" + "home" + "/orchestella/w04-09-blender/" + modeLabel + "-" + System.currentTimeMillis();
        String envPrefix = softwareLlvmpipe
                ? "env -u MESA_GL_VERSION_OVERRIDE -u MESA_GLES_VERSION_OVERRIDE -u VK_ICD_FILENAMES "
                        + "ORCHESTELLA_GPU_DISABLED=1 GALLIUM_DRIVER=llvmpipe "
                : ("vulkan".equals(modeLabel)
                        ? "env -u MESA_GL_VERSION_OVERRIDE -u MESA_GLES_VERSION_OVERRIDE "
                        : "env -u MESA_GL_VERSION_OVERRIDE -u MESA_GLES_VERSION_OVERRIDE GALLIUM_DRIVER=zink ");
        String backendFlag = "vulkan".equals(modeLabel) ? "--gpu-backend vulkan " : "";

        guestShell.run(asDesktopUserWithGfx(softwareLlvmpipe, "mkdir -p " + workDir), 10_000L);

        // (i) Cold launch Blender GUI on Wayland and capture screenshot AFTER UI redraw finishes.
        stage = "blender_gui_cold_launch_" + modeLabel;
        String guiScriptPath = workDir + "/step1_gui_launch.py";
        String guiShotGuestPath = workDir + "/blender_gui_grim.png";
        String guiScript =
                "import bpy, gpu, subprocess, time\n"
                        + "def _find_view():\n"
                        + "    win = bpy.context.window_manager.windows[0]\n"
                        + "    area = next((a for a in win.screen.areas if a.type == 'VIEW_3D'), win.screen.areas[0])\n"
                        + "    reg = next((r for r in area.regions if r.type == 'WINDOW'), area.regions[0])\n"
                        + "    return win, area, reg\n"
                        + "def _on_ready():\n"
                        + "    try:\n"
                        + "        win, area, reg = _find_view()\n"
                        + "        with bpy.context.temp_override(window=win, area=area, region=reg):\n"
                        + "            bpy.ops.wm.redraw_timer(type='DRAW_WIN_SWAP', iterations=4)\n"
                        + "    except Exception:\n"
                        + "        pass\n"
                        + "    time.sleep(0.5)\n"
                        + "    print('BLENDER_GUI_READY', gpu.platform.renderer_get(), '|', gpu.platform.version_get(), flush=True)\n"
                        + "    try:\n"
                        + "        subprocess.run(['grim', '" + guiShotGuestPath + "'], timeout=10, check=False)\n"
                        + "    except Exception:\n"
                        + "        pass\n"
                        + "    bpy.app.timers.register(_quit_later, first_interval=5.0)\n"
                        + "    return None\n"
                        + "def _quit_later():\n"
                        + "    try:\n"
                        + "        win, area, reg = _find_view()\n"
                        + "        with bpy.context.temp_override(window=win, area=area, region=reg):\n"
                        + "            bpy.ops.wm.quit_blender()\n"
                        + "    except Exception:\n"
                        + "        bpy.ops.wm.quit_blender()\n"
                        + "    return None\n"
                        + "bpy.app.timers.register(_on_ready, first_interval=3.0)\n";
        stageGuestTextFile(guiScriptPath, guiScript);

        AtomicBoolean guiShotSaved = new AtomicBoolean(false);
        Thread guiShotThread = null;
        if (pullArtifacts) {
            guiShotThread = new Thread(() -> {
                SystemClock.sleep(16_000L);
                guiShotSaved.set(captureScreenshot(SHOT_BLENDER_GUI));
            }, "w04-09-blender-gui-shot");
            guiShotThread.start();
        }

        long guiStartMs = SystemClock.elapsedRealtime();
        W04GuestShell.CommandResult guiRes;
        try {
            guiRes = guestShell.run(
                    asDesktopUserWithGfx(softwareLlvmpipe,
                            "timeout 90 " + envPrefix + "blender --factory-startup " + backendFlag
                                    + "--python " + guiScriptPath + " 2>&1"),
                    105_000L);
        } finally {
            if (guiShotThread != null) {
                try {
                    guiShotThread.join(5_000L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        long coldStartMs = SystemClock.elapsedRealtime() - guiStartMs;
        if (pullArtifacts) {
            JSONObject grimShotInfo = inspectGuestPng(guiShotGuestPath);
            if (grimShotInfo.optBoolean("valid_png", false)) {
                boolean pulled = pullGuestBinaryToAppFiles(
                        guiShotGuestPath, SHOT_BLENDER_GUI, grimShotInfo.optString("sha256"));
                if (pulled) {
                    guiShotSaved.set(true);
                }
            }
        }
        String guiOut = sanitizeText(guiRes.output(), 2048);
        boolean guiReady = guiRes.completed() && guiRes.exitCode() == 0 && guiOut.contains("BLENDER_GUI_READY");

        // (ii) & (iii) Build Suzanne + Subsurf + Principled BSDF + Lights + Orbit/Zoom + Save + Render EEVEE & Cycles.
        stage = "blender_scene_and_render_" + modeLabel;
        String workflowScriptPath = workDir + "/step23_suzanne_workflow.py";
        String workflowScript =
                "import bmesh, bpy, gpu, json, math, os, time\n"
                        + "from mathutils import Euler, Vector\n"
                        + "WORK_DIR = '" + workDir + "'\n"
                        + "BLEND_PATH = os.path.join(WORK_DIR, 'suzanne_scene.blend')\n"
                        + "EEVEE_PNG = os.path.join(WORK_DIR, 'suzanne_eevee.png')\n"
                        + "CYCLES_PNG = os.path.join(WORK_DIR, 'suzanne_cycles_cpu.png')\n"
                        + "RESULT_JSON = os.path.join(WORK_DIR, 'workflow_metrics.json')\n"
                        + "metrics = {\n"
                        + "    'gpu_renderer': str(gpu.platform.renderer_get()),\n"
                        + "    'gpu_version': str(gpu.platform.version_get()),\n"
                        + "}\n"
                        + "def _find_view():\n"
                        + "    win = bpy.context.window_manager.windows[0]\n"
                        + "    view_area = next((a for a in win.screen.areas if a.type == 'VIEW_3D'), win.screen.areas[0])\n"
                        + "    view_region = next((r for r in view_area.regions if r.type == 'WINDOW'), view_area.regions[0])\n"
                        + "    return win, view_area, view_region\n"
                        + "def _run():\n"
                        + "    win = None\n"
                        + "    view_area = None\n"
                        + "    view_region = None\n"
                        + "    try:\n"
                        + "        win, view_area, view_region = _find_view()\n"
                        + "        scene = win.scene\n"
                        + "        view_layer = win.view_layer\n"
                        + "        for obj in list(bpy.data.objects):\n"
                        + "            if obj.type == 'MESH':\n"
                        + "                bpy.data.objects.remove(obj, do_unlink=True)\n"
                        + "        with bpy.context.temp_override(window=win, area=view_area, region=view_region):\n"
                        + "            bpy.ops.mesh.primitive_monkey_add(size=2.0, location=(0.0, 0.0, 0.0))\n"
                        + "        suzanne = bpy.data.objects.get('Suzanne') or view_layer.objects.active\n"
                        + "        if suzanne is None:\n"
                        + "            raise RuntimeError('Suzanne mesh was not created')\n"
                        + "        suzanne.name = 'OrchestellaSuzanne'\n"
                        + "        view_layer.objects.active = suzanne\n"
                        + "        suzanne.select_set(True)\n"
                        + "        mod = suzanne.modifiers.new(name='Subsurf', type='SUBSURF')\n"
                        + "        mod.levels = 2\n"
                        + "        mod.render_levels = 2\n"
                        + "        bm = bmesh.new()\n"
                        + "        bm.from_mesh(suzanne.data)\n"
                        + "        bm.faces.ensure_lookup_table()\n"
                        + "        if bm.faces:\n"
                        + "            ext = bmesh.ops.extrude_face_region(bm, geom=[bm.faces[0]])\n"
                        + "            ext_verts = [g for g in ext['geom'] if isinstance(g, bmesh.types.BMVert)]\n"
                        + "            bmesh.ops.translate(bm, verts=ext_verts, vec=(0.0, 0.0, 0.05))\n"
                        + "        bm.to_mesh(suzanne.data)\n"
                        + "        bm.free()\n"
                        + "        suzanne.data.update()\n"
                        + "        metrics['mesh_extrude_applied'] = True\n"
                        + "        with bpy.context.temp_override(window=win, area=view_area, region=view_region):\n"
                        + "            bpy.ops.object.shade_smooth()\n"
                        + "        mat = bpy.data.materials.new(name='OrchestellaMetallic')\n"
                        + "        mat.use_nodes = True\n"
                        + "        bsdf = mat.node_tree.nodes.get('Principled BSDF')\n"
                        + "        if bsdf is not None:\n"
                        + "            bsdf.inputs['Base Color'].default_value = (0.18, 0.56, 0.92, 1.0)\n"
                        + "            bsdf.inputs['Metallic'].default_value = 0.85\n"
                        + "            bsdf.inputs['Roughness'].default_value = 0.22\n"
                        + "        suzanne.data.materials.append(mat)\n"
                        + "        sun_data = bpy.data.lights.new(name='KeySun', type='SUN')\n"
                        + "        sun_data.energy = 3.0\n"
                        + "        sun_obj = bpy.data.objects.new(name='KeySun', object_data=sun_data)\n"
                        + "        sun_obj.location = (4.0, -3.0, 6.0)\n"
                        + "        sun_obj.rotation_euler = Euler((math.radians(35), math.radians(15), math.radians(25)), 'XYZ')\n"
                        + "        scene.collection.objects.link(sun_obj)\n"
                        + "        pt_data = bpy.data.lights.new(name='FillPoint', type='POINT')\n"
                        + "        pt_data.energy = 180.0\n"
                        + "        pt_obj = bpy.data.objects.new(name='FillPoint', object_data=pt_data)\n"
                        + "        pt_obj.location = (-3.5, -3.0, 2.5)\n"
                        + "        scene.collection.objects.link(pt_obj)\n"
                        + "        cam = scene.camera\n"
                        + "        if cam is None:\n"
                        + "            cam_data = bpy.data.cameras.new('MainCam')\n"
                        + "            cam = bpy.data.objects.new('MainCam', cam_data)\n"
                        + "            scene.collection.objects.link(cam)\n"
                        + "            scene.camera = cam\n"
                        + "        cam.location = (0.0, -4.5, 1.2)\n"
                        + "        direction = Vector((0.0, 0.0, 0.0)) - cam.location\n"
                        + "        cam.rotation_euler = direction.to_track_quat('-Z', 'Y').to_euler()\n"
                        + "        viewport_timings = {}\n"
                        + "        if view_area is not None and view_area.type == 'VIEW_3D' and view_region is not None:\n"
                        + "            space = view_area.spaces.active\n"
                        + "            r3d = space.region_3d\n"
                        + "            for mode in ('SOLID', 'MATERIAL'):\n"
                        + "                print('WF_STAGE: viewport_' + mode, flush=True)\n"
                        + "                try:\n"
                        + "                    space.shading.type = mode\n"
                        + "                    t_mode = time.monotonic()\n"
                        + "                    steps = 6\n"
                        + "                    for i in range(steps):\n"
                        + "                        r3d.view_rotation = Euler((math.radians(65), 0.0, math.radians(i * 30)), 'XYZ').to_quaternion()\n"
                        + "                        r3d.view_distance = 4.0 + (i % 3) * 0.6\n"
                        + "                        r3d.view_location = Vector((0.25 * math.sin(i), 0.0, 0.15 * math.cos(i)))\n"
                        + "                        with bpy.context.temp_override(window=win, area=view_area, region=view_region):\n"
                        + "                            bpy.ops.wm.redraw_timer(type='DRAW_WIN_SWAP', iterations=1)\n"
                        + "                    dt_ms = max(1.0, (time.monotonic() - t_mode) * 1000.0)\n"
                        + "                    viewport_timings[mode] = {\n"
                        + "                        'steps': steps,\n"
                        + "                        'total_ms': round(dt_ms, 2),\n"
                        + "                        'avg_frame_ms': round(dt_ms / steps, 2),\n"
                        + "                        'fps': round(steps / (dt_ms / 1000.0), 2),\n"
                        + "                    }\n"
                        + "                    print('WF_STAGE: viewport_' + mode + '_done', viewport_timings[mode], flush=True)\n"
                        + "                except Exception as vp_exc:\n"
                        + "                    viewport_timings[mode] = {'error': type(vp_exc).__name__}\n"
                        + "        metrics['viewport'] = viewport_timings\n"
                        + "        print('WF_STAGE: save_blend', flush=True)\n"
                        + "        with bpy.context.temp_override(window=win, area=view_area, region=view_region):\n"
                        + "            bpy.ops.wm.save_as_mainfile(filepath=BLEND_PATH)\n"
                        + "        scene.render.resolution_x = 640\n"
                        + "        scene.render.resolution_y = 360\n"
                        + "        scene.render.resolution_percentage = 100\n"
                        + "        scene.render.image_settings.file_format = 'PNG'\n"
                        + "        eevee_engine = None\n"
                        + "        eevee_ms = 0\n"
                        + "        for cand in ('BLENDER_EEVEE_NEXT', 'BLENDER_EEVEE'):\n"
                        + "            print('WF_STAGE: render_' + cand, flush=True)\n"
                        + "            try:\n"
                        + "                scene.render.engine = cand\n"
                        + "                if hasattr(scene, 'eevee') and hasattr(scene.eevee, 'taa_render_samples'):\n"
                        + "                    scene.eevee.taa_render_samples = 8\n"
                        + "                scene.render.filepath = EEVEE_PNG\n"
                        + "                t_r = time.monotonic()\n"
                        + "                with bpy.context.temp_override(window=win, area=view_area, region=view_region):\n"
                        + "                    bpy.ops.render.render(write_still=True)\n"
                        + "                eevee_ms = int((time.monotonic() - t_r) * 1000)\n"
                        + "                eevee_engine = cand\n"
                        + "                print('WF_STAGE: render_' + cand + '_done_ms', eevee_ms, flush=True)\n"
                        + "                break\n"
                        + "            except Exception:\n"
                        + "                continue\n"
                        + "        if eevee_engine is None:\n"
                        + "            raise RuntimeError('EEVEE render engine unavailable (refusing silent Workbench fallback)')\n"
                        + "        metrics['eevee_engine_used'] = eevee_engine\n"
                        + "        metrics['eevee_render_ms'] = eevee_ms\n"
                        + "        print('WF_STAGE: render_CYCLES', flush=True)\n"
                        + "        scene.render.engine = 'CYCLES'\n"
                        + "        scene.cycles.device = 'CPU'\n"
                        + "        scene.cycles.use_denoising = False\n"
                        + "        scene.cycles.samples = 8\n"
                        + "        scene.render.filepath = CYCLES_PNG\n"
                        + "        t_c = time.monotonic()\n"
                        + "        with bpy.context.temp_override(window=win, area=view_area, region=view_region):\n"
                        + "            bpy.ops.render.render(write_still=True)\n"
                        + "        metrics['cycles_render_ms'] = int((time.monotonic() - t_c) * 1000)\n"
                        + "        metrics['status'] = 'ok'\n"
                        + "    except Exception as exc:\n"
                        + "        metrics['status'] = 'error'\n"
                        + "        metrics['error'] = f'{type(exc).__name__}: {exc}'\n"
                        + "    with open(RESULT_JSON, 'w', encoding='utf-8') as fh:\n"
                        + "        json.dump(metrics, fh)\n"
                        + "    print('BLENDER_WORKFLOW_DONE', metrics.get('status'), flush=True)\n"
                        + "    try:\n"
                        + "        if win is not None and view_area is not None and view_region is not None:\n"
                        + "            with bpy.context.temp_override(window=win, area=view_area, region=view_region):\n"
                        + "                bpy.ops.wm.quit_blender()\n"
                        + "        else:\n"
                        + "            bpy.ops.wm.quit_blender()\n"
                        + "    except Exception:\n"
                        + "        bpy.ops.wm.quit_blender()\n"
                        + "    return None\n"
                        + "bpy.app.timers.register(_run, first_interval=1.5)\n";
        stageGuestTextFile(workflowScriptPath, workflowScript);

        W04GuestShell.CommandResult wfRes = guestShell.run(
                asDesktopUserWithGfx(softwareLlvmpipe,
                        "timeout 300 " + envPrefix + "blender --factory-startup " + backendFlag
                                + "--python " + workflowScriptPath + " 2>&1"),
                320_000L);
        W04GuestShell.CommandResult metricsCat = guestShell.run(
                "cat " + workDir + "/workflow_metrics.json 2>/dev/null || true", 10_000L);
        JSONObject wfMetrics = tryParseJsonObject(metricsCat.output());
        String rawWfOut = wfRes.output() == null ? "" : wfRes.output();
        String tailWfOut = rawWfOut.length() > 1400 ? rawWfOut.substring(rawWfOut.length() - 1400) : rawWfOut;
        String wfErrDetail = wfMetrics != null
                ? wfMetrics.optString("error", wfMetrics.optString("status", "unknown"))
                : ("rc=" + wfRes.exitCode() + " tail=" + sanitizeText(tailWfOut, 1400));
        require(wfRes.completed() && wfRes.exitCode() == 0
                        && wfMetrics != null && "ok".equals(wfMetrics.optString("status")),
                "blender_workflow_failed_" + modeLabel + "_" + wfErrDetail);

        JSONObject blendInfo = inspectGuestFile(workDir + "/suzanne_scene.blend");
        JSONObject eeveeInfo = inspectGuestPng(workDir + "/suzanne_eevee.png");
        JSONObject cyclesInfo = inspectGuestPng(workDir + "/suzanne_cycles_cpu.png");

        boolean eeveePulled = false;
        boolean cyclesPulled = false;
        if (pullArtifacts) {
            eeveePulled = pullGuestBinaryToAppFiles(
                    workDir + "/suzanne_eevee.png", SHOT_SUZANNE_EEVEE, eeveeInfo.optString("sha256"));
            cyclesPulled = pullGuestBinaryToAppFiles(
                    workDir + "/suzanne_cycles_cpu.png", SHOT_SUZANNE_CYCLES, cyclesInfo.optString("sha256"));
        }

        JSONObject workflowSummary = new JSONObject()
                .put("mode", modeLabel)
                .put("gui_cold_start_ms", coldStartMs)
                .put("gui_ready", guiReady)
                .put("gui_screenshot_saved", guiShotSaved.get())
                .put("gui_screenshot_file", SHOT_BLENDER_GUI)
                .put("workflow_exit_code", wfRes.exitCode())
                .put("metrics", wfMetrics)
                .put("blend_file", blendInfo)
                .put("eevee_render", eeveeInfo)
                .put("cycles_render", cyclesInfo)
                .put("eevee_pulled_to_app_files", eeveePulled)
                .put("cycles_pulled_to_app_files", cyclesPulled);

        // (iv) Persistence across full UML instance restart.
        if (runPersistence) {
            stage = "blender_persistence_restart";
            guestShell.run("sync", 10_000L);
            String preBlendSha = blendInfo.optString("sha256");
            String preEeveeSha = eeveeInfo.optString("sha256");
            String preCyclesSha = cyclesInfo.optString("sha256");
            require(!preBlendSha.isEmpty() && !preEeveeSha.isEmpty() && !preCyclesSha.isEmpty(),
                    "blender_pre_restart_hashes_missing");

            JSONObject stopEv = stopInstanceCleanly();
            JSONObject rebootEv = ensureDesktopReady(true);

            JSONObject postBlend = inspectGuestFile(workDir + "/suzanne_scene.blend");
            JSONObject postEevee = inspectGuestPng(workDir + "/suzanne_eevee.png");
            JSONObject postCycles = inspectGuestPng(workDir + "/suzanne_cycles_cpu.png");

            boolean hashesMatch = preBlendSha.equals(postBlend.optString("sha256"))
                    && preEeveeSha.equals(postEevee.optString("sha256"))
                    && preCyclesSha.equals(postCycles.optString("sha256"));
            require(hashesMatch, "blender_persistence_sha256_mismatch");

            W04GuestShell.CommandResult reopenRes = guestShell.run(
                    asDesktopUserWithGfx(true,
                            "timeout 60 env -u MESA_GL_VERSION_OVERRIDE -u MESA_GLES_VERSION_OVERRIDE "
                                    + "ORCHESTELLA_GPU_DISABLED=1 GALLIUM_DRIVER=llvmpipe "
                                    + "blender -b " + workDir + "/suzanne_scene.blend "
                                    + "--python-expr \"import bpy; print('REOPEN_OK', len(bpy.data.objects))\" 2>&1"),
                    75_000L);
            String reopenOut = sanitizeText(reopenRes.output(), 1024);
            boolean reopenOk = reopenRes.completed()
                    && reopenRes.exitCode() == 0
                    && reopenOut.contains("REOPEN_OK");
            require(reopenOk, "blender_reopen_failed");

            workflowSummary.put("persistence", new JSONObject()
                    .put("stop_before_reboot", stopEv)
                    .put("reboot_ready", rebootEv)
                    .put("blend_sha256_matched", preBlendSha.equals(postBlend.optString("sha256")))
                    .put("eevee_sha256_matched", preEeveeSha.equals(postEevee.optString("sha256")))
                    .put("cycles_sha256_matched", preCyclesSha.equals(postCycles.optString("sha256")))
                    .put("reopen_ok", reopenOk)
                    .put("reopen_output", reopenOut));
        }

        return workflowSummary;
    }

    // ------------------------------------------------------------------ 6. Phase 4: stress_fault

    private JSONObject runStressAndFaultPhase() throws Exception {
        stage = "stress_fault_prepare";
        ensureDesktopForegroundAndConnected();
        ensureGraphicsBenchPackages();

        long initialGpuPid = session.getGpuDaemonPid();
        require(initialGpuPid > 0L, "gpu_daemon_not_running_for_stress");
        require(session.umlGpuHostState() == UmlGpuBackendSupervisor.State.RUNNING,
                "gpu_host_state_not_running_" + session.umlGpuHostState());

        // 1. Sustained hardware 3D stress for stressSeconds, sampling every 30s.
        stage = "sustained_3d_stress";
        String stressLaunchCmd =
                "rm -f /tmp/w04-09-stress.stop /tmp/w04-09-stress.pid; "
                        + "( while [ ! -f /tmp/w04-09-stress.stop ]; do "
                        + "    env -u MESA_GL_VERSION_OVERRIDE -u MESA_GLES_VERSION_OVERRIDE "
                        + "    GALLIUM_DRIVER=zink VK_ICD_FILENAMES=/etc/orchestella/vulkan/orchestella_icd.json "
                        + "    glmark2-es2-wayland --size 800x600 --run-forever "
                        + "      -b build:use-vbo=true -b shading:shading=phong >/tmp/w04-09-stress.log 2>&1 "
                        + "    || env -u MESA_GL_VERSION_OVERRIDE -u MESA_GLES_VERSION_OVERRIDE "
                        + "       vkcube --wsi wayland --c 600 >/tmp/w04-09-stress.log 2>&1 "
                        + "    || sleep 1; "
                        + "  done ) >/dev/null 2>&1 & echo $! > /tmp/w04-09-stress.pid; cat /tmp/w04-09-stress.pid";
        W04GuestShell.CommandResult startStress = guestShell.run(
                asDesktopUserWithGfx(false, stressLaunchCmd), 15_000L);
        require(startStress.completed() && startStress.exitCode() == 0, "stress_client_launch_failed");

        JSONArray samples = new JSONArray();
        boolean gpuAliveThroughout = true;
        boolean oomDetected = false;
        long stressStartMs = SystemClock.elapsedRealtime();
        long stressEndMs = stressStartMs + (stressSeconds * 1000L);

        try {
            int sampleIndex = 0;
            while (true) {
                long nowMs = SystemClock.elapsedRealtime();
                int elapsedSec = (int) ((nowMs - stressStartMs) / 1000L);
                JSONObject sample = collectStressSample(elapsedSec, initialGpuPid);
                samples.put(sample);

                if (!sample.optBoolean("gpu_pid_alive", false)) {
                    gpuAliveThroughout = false;
                }
                if (sample.optBoolean("oom_detected", false)) {
                    oomDetected = true;
                }

                if (nowMs >= stressEndMs) {
                    break;
                }
                sampleIndex++;
                long nextSampleMs = Math.min(stressEndMs, stressStartMs + (sampleIndex * 30_000L));
                long sleepMs = nextSampleMs - SystemClock.elapsedRealtime();
                if (sleepMs > 0L) {
                    SystemClock.sleep(sleepMs);
                }
            }
        } finally {
            // Stop stress client cleanly before fault injection.
            guestShell.run(
                    "touch /tmp/w04-09-stress.stop; "
                            + "if [ -f /tmp/w04-09-stress.pid ]; then kill $(cat /tmp/w04-09-stress.pid) 2>/dev/null || true; fi; "
                            + "pkill -f glmark2-es2-wayland 2>/dev/null || true; "
                            + "pkill -f vkcube 2>/dev/null || true; "
                            + "rm -f /tmp/w04-09-stress.pid /tmp/w04-09-stress.stop",
                    15_000L);
            SystemClock.sleep(1_000L);
        }

        require(gpuAliveThroughout, "gpu_daemon_died_during_stress");
        require(!oomDetected, "oom_detected_during_stress");

        // 2. Fault Injection: SIGKILL GPU host daemon.
        stage = "gpu_fault_injection_sigkill";
        long preKillGpuPid = session.getGpuDaemonPid();
        String preKillState = session.umlGpuHostState().name();
        JSONObject preKillVerdict = serializeVerdict(session.umlGpuRuntimeVerdict());
        require(preKillGpuPid > 0L, "pre_kill_gpu_pid_missing");

        long killStartMs = SystemClock.elapsedRealtime();
        Process.sendSignal((int) preKillGpuPid, Process.SIGNAL_KILL);

        boolean transitionedToFallback = until(
                () -> session.umlGpuHostState() == UmlGpuBackendSupervisor.State.FALLBACK,
                FAULT_FALLBACK_TIMEOUT_MS);
        long fallbackTransitionMs = SystemClock.elapsedRealtime() - killStartMs;
        require(transitionedToFallback, "gpu_fallback_state_timeout");

        UmlGpuCapabilityEvaluator.RuntimeVerdict postKillVerdictObj = session.umlGpuRuntimeVerdict();
        require(postKillVerdictObj != null
                        && postKillVerdictObj.state() == UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK,
                "gpu_runtime_verdict_not_fallback");

        // Verify terminal W04GuestShell still responds after SIGKILL.
        W04GuestShell.CommandResult aliveCheck = guestShell.run("echo ALIVE_AFTER_GPU_KILL", 10_000L);
        boolean terminalAlive = aliveCheck.completed()
                && aliveCheck.exitCode() == 0
                && aliveCheck.output().contains("ALIVE_AFTER_GPU_KILL");
        require(terminalAlive, "terminal_unresponsive_after_gpu_kill");

        // Wait briefly for DesktopActivity HUD to render degraded fallback copy and screenshot it.
        AtomicReference<String> postKillHudRef = new AtomicReference<>("");
        until(() -> {
            String text = readHudText();
            postKillHudRef.set(text);
            return text.contains("2D") && !text.contains("Vulkan/Zink");
        }, 3_000L);
        boolean hudFallbackShotSaved = captureScreenshot(SHOT_HUD_FALLBACK);

        JSONObject faultInjectionJson = new JSONObject()
                .put("pre_kill_gpu_pid", preKillGpuPid)
                .put("pre_kill_state", preKillState)
                .put("pre_kill_verdict", preKillVerdict)
                .put("fallback_transition_ms", fallbackTransitionMs)
                .put("post_kill_gpu_pid", session.getGpuDaemonPid())
                .put("post_kill_state", session.umlGpuHostState().name())
                .put("post_kill_verdict", serializeVerdict(postKillVerdictObj))
                .put("app_alive_after_kill", true)
                .put("terminal_alive_after_kill", terminalAlive)
                .put("post_kill_hud_text", sanitizeText(postKillHudRef.get(), 512))
                .put("hud_fallback_screenshot_saved", hudFallbackShotSaved)
                .put("hud_fallback_screenshot_file", SHOT_HUD_FALLBACK);

        // 3. Recovery: clean stop + relaunch + verify fresh GPU daemon PID & vulkaninfo.
        stage = "gpu_fault_recovery";
        JSONObject preRecoveryStop = stopInstanceCleanly();
        JSONObject recoveryBoot = ensureDesktopReady(true);
        long newGpuPid = session.getGpuDaemonPid();
        UmlGpuBackendSupervisor.State recoveredState = session.umlGpuHostState();
        require(newGpuPid > 0L && newGpuPid != preKillGpuPid, "gpu_recovery_pid_invalid");
        require(recoveredState == UmlGpuBackendSupervisor.State.RUNNING, "gpu_recovery_state_not_running");

        W04GuestShell.CommandResult recVk = guestShell.run(
                asDesktopUserWithGfx(false, "timeout 30 vulkaninfo --summary 2>&1"),
                35_000L);
        String recVkRaw = sanitizeText(recVk.output(), 2048);
        String recVkDeviceName = extractFirstGroup(recVkRaw, Pattern.compile("deviceName\\s*=\\s*([^\\n]+)"));
        boolean recVkOk = recVk.completed()
                && recVk.exitCode() == 0
                && !recVkDeviceName.isEmpty()
                && !UmlGpuCapabilityEvaluator.isSoftwareRendererToken(recVkDeviceName);
        require(recVkOk, "gpu_recovery_vulkaninfo_failed");

        JSONObject recoveryJson = new JSONObject()
                .put("stop_before_recovery", preRecoveryStop)
                .put("recovery_boot", recoveryBoot)
                .put("new_gpu_pid", newGpuPid)
                .put("pid_changed", newGpuPid != preKillGpuPid)
                .put("recovered_host_state", recoveredState.name())
                .put("recovered_verdict", serializeVerdict(session.umlGpuRuntimeVerdict()))
                .put("vulkaninfo_ok", recVkOk)
                .put("vulkaninfo_device_name", recVkDeviceName);

        // 4. Final clean shutdown & verify stopEvidence.residualProcessCount == 0.
        stage = "stress_fault_clean_shutdown";
        JSONObject finalStop = stopInstanceCleanly();
        require(finalStop.optInt("gpu_residual_process_count", -1) == 0, "gpu_residual_process_nonzero");

        return new JSONObject()
                .put("stress_seconds", stressSeconds)
                .put("initial_gpu_pid", initialGpuPid)
                .put("gpu_alive_throughout_stress", gpuAliveThroughout)
                .put("oom_detected", oomDetected)
                .put("samples", samples)
                .put("fault_injection", faultInjectionJson)
                .put("recovery", recoveryJson)
                .put("clean_shutdown", finalStop);
    }

    private JSONObject collectStressSample(int elapsedSec, long gpuPid) throws Exception {
        Debug.MemoryInfo memInfo = new Debug.MemoryInfo();
        Debug.getMemoryInfo(memInfo);
        long appPssKb = memInfo.getTotalPss();
        if (appPssKb <= 0L) {
            appPssKb = Math.max(0L, Debug.getPss());
        }

        Path gpuProcDir = Paths.get("/proc", Long.toString(gpuPid));
        boolean gpuAlive = session.getGpuDaemonPid() == gpuPid && Files.isDirectory(gpuProcDir);
        long gpuPssKb = gpuAlive ? readSmapsRollupPssKb(gpuProcDir.resolve("smaps_rollup")) : -1L;
        long gpuRssKb = gpuAlive ? readVmRssKb(gpuProcDir.resolve("status")) : -1L;

        long[] umlMem = sumUmlMemKb();
        long umlPssKb = umlMem[0];
        long umlRssKb = umlMem[1];
        ThermalReading thermal = readAndroidThermalZones();

        long guestMemAvailKb = -1L;
        boolean oomDetected = false;
        try {
            W04GuestShell.CommandResult gm = guestShell.run(
                    "awk '/^MemAvailable:/ {print $2}' /proc/meminfo 2>/dev/null || echo -1", 10_000L);
            if (gm.completed() && gm.output() != null) {
                guestMemAvailKb = parseLongSafe(gm.output().trim(), -1L);
            }
            W04GuestShell.CommandResult oomCheck = guestShell.run(
                    "dmesg 2>/dev/null | grep -E 'Out of memory|Killed process' | tail -n 1 || true",
                    10_000L);
            if (oomCheck.completed() && oomCheck.output() != null
                    && !oomCheck.output().trim().isEmpty()) {
                oomDetected = true;
            }
        } catch (Exception ignored) {
            // Best-effort guest telemetry.
        }

        return new JSONObject()
                .put("elapsed_s", elapsedSec)
                .put("thermal_max_c", thermal.maxC)
                .put("thermal_avg_c", thermal.avgC)
                .put("thermal_zone_count", thermal.zoneCount)
                .put("app_pss_kb", appPssKb)
                .put("gpu_daemon_pss_kb", gpuPssKb)
                .put("gpu_daemon_rss_kb", gpuRssKb)
                .put("uml_pss_kb", umlPssKb)
                .put("uml_rss_kb", umlRssKb)
                .put("guest_mem_available_kb", guestMemAvailKb)
                .put("gpu_pid_alive", gpuAlive)
                .put("oom_detected", oomDetected);
    }

    // ------------------------------------------------------------------ 7. Clean Stop

    private JSONObject stopInstanceCleanly() throws Exception {
        stage = "stop_instance";
        long startMs = SystemClock.elapsedRealtime();
        DesktopActivity desktop = activities.desktop;
        if (desktop != null && !desktop.isFinishing() && !desktop.isDestroyed()) {
            onUi(desktop::finish);
            SystemClock.sleep(300L);
        }
        ExecutionSession live = instanceId != null ? ExecutionSessionRegistry.get(instanceId) : session;
        UmlGpuBackendSupervisor gpuSup = (live instanceof UmlInstanceLauncher.Session uml)
                ? uml.gpuSupervisorForTest()
                : (session != null ? session.gpuSupervisorForTest() : null);

        boolean forced = false;
        if (live != null) {
            try {
                TerminalActivity.requestInstancePower(instanceId, live, false);
            } catch (IOException ignored) {
                // Fall back to force stop below if graceful stop does not settle.
            }
            if (!until(() -> ExecutionSessionRegistry.get(instanceId) != live, 15_000L)) {
                forced = true;
                TerminalActivity.requestInstancePower(instanceId, live, true);
                await(() -> ExecutionSessionRegistry.get(instanceId) != live, 15_000L, "runtime_stop");
            }
        }
        session = null;
        holder = null;
        guestShell = null;

        int gpuResidual = gpuSup != null ? gpuSup.residualProcessCount() : 0;
        UmlGpuBackendSupervisor.StopEvidence stopEv = gpuSup != null ? gpuSup.lastStopEvidence() : null;
        JSONObject out = new JSONObject()
                .put("stopped", true)
                .put("forced", forced)
                .put("stop_elapsed_ms", SystemClock.elapsedRealtime() - startMs)
                .put("gpu_residual_process_count", gpuResidual);
        if (stopEv != null) {
            out.put("gpu_stop_result", stopEv.result().name())
                    .put("gpu_stop_stage", stopEv.stage())
                    .put("gpu_stop_reaped", stopEv.reaped())
                    .put("gpu_stop_endpoint_cleaned", stopEv.endpointCleaned())
                    .put("gpu_stop_evidence_residual_count", stopEv.residualProcessCount());
        }
        return out;
    }

    // ------------------------------------------------------------------ 8. Guest Sync & File Helpers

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

    private boolean syncPackagedGraphicsProfileIfStale() throws Exception {
        boolean anyUpdated = false;
        // 1. Upgrade /usr/lib/orchestella/setup-creds.sh on reused persistent ext4 roots (0.6.x -> 0.7.0)
        //    so GPU creds, Guest Vulkan ICD, and hostfs bulk mount are staged on boot and right now.
        byte[] credsBytes = UmlPersistentGuestScripts.debianCredsSetupScript()
                .getBytes(StandardCharsets.UTF_8);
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
        // If GPU host daemon is running and /run/orchestella/gpu.probe.json or Guest ICD is missing,
        // execute the upgraded setup-creds.sh immediately against the live boot-creds hostfs.
        if (credsUpdated || (session != null
                && session.umlGpuHostState() == UmlGpuBackendSupervisor.State.RUNNING)) {
            W04GuestShell.CommandResult checkGpu = guestShell.run(
                    "[ -r /run/orchestella/gpu.probe.json ] && [ -r /etc/orchestella/vulkan/orchestella_icd.json ] && [ -r /usr/local/lib/orchestella/libvulkan_orchestella.so ] && echo OK || echo MISSING",
                    10_000L);
            if (credsUpdated || !checkGpu.completed() || checkGpu.output() == null || !checkGpu.output().contains("OK")) {
                guestShell.run("/usr/lib/orchestella/setup-creds.sh >/dev/null 2>&1 || true", 20_000L);
                anyUpdated = true;
            }
        }

        // 2. Sync /etc/profile.d/10-orchestella-graphics.sh from APK assets.
        byte[] content;
        try (InputStream in = target.getAssets().open("shell/10-orchestella-graphics.sh")) {
            content = readAllBytes(in);
        } catch (IOException absent) {
            return anyUpdated;
        }
        String expectedSha = W04ProcSampler.sha256Hex(content);
        W04GuestShell.CommandResult cur = guestShell.run(
                "sha256sum /etc/profile.d/10-orchestella-graphics.sh 2>/dev/null | awk '{print $1}' || true",
                10_000L);
        String actualSha = cur.completed() && cur.output() != null ? cur.output().trim() : "";
        if (!expectedSha.equalsIgnoreCase(actualSha)) {
            stageGuestBinaryFile("/etc/profile.d/10-orchestella-graphics.sh", content, "0755", expectedSha);
            guestShell.run(
                    "mkdir -p /etc/orchestella/shell && cp -f /etc/profile.d/10-orchestella-graphics.sh /etc/orchestella/shell/10-orchestella-graphics.sh",
                    10_000L);
            anyUpdated = true;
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
        stageGuestBinaryFile(destPath, bytes, modeOctal, expectedSha, "/tmp/.w0409_stage.b64");
    }

    private void stageGuestBinaryFile(String destPath, byte[] bytes, String modeOctal, String expectedSha,
            String stagingPath) throws Exception {
        String staging = W04GuestShell.shellQuote(stagingPath);
        String b64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
        String parentDir = destPath.substring(0, Math.max(1, destPath.lastIndexOf('/')));
        W04GuestShell.CommandResult initTmp = guestShell.run(
                "mkdir -p " + W04GuestShell.shellQuote(parentDir)
                        + " && rm -f " + staging + " && : > " + staging,
                10_000L);
        require(initTmp.completed() && initTmp.exitCode() == 0, "stage_init_failed");
        final int chunkSize = 1500;
        for (int off = 0; off < b64.length(); off += chunkSize) {
            String chunk = b64.substring(off, Math.min(b64.length(), off + chunkSize));
            W04GuestShell.CommandResult appendRes = guestShell.run(
                    "printf '%s' '" + chunk + "' >> " + staging, 10_000L);
            require(appendRes.completed() && appendRes.exitCode() == 0, "stage_chunk_failed");
        }
        String next = destPath + ".next";
        W04GuestShell.CommandResult installRes = guestShell.run(
                "base64 -d " + staging + " > " + W04GuestShell.shellQuote(next)
                        + " && chmod " + modeOctal + " " + W04GuestShell.shellQuote(next)
                        + " && mv -f " + W04GuestShell.shellQuote(next) + " " + W04GuestShell.shellQuote(destPath)
                        + " && rm -f " + staging
                        + " && sha256sum " + W04GuestShell.shellQuote(destPath) + " | awk '{print $1}'",
                15_000L);
        require(installRes.completed() && installRes.exitCode() == 0, "stage_install_failed");
        String actualHash = installRes.output() == null ? "" : installRes.output().trim();
        require(expectedSha.equalsIgnoreCase(actualHash), "stage_hash_mismatch");
    }

    private JSONObject inspectGuestFile(String guestPath) throws Exception {
        W04GuestShell.CommandResult res = guestShell.run(
                "if [ -f " + W04GuestShell.shellQuote(guestPath) + " ]; then "
                        + "printf '%s %s\\n' \"$(stat -c %s " + W04GuestShell.shellQuote(guestPath) + ")\" "
                        + "\"$(sha256sum " + W04GuestShell.shellQuote(guestPath) + " | awk '{print $1}')\"; "
                        + "else echo MISSING; fi",
                15_000L);
        String out = res.completed() ? res.output().trim() : "MISSING";
        if (out.equals("MISSING") || out.isEmpty()) {
            return new JSONObject().put("exists", false);
        }
        String[] parts = out.split("\\s+");
        long sizeBytes = parts.length >= 1 ? parseLongSafe(parts[0], 0L) : 0L;
        String sha = parts.length >= 2 ? parts[1].toLowerCase(Locale.ROOT) : "";
        return new JSONObject()
                .put("exists", sizeBytes > 0L && sha.matches("[0-9a-f]{64}"))
                .put("size_bytes", sizeBytes)
                .put("sha256", sha);
    }

    private JSONObject inspectGuestPng(String guestPath) throws Exception {
        JSONObject info = inspectGuestFile(guestPath);
        if (!info.optBoolean("exists", false)) {
            return info;
        }
        W04GuestShell.CommandResult dimRes = guestShell.run(
                "python3 -c \"import struct; d=open(" + W04GuestShell.shellQuote(guestPath)
                        + ",'rb').read(24); print(*struct.unpack('>II', d[16:24])) if d[:8]==b'\\x89PNG\\r\\n\\x1a\\n' else print('0 0')\" 2>/dev/null || echo '0 0'",
                10_000L);
        int width = 0;
        int height = 0;
        if (dimRes.completed() && dimRes.output() != null) {
            String[] dims = dimRes.output().trim().split("\\s+");
            if (dims.length >= 2) {
                width = parseIntSafe(dims[0], 0);
                height = parseIntSafe(dims[1], 0);
            }
        }
        info.put("width", width).put("height", height);
        return info;
    }

    private boolean pullGuestBinaryToAppFiles(String guestPath, String appFileName, String expectedSha) {
        try {
            W04GuestShell.CommandResult res = guestShell.run(
                    "base64 -w 0 " + W04GuestShell.shellQuote(guestPath) + " 2>/dev/null || base64 "
                            + W04GuestShell.shellQuote(guestPath) + " | tr -d '\\r\\n'",
                    60_000L);
            if (!res.completed() || res.exitCode() != 0 || res.output() == null || res.output().isBlank()) {
                return false;
            }
            String compactB64 = res.output().replaceAll("\\s+", "");
            byte[] decoded = Base64.decode(compactB64, Base64.DEFAULT);
            if (decoded.length < PNG_MAGIC.length) {
                return false;
            }
            for (int i = 0; i < PNG_MAGIC.length; i++) {
                if (decoded[i] != PNG_MAGIC[i]) {
                    return false;
                }
            }
            String actualSha = W04ProcSampler.sha256Hex(decoded);
            if (expectedSha != null && !expectedSha.isEmpty() && !expectedSha.equalsIgnoreCase(actualSha)) {
                return false;
            }
            Path dst = target.getFilesDir().toPath().resolve(appFileName);
            Path tmp = target.getFilesDir().toPath().resolve(appFileName + ".tmp");
            Files.write(tmp, decoded);
            Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (Exception ignored) {
            return false;
        }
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

    // ------------------------------------------------------------------ 9. Desktop & UI Helpers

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

    private boolean captureScreenshot(String fileName) {
        try {
            File capFile = new File(target.getFilesDir(), fileName);
            return device.takeScreenshot(capFile) && capFile.isFile() && capFile.length() > 0L;
        } catch (Exception ignored) {
            return false;
        }
    }

    private JSONObject queryDesktopStatus(BridgeClient bridge) throws IOException, JSONException, ProbeFailure {
        BridgeClient.Result res = bridge.feature("STATUS", "desktop-labwc");
        require(res.accepted(), "desktop_status_rejected_" + res.responseKind());
        return new JSONObject(res.payload());
    }

    private void requireWaylandOnly() throws Exception {
        W04GuestShell.CommandResult check = guestShell.run(asDesktopUserWithGfx(false,
                "test -z \"${DISPLAY:-}\" && test -S \"$XDG_RUNTIME_DIR/$WAYLAND_DISPLAY\" || exit 1; "
                        + "rc=0; pgrep -x 'Xwayland|Xorg|Xvfb' >/dev/null 2>&1 || rc=$?; test \"$rc\" = 1"), 5000);
        require(check.completed() && check.exitCode() == 0, "window_requires_native_wayland");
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
        sb.append("unset DISPLAY XAUTHORITY; export EGL_PLATFORM=wayland GDK_BACKEND=wayland "
                + "QT_QPA_PLATFORM=wayland SDL_VIDEODRIVER=wayland; ");
        sb.append(innerCommand);
        return W04GuestShell.asDesktopUser(sb.toString());
    }

    // ------------------------------------------------------------------ 10. Host Resource & Thermal Sampling

    private record ProcSample(
            long timestampNs,
            long appTicks,
            long gpuTicks,
            long umlTicks,
            long appPssKb,
            long gpuPssKb,
            long gpuRssKb,
            long umlPssKb,
            long umlRssKb) {}

    private record ThermalReading(double maxC, double avgC, int zoneCount) {}

    private static ProcSample sampleHostProcs(long gpuPid) {
        long nowNs = System.nanoTime();
        long appTicks = Math.max(0L, readProcCpuTicks(Paths.get("/proc/self/stat")));
        long gpuTicks = gpuPid > 0L ? Math.max(0L, readProcCpuTicks(Paths.get("/proc", Long.toString(gpuPid), "stat"))) : 0L;
        long umlTicks = 0L;
        long umlPssKb = 0L;
        long umlRssKb = 0L;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(Paths.get("/proc"))) {
            for (Path pidDir : entries) {
                String name = pidDir.getFileName().toString();
                if (!isNumericPid(name)) continue;
                String cmdline = readCmdline(pidDir);
                if (cmdline == null || !matchesUmlProcess(cmdline)) continue;
                long ticks = readProcCpuTicks(pidDir.resolve("stat"));
                if (ticks > 0L) umlTicks += ticks;
                long pss = readSmapsRollupPssKb(pidDir.resolve("smaps_rollup"));
                if (pss > 0L) umlPssKb += pss;
                long rss = readVmRssKb(pidDir.resolve("status"));
                if (rss > 0L) umlRssKb += rss;
            }
        } catch (IOException | SecurityException ignored) {
            // Best-effort /proc scan.
        }
        Debug.MemoryInfo memInfo = new Debug.MemoryInfo();
        Debug.getMemoryInfo(memInfo);
        long appPssKb = memInfo.getTotalPss();
        if (appPssKb <= 0L) appPssKb = Math.max(0L, Debug.getPss());
        long gpuPssKb = gpuPid > 0L ? readSmapsRollupPssKb(Paths.get("/proc", Long.toString(gpuPid), "smaps_rollup")) : -1L;
        long gpuRssKb = gpuPid > 0L ? readVmRssKb(Paths.get("/proc", Long.toString(gpuPid), "status")) : -1L;
        return new ProcSample(nowNs, appTicks, gpuTicks, umlTicks, appPssKb, gpuPssKb, gpuRssKb, umlPssKb, umlRssKb);
    }

    private static JSONObject diffHostProcs(ProcSample before, ProcSample after) throws JSONException {
        long elapsedNs = Math.max(1L, after.timestampNs() - before.timestampNs());
        double elapsedSec = elapsedNs / 1_000_000_000.0;
        long clkTck = resolveClockTicksPerSecond();
        double appCpu = (Math.max(0L, after.appTicks() - before.appTicks()) / (double) clkTck) / elapsedSec * 100.0;
        double gpuCpu = (Math.max(0L, after.gpuTicks() - before.gpuTicks()) / (double) clkTck) / elapsedSec * 100.0;
        double umlCpu = (Math.max(0L, after.umlTicks() - before.umlTicks()) / (double) clkTck) / elapsedSec * 100.0;
        return new JSONObject()
                .put("wall_ms", elapsedNs / 1_000_000L)
                .put("app_cpu_pct", W04ProcSampler.round2(appCpu))
                .put("gpu_daemon_cpu_pct", W04ProcSampler.round2(gpuCpu))
                .put("uml_cpu_pct", W04ProcSampler.round2(umlCpu))
                .put("app_pss_kb", after.appPssKb())
                .put("gpu_daemon_pss_kb", after.gpuPssKb())
                .put("gpu_daemon_rss_kb", after.gpuRssKb())
                .put("uml_pss_kb", after.umlPssKb())
                .put("uml_rss_kb", after.umlRssKb());
    }

    private static long[] sumUmlMemKb() {
        long totalPss = 0L;
        long totalRss = 0L;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(Paths.get("/proc"))) {
            for (Path pidDir : entries) {
                String name = pidDir.getFileName().toString();
                if (!isNumericPid(name)) continue;
                String cmdline = readCmdline(pidDir);
                if (cmdline == null || !matchesUmlProcess(cmdline)) continue;
                long pss = readSmapsRollupPssKb(pidDir.resolve("smaps_rollup"));
                if (pss > 0L) totalPss += pss;
                long rss = readVmRssKb(pidDir.resolve("status"));
                if (rss > 0L) totalRss += rss;
            }
        } catch (IOException | SecurityException ignored) {
            // Best-effort /proc scan.
        }
        return new long[] {totalPss, totalRss};
    }

    private static ThermalReading readAndroidThermalZones() {
        double maxC = -1.0;
        double sumC = 0.0;
        int count = 0;
        Path thermalDir = Paths.get("/sys/class/thermal");
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(thermalDir, "thermal_zone*")) {
            for (Path zone : entries) {
                Path tempFile = zone.resolve("temp");
                if (!Files.isReadable(tempFile)) continue;
                try {
                    String raw = new String(Files.readAllBytes(tempFile), StandardCharsets.US_ASCII).trim();
                    long val = Long.parseLong(raw);
                    double c = Math.abs(val) > 1000L ? (val / 1000.0) : (double) val;
                    if (c > 0.0 && c < 130.0) {
                        if (c > maxC) maxC = c;
                        sumC += c;
                        count++;
                    }
                } catch (Exception ignored) {
                    // Skip unreadable or non-numeric thermal zone.
                }
            }
        } catch (IOException | SecurityException ignored) {
            // SELinux may restrict thermal sysfs on some builds.
        }
        if (count == 0) {
            return new ThermalReading(-1.0, -1.0, 0);
        }
        return new ThermalReading(
                W04ProcSampler.round2(maxC),
                W04ProcSampler.round2(sumC / count),
                count);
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

    private static long readVmRssKb(Path statusPath) {
        try {
            for (String line : Files.readAllLines(statusPath, StandardCharsets.UTF_8)) {
                if (line.startsWith("VmRSS:")) return parseProcKb(line);
            }
        } catch (IOException | SecurityException ignored) {
            // Process exited or restricted.
        }
        return -1L;
    }

    private static long readSmapsRollupPssKb(Path rollupPath) {
        try {
            for (String line : Files.readAllLines(rollupPath, StandardCharsets.UTF_8)) {
                if (line.startsWith("Pss:")) return parseProcKb(line);
            }
        } catch (IOException | SecurityException ignored) {
            // smaps_rollup may be restricted.
        }
        return -1L;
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

    private static long parseProcKb(String statusLine) {
        int colon = statusLine.indexOf(':');
        if (colon < 0) return -1L;
        int start = -1;
        int end = -1;
        for (int i = colon + 1; i < statusLine.length(); i++) {
            char c = statusLine.charAt(i);
            if (c >= '0' && c <= '9') {
                if (start < 0) start = i;
                end = i + 1;
            } else if (start >= 0) {
                break;
            }
        }
        if (start < 0) return -1L;
        return parseLongSafe(statusLine.substring(start, end), -1L);
    }

    // ------------------------------------------------------------------ 11. Sanitization & Parsing Helpers

    private JSONObject serializeVerdict(UmlGpuCapabilityEvaluator.RuntimeVerdict verdict) throws JSONException {
        JSONObject obj = new JSONObject();
        if (verdict == null) {
            return obj.put("present", false);
        }
        return obj.put("present", true)
                .put("state", verdict.state().name())
                .put("hardware_accelerated", verdict.hardwareAccelerated())
                .put("tier", verdict.tier().wireValue())
                .put("productivity_gl43_or_vk12_ready", verdict.productivityGl43OrVk12Ready())
                .put("renderer", sanitizeText(verdict.renderer(), 256))
                .put("gl_version", sanitizeText(verdict.glVersion(), 128))
                .put("vk_api_version", sanitizeText(verdict.vkApiVersion(), 64))
                .put("fallback_reason", sanitizeText(verdict.fallbackReason(), 128))
                .put("status_badge_text", sanitizeText(verdict.statusBadgeText(), 128));
    }

    private JSONObject sanitizeDisplayStatus(JSONObject raw) throws JSONException {
        JSONObject clean = new JSONObject();
        if (raw == null) return clean;
        String[] keepKeys = {
            "state", "renderer", "compositor_renderer", "graphics_backend",
            "hardware_accelerated", "gl_version", "vk_api_version",
            "fallback_reason", "blender_gl43_supported", "blender_vk12_supported",
            "generation", "capture_generation", "capture_width", "capture_height",
            "labwc_pid", "wayvnc_pid", "installed"
        };
        for (String key : keepKeys) {
            if (raw.has(key) && !raw.isNull(key)) {
                Object val = raw.opt(key);
                if (val instanceof String s) {
                    clean.put(key, sanitizeText(s, 256));
                } else {
                    clean.put(key, val);
                }
            }
        }
        return clean;
    }

    private JSONObject parseEnvLines(String output) throws JSONException {
        JSONObject env = new JSONObject();
        if (output == null) return env;
        for (String line : output.split("\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String k = line.substring(0, eq).trim();
            String v = line.substring(eq + 1).trim();
            if (k.toUpperCase(Locale.ROOT).endsWith("_TOKEN") || k.toUpperCase(Locale.ROOT).contains("SECRET")) {
                continue;
            }
            env.put(k, sanitizeText(v, 256));
        }
        return env;
    }

    private JSONObject parseKeyValueLines(String output) throws JSONException {
        JSONObject map = new JSONObject();
        if (output == null) return map;
        for (String line : output.split("\n")) {
            String trimmed = line.trim();
            int eq = trimmed.indexOf('=');
            if (eq > 0 && eq < trimmed.length() - 1) {
                map.put(trimmed.substring(0, eq), sanitizeText(trimmed.substring(eq + 1), 128));
            }
        }
        return map;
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
        // Redact IPv4 addresses except local loopback 127.0.0.1 and UML virtual gateway 10.0.2.2.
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
            return s.substring(0, maxChars) + "\n...[truncated]";
        }
        return s;
    }

    private static String summarizeBlenderBlockReason(String zinkOut, String vkOut) {
        List<String> reasons = new ArrayList<>();
        if (zinkOut.contains("OpenGL") && (zinkOut.contains("4.3") || zinkOut.contains("unsupported"))) {
            reasons.add("zink_opengl_below_4_3");
        }
        if (vkOut.contains("Vulkan") || vkOut.contains("1.2") || vkOut.contains("multiViewport")
                || vkOut.contains("unsupported") || vkOut.contains("Error")) {
            reasons.add("vulkan_below_1_2_or_missing_features");
        }
        if (reasons.isEmpty()) {
            reasons.add("host_tier2_blender_requirements_unmet");
        }
        return String.join(",", reasons);
    }

    private static String extractFirstGroup(String text, Pattern pattern) {
        if (text == null || text.isEmpty()) return "";
        Matcher m = pattern.matcher(text);
        return m.find() ? m.group(1).trim() : "";
    }

    private static JSONObject tryParseJsonObject(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            String trimmed = raw.trim();
            int start = trimmed.indexOf('{');
            int end = trimmed.lastIndexOf('}');
            if (start < 0 || end <= start) return null;
            return new JSONObject(trimmed.substring(start, end + 1));
        } catch (JSONException ignored) {
            return null;
        }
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

    private void persistResult(JSONObject payload) throws IOException, JSONException {
        File dir = target.getFilesDir();
        Path dst = dir.toPath().resolve(RESULT_FILE_NAME);
        Path tmp = dir.toPath().resolve(RESULT_FILE_NAME + ".tmp");
        Files.write(tmp, (payload.toString(2) + "\n").getBytes(StandardCharsets.UTF_8));
        Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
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

    private static int parseIntSafe(String raw, int fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Integer.parseInt(raw.trim());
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

    private static double parseDoubleSafe(String raw) {
        try {
            return W04ProcSampler.round2(Double.parseDouble(raw.trim()));
        } catch (NumberFormatException ignored) {
            return 0.0;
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
