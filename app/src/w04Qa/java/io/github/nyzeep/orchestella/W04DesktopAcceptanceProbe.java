package io.github.nyzeep.orchestella;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.view.Display;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;
import androidx.test.uiautomator.Until;
import io.github.nyzeep.orchestella.audio.LowLatencyAudioPlayer;
import io.github.nyzeep.orchestella.clipboard.ClipboardBridgeManager;
import io.github.nyzeep.orchestella.compat.VulkanPlot;
import io.github.nyzeep.orchestella.compat.VulkanSeries;
import io.github.nyzeep.orchestella.runtime.contract.AudioStreamContract;
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.runtime.contract.PointerEvent;
import io.github.nyzeep.orchestella.runtime.engineuml.GuestFeatureBundleExtractor;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlKernelPayloadContract;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Isolated QA acceptance instrumentation for Wave 04 real-device UML GUI desktop verification
 * in {@code io.github.nyzeep.orchestella.qa.w04}.
 *
 * <p>Drives strictly real UI, Bridge v1, Wayland/labwc/wayvnc RFB, IME, clipboard, resize,
 * dual-mode navigation, and PulseAudio PCM paths without faking results or GPU claims.
 * Never logs or serializes {@code bridgeToken} or clipboard plaintext.
 */
public final class W04DesktopAcceptanceProbe extends Instrumentation {
    private static final String TAG = "W04DesktopProbe";
    private static final String QA_PACKAGE = "io.github.nyzeep.orchestella.qa.w04";
    private static final String SCHEMA = "orchestella-w04-desktop-probe-v1";
    private static final String RESULT_FILE_NAME = "w04-probe-result.json";
    private static final String READY_SCREENCAP_FILE_NAME = "w04-desktop-ready.png";
    private static final String AUDIO_SOCKET_REGEX = "orchestella-audio-[a-z0-9]{1,12}-[a-z0-9]{8}";
    private static final String IME_CHECK_TEXT = "你好世界Orchestella中文输入";
    private static final int LINUX_KEY_D = 32;
    private static final int LINUX_KEY_LEFTALT = 56;
    private static final int LINUX_KEY_ESC = io.github.nyzeep.orchestella.runtime.contract.KeyEvent.KEY_ESC;
    private static final long BOOT_TIMEOUT_MS = 720_000L;
    private static final long INSTALL_TIMEOUT_MS = 1_200_000L;
    private static final long DESKTOP_START_TIMEOUT_MS = 120_000L;
    private static final long FIRST_FRAME_TIMEOUT_MS = 45_000L;
    private static final long UI_TIMEOUT_MS = 15_000L;
    private static final long RESIZE_TIMEOUT_MS = 5_000L;
    private static final long RESIZE_BUDGET_MS = 3_000L;
    private static final long BACKGROUND_DWELL_MS = 15_000L;
    private static final int DEFAULT_BENCH_SECONDS = 20;
    private static final int DEFAULT_DEBIAN_DESKTOP_RAM_MB = 2048;
    private static final long DEFAULT_DEBIAN_DESKTOP_DISK_BYTES = 6L * 1024L * 1024L * 1024L;
    private static final Set<String> VALID_PHASES = Set.of(
            "full", "boot_desktop", "interactive", "resize", "static_resize",
            "dual_hop", "audio", "bench", "network", "stop", "compat", "server");

    private Bundle arguments;
    private Context target;
    private UiDevice device;
    private String runToken;
    private String phase;
    private String requestedInstanceId;
    private String requestedDisplayShm = "preserve";
    private int benchSeconds;
    private int networkSeconds;
    private long desktopOpenedAtMs;
    private boolean skipStop;

    private String stage = "arguments";
    private String instanceId;
    private String activeDistroId = "debian";
    private boolean activeGpuEnabled;
    private String activeDisplayTransport = "ZRLE";
    private String bridgeToken; // Session-only memory; never logged or written to disk/JSON.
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
            phase = arguments.getString("phase", "full");
            requestedInstanceId = arguments.getString("instance_id", "");
            requestedDisplayShm = arguments.getString("display_shm", "preserve").trim().toLowerCase(Locale.ROOT);
            benchSeconds = parseBoundedInt(arguments.getString("bench_seconds", ""), DEFAULT_BENCH_SECONDS, 5, 120);
            networkSeconds = parseBoundedInt(arguments.getString("network_seconds", ""), 900, 5, 1200);
            skipStop = Boolean.parseBoolean(arguments.getString("skip_stop", "false"));

            require(runToken.matches("[0-9a-f]{32}"), "run_token");
            require(VALID_PHASES.contains(phase), "phase");
            require(requestedInstanceId.isEmpty() || requestedInstanceId.matches("[A-Za-z0-9._-]{1,64}"), "instance_id");
            require("preserve".equals(requestedDisplayShm)
                    || "true".equals(requestedDisplayShm)
                    || "false".equals(requestedDisplayShm), "display_shm");

            payload.put("schema", SCHEMA)
                    .put("run_token", runToken)
                    .put("phase", phase)
                    .put("bench_seconds", benchSeconds)
                    .put("skip_stop", skipStop)
                    .put("requested_display_shm", requestedDisplayShm)
                    .put("renderer_honesty", "2D 软件渲染 (Pixman)");

            JSONObject phases = new JSONObject();
            payload.put("phases", phases);
            boolean server = "server".equals(phase);
            if (server) {
                instanceId = requestedInstanceId;
                persistResult(payload.put("instance_id", instanceId).put("status", "incomplete").put("stage", "boot"));
                payload.remove("stage");
            }
            try {
                executePipeline(phases);
            } finally {
                if (server && Boolean.parseBoolean(arguments.getString("supervised", "false"))) {
                    Files.deleteIfExists(ownerFile());
                }
            }
            if (server) {
                stage = "final_stop";
                var stop = phases.optJSONObject("stop");
                require(stop != null && stop.optBoolean("stopped") && !stop.optBoolean("forced", true),
                        "server_shutdown_unconfirmed");
            }
            var gpuVerdict = session == null ? null : session.umlGpuRuntimeVerdict();
            payload.put("instance_id", instanceId == null ? JSONObject.NULL : instanceId)
                    .put("distro_id", activeDistroId)
                    .put("gpu_enabled", activeGpuEnabled)
                    .put("display_transport", activeDisplayTransport)
                    .put("renderer_honesty", gpuVerdict != null ? gpuVerdict.statusBadgeText()
                            : activeGpuEnabled ? "GPU 待实例实测" : "2D 软件渲染 (Pixman)")
                    .put("status", "ok")
                    .put("phases", phases);
            persistResult(payload);
            result.putString("w04_desktop_result", payload.toString());
            finish(Activity.RESULT_OK, result);
        } catch (Exception failure) {
            String errorLabel = failure instanceof ProbeFailure || failure instanceof W04ServiceContinuity.Failure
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
                        .put("error", errorLabel);
                persistResult(payload);
            } catch (Exception ignored) {
                // Best-effort error artifact capture.
            }
            result.putString("w04_stage", stage);
            result.putString("w04_error", errorLabel);
            result.putString("w04_desktop_result", payload.toString());
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    // Readback only in the physical QA probe. The application presents the
    // hardware bitmap itself and never maps the image into a CPU buffer.
    private static boolean verifyPlot(String samples) throws ProbeFailure {
        var data = VulkanSeries.Companion.parse(samples, false);
        require(data != null && data.getValues().length == 3, "compat_plot_series");
        var plot = VulkanPlot.INSTANCE;
        require(plot.render(data, 0, 128, 2f, -1, 0) == null, "compat_plot_bounds");
        Bitmap image = plot.render(data, 256, 128, 3f, 0xff00ff00, 0xff000000);
        if (image == null) return false;
        try {
            require(image.getConfig() == Bitmap.Config.HARDWARE, "compat_plot_buffer");
            Bitmap pixels = image.copy(Bitmap.Config.ARGB_8888, false);
            require(pixels != null, "compat_plot_read");
            try {
                int peak = pixels.getPixel(128, 12);
                int empty = pixels.getPixel(8, 12);
                require(android.graphics.Color.green(peak) > 200
                        && android.graphics.Color.green(empty) < 16, "compat_plot_pixels");
                return true;
            } finally {
                pixels.recycle();
            }
        } finally {
            image.recycle();
        }
    }

    private void executePipeline(JSONObject results) throws Exception {
        if ("compat".equals(phase)) {
            stage = "compat";
            try (var lab = new io.github.nyzeep.orchestella.compat.CompatSession(target)) {
                var start = lab.start();
                require(start.getExitCode() == 0 && start.getOutput().contains("aarch64"), "compat_start");
                var checks = lab.execute("isolation");
                require(checks.getExitCode() == 0
                        && checks.getOutput().contains("seccomp-v1 no_new_privs=1")
                        && checks.getOutput().contains("broker + interpreter + lua + wc: socket/ioctl denied")
                        && checks.getOutput().contains("interpreter + lua + wc: openat/execve/PROT_EXEC denied"),
                        "compat_seccomp");
                var wc = lab.execute("wc /etc/os-release");
                require(wc.getExitCode() == 0 && wc.getOutput().trim().matches("3\\s+7\\s+102(\\s+.*)?"), "compat_wc");
                require(lab.execute("cat /../../proc/self/status").getExitCode() != 0, "compat_path");
                var lua = lab.execute("lua -v");
                require(lua.getExitCode() == 0 && lua.getOutput().contains("Lua 5.4.9"), "compat_lua");
                var pipe = lab.execute("lua -e 'for i=1,5 do print(i) end' | wc -l");
                require(pipe.getExitCode() == 0 && "5".equals(pipe.getOutput()), "compat_pipe");
                var series = lab.execute("lua -e 'print(1, 9, 1)'");
                require(series.getExitCode() == 0, "compat_plot_lua");
                boolean hardwarePlot = verifyPlot(series.getOutput());
                var filters = lab.execute("lua -e 'print(2) print(1) print(1)' | sort | uniq | head -n 1");
                require(filters.getExitCode() == 0 && "1".equals(filters.getOutput()), "compat_filters");
                var data = lab.execute("lua -e 'print(#input())' < /etc/os-release");
                require(data.getExitCode() == 0 && "102".equals(data.getOutput()), "compat_stdin");
                var limited = lab.execute("lua -e 'while true do end'");
                require(limited.getExitCode() == 124, "compat_execution_limit");
                require(lab.execute("lua -e 'assert(os == nil and io == nil and package == nil)'")
                        .getExitCode() == 0, "compat_no_os");
                require(lab.execute("lua -e 'print(6*7)' > /etc/os-release").getExitCode() != 0,
                        "compat_readonly");
                var bench = lab.execute("bench");
                require(bench.getExitCode() == 0, "compat_bench");
                results.put("compat", new JSONObject().put("start_us", start.getElapsedUs())
                        .put("seccomp_probes", true).put("workspace_broker", true)
                        .put("wc_us", wc.getElapsedUs()).put("bench_us", bench.getElapsedUs())
                        .put("path_rejected", true).put("lua_us", lua.getElapsedUs())
                        .put("linux_filters", true).put("vulkan_plot_pixels", hardwarePlot)
                        .put("pipe_us", pipe.getElapsedUs()).put("input_bytes", 102)
                        .put("execution_limited", true).put("session_reusable", true));
            }
            return;
        }
        device = UiDevice.getInstance(this);
        Application application = (Application) target.getApplicationContext();
        SettingsManager settings = new SettingsManager(target);
        boolean previousKeepScreenOn = settings.isTerminalKeepScreenOn();
        boolean previousClipboardSync = settings.isDesktopClipboardSyncEnabled();
        boolean previousDisplayShm = settings.isUmlDisplayShmEnabled();

        application.registerActivityLifecycleCallbacks(activities);
        try {
            wakeAndUnlock();
            if (!"server".equals(phase)) {
                settings.setTerminalKeepScreenOn(true);
                settings.setDesktopClipboardSyncEnabled(true);
                if ("true".equals(requestedDisplayShm)) {
                    settings.setUmlDisplayShmEnabled(true);
                } else if ("false".equals(requestedDisplayShm)) {
                    settings.setUmlDisplayShmEnabled(false);
                }
            }

            if ("stop".equals(phase)) {
                results.put("stop", runStopOnlyPhase());
                return;
            }
            if ("server".equals(phase)) {
                require(!requestedInstanceId.isEmpty(), "explicit_server_instance_required");
                boolean reboot = Boolean.parseBoolean(arguments.getString("service_reboot", "false"));
                boolean verifyLan = Boolean.parseBoolean(arguments.getString("verify_lan", "false"));
                boolean ssh = Boolean.parseBoolean(arguments.getString("check_ssh", "false"));
                boolean supervised = Boolean.parseBoolean(arguments.getString("supervised", "false"));
                boolean requireScreenOff = Boolean.parseBoolean(arguments.getString("require_screen_off", "false"));
                int seconds = Integer.parseInt(arguments.getString("background_seconds", "15"));
                require(seconds >= 15 && seconds <= 43_200 && (reboot || seconds == 15)
                        && (seconds <= 3600 || supervised), "background_duration");
                boolean forwardOnly = Boolean.parseBoolean(arguments.getString("forward_only", "false"));
                require(!skipStop && !(reboot && forwardOnly) && (!ssh || (!verifyLan && !reboot && !forwardOnly))
                        && (!requireScreenOff || (reboot && supervised)),
                        "server_options");
                if (supervised) require(reboot && Files.isRegularFile(ownerFile()), "missing_server_owner");
                results.put("boot", ensureDesktopReady());
                if (ssh) {
                    stage = "local_ssh";
                    JSONObject checks = new JSONObject();
                    results.put("local_ssh", checks);
                    W04ServerForwarding.verifySsh(session, guestShell, checks);
                    return;
                }
                stage = "server_relay";
                results.put("legacy_relay_refreshed", W04ServerForwarding.refreshLegacyRelay(guestShell));
                if (reboot) {
                    verifyServiceReboot(results, verifyLan, seconds, supervised, requireScreenOff);
                    return;
                }
                // A minimal Debian root may not have Python until the managed
                // feature bootstrap completes. Do not install a second stack.
                var python = guestShell.run("command -v python3", 5_000L);
                if (!python.completed() || python.exitCode() != 0) prepareDocker();
                stage = "server_forwarding";
                JSONObject forwarding = new JSONObject();
                results.put("forwarding", forwarding);
                W04ServerForwarding.verify(session, guestShell, forwarding);
                if (verifyLan) {
                    stage = "server_lan";
                    W04ServerForwarding.verifyLan(session, guestShell, target.getCacheDir().toPath(), runToken);
                    forwarding.put("lan_tcp_udp", true);
                }
                if (!forwardOnly) verifyDocker(results);
                return;
            }

            boolean runAll = "full".equals(phase);
            boolean runResize = runAll || "resize".equals(phase) || "static_resize".equals(phase);
            boolean runNetwork = "network".equals(phase);
            results.put("boot_and_desktop", ensureDesktopReady());

            if (runAll || "boot_desktop".equals(phase) || runResize || runNetwork) {
                results.put("first_frame", verifyFirstFrameGate());
            } else {
                ensureDesktopForegroundAndConnected();
            }

            JSONObject resize = new JSONObject().put("requires_static_transitions", true);
            if (runResize) {
                results.put("resize", resize);
                stage = "static_resize";
                JSONArray staticTransitions = new JSONArray();
                resize.put("static_transitions", staticTransitions);
                runResizeTransitions(staticTransitions);
            }
            if (runAll || "interactive".equals(phase)) {
                results.put("interactive", runInteractiveAndClipboardChecks());
            }
            if (runAll || "resize".equals(phase)) {
                runLoadedResizeChecks(resize);
            }
            if (runAll || "dual_hop".equals(phase)) {
                results.put("dual_hop", runDualHopAndBackgroundReconnect());
            }
            if (runAll || "audio".equals(phase)) {
                results.put("audio", runAudioClosedLoop());
            }
            if (runAll || "bench".equals(phase)) {
                results.put("bench", runPerformanceBenchmarks());
            }
            if (runNetwork) {
                stage = "network_stability";
                JSONObject network = new JSONObject();
                results.put("network", network);
                W04NetworkStabilityProbe.run(target, session, instanceId, guestShell, requireDesktop(), network,
                        runToken, networkSeconds, requestedDisplayShm);
            }

            boolean shouldStop = !skipStop && (runAll || runNetwork || "static_resize".equals(phase));
            results.put("stop", shouldStop ? stopInstanceCleanly() : new JSONObject().put("skipped", true));
        } finally {
            try {
                device.unfreezeRotation();
            } catch (Exception ignored) {
                // Best-effort rotation restore.
            }
            application.unregisterActivityLifecycleCallbacks(activities);
            if (!"server".equals(phase)) {
                settings.setTerminalKeepScreenOn(previousKeepScreenOn);
                settings.setDesktopClipboardSyncEnabled(previousClipboardSync);
                settings.setUmlDisplayShmEnabled(previousDisplayShm);
            }
            if (!skipStop && ("full".equals(phase) || "network".equals(phase) || "static_resize".equals(phase)
                    || "server".equals(phase))
                    && session != null
                    && ExecutionSessionRegistry.get(instanceId) == session) {
                String failedStage = stage;
                try {
                    results.put("stop", stopInstanceCleanly());
                } catch (Exception ignored) {
                    Log.w(TAG, "probe cleanup failed after stage=" + failedStage);
                } finally {
                    stage = failedStage;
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

    // ------------------------------------------------------------------ 2-3. Boot & desktop-labwc

    private JSONObject ensureDesktopReady() throws Exception {
        stage = "ensure_instance";
        long bootStartMs = SystemClock.elapsedRealtime();
        Path filesDir = target.getFilesDir().toPath();
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(filesDir.resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        // Never provision a typo, upgrade a different engine or take over a running disk.
        InstanceLifecycle.Instance instance = "server".equals(phase)
                ? store.load(requestedInstanceId) : findOrCreateDebianDesktopInstance(store, controller, filesDir);
        if ("server".equals(phase)) {
            require(instance.state() == InstanceLifecycle.State.STOPPED && instance.isProvisioned()
                    && instance.executionIdentity().strategy().strategy() == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
                    && "debian".equals(instance.distro().id()) && "13".equals(instance.distro().version())
                    && "full-smp-arm64".equals(instance.kernelProfile()) && !InstanceLaunchGuard.isInFlight(instance.id()),
                    "requires_stopped_full_debian_13");
        }
        instanceId = instance.id();
        activeDistroId = instance.distro() != null && instance.distro().id() != null
                ? instance.distro().id().toLowerCase(Locale.ROOT)
                : "debian";
        activeGpuEnabled = instance.hardwareConfig() != null
                && instance.hardwareConfig().gpuAccelerationEnabled();
        bridgeToken = instance.bridgeToken();
        require(bridgeToken != null && !bridgeToken.isBlank(), "missing_bridge_token");

        // Enable isolated QA desktop entry & experimental ZRLE (production supportsDesktop() stays false).
        DesktopEntryPolicy.setQaDesktopEntryEnabled(true);
        DesktopEntryPolicy.setQaExperimentalZrleEnabled(true);

        ExecutionSession existing = ExecutionSessionRegistry.get(instanceId);
        boolean reusedRunningSession = existing != null;
        require(!"server".equals(phase) || !reusedRunningSession, "server_instance_in_use");
        if (existing == null) {
            stage = "boot_uml";
            Intent launch = new Intent(target, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("qa_enable_desktop_entry", true)
                    .putExtra("qa_enable_experimental_zrle", true)
                    .putExtra("action_launch_instance_id", instanceId);
            if ("server".equals(phase)) {
                // NEW_TASK alone can simply foreground the stopped terminal without
                // delivering the next launch request to MainActivity.
                launch.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
            }
            target.startActivity(launch);
            await(() -> ExecutionSessionRegistry.get(instanceId) != null,
                    "server".equals(phase) ? 90_000L : BOOT_TIMEOUT_MS, "uml_boot");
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
        long guestReadyMs = SystemClock.elapsedRealtime() - bootStartMs;
        guestShell = new W04GuestShell(holder, runToken);

        if ("server".equals(phase)) {
            require("debian".equals(activeDistroId), "server_requires_debian");
            if (Boolean.parseBoolean(arguments.getString("check_ssh", "false"))) {
                return new JSONObject().put("ready_ms", guestReadyMs);
            }
            return new JSONObject().put("ready_ms", guestReadyMs)
                    .put("synced_files", syncPackagedGuestFeatureBundleIfStale());
        }
        configureSignedDistroMirror(activeDistroId);

        // Clear stale interrupted bootstrap state left by any prior killed VM boot if no bootstrap worker is alive.
        guestShell.run(
                "if [ -f /var/lib/orchestella/features/bootstrap-desktop-labwc.json ] && [ ! -f /var/lib/orchestella/features/desktop-labwc.json ]; then "
                        + "pid=$(cat /var/lib/orchestella/features/python-bootstrap.lock/pid 2>/dev/null || echo 0); "
                        + "if [ \"$pid\" -le 0 ] 2>/dev/null || ! kill -0 \"$pid\" 2>/dev/null; then "
                        + "rm -rf /var/lib/orchestella/features/python-bootstrap.lock /var/lib/orchestella/features/bootstrap-desktop-labwc.json; "
                        + "fi; fi",
                10_000L);

        // Ensure reused persistent ext4 disks carry the current APK's guest feature scripts
        // (e.g. display-relay.py, audio-relay.py, bootstrap-python.sh) before starting desktop-labwc.
        int syncedGuestScripts = syncPackagedGuestFeatureBundleIfStale();
        Log.i(TAG, "guest_feature_bundle_sync updated_files=" + syncedGuestScripts);

        // Step 3: desktop-labwc status / install / start via real BridgeClient.
        stage = "desktop_feature_status";
        BridgeClient bridge = session.bridgeClient();
        require(bridge != null && bridge.isReady(), "bridge_unavailable");
        JSONObject statusJson = queryDesktopStatus(bridge);
        boolean wasAlreadyInstalled = statusJson.optBoolean("installed", false);
        long installElapsedMs = 0L;

        if (!wasAlreadyInstalled || "planned".equals(statusJson.optString("state"))
                || "failed".equals(statusJson.optString("state"))
                || "cancelled".equals(statusJson.optString("state"))) {
            stage = "desktop_feature_install";
            // Recover interrupted dpkg transactions (if a prior install timed out mid-unpack).
            guestShell.run("DEBIAN_FRONTEND=noninteractive dpkg --configure -a >/dev/null 2>&1 || true", 120_000L);
            long installStart = SystemClock.elapsedRealtime();
            if (!"installing".equals(statusJson.optString("state"))) {
                BridgeClient.Result installRes = bridge.feature("INSTALL", "desktop-labwc");
                require(installRes.accepted(), "desktop_install_rejected_" + installRes.responseKind());
            }
            long installDeadline = SystemClock.elapsedRealtime() + INSTALL_TIMEOUT_MS;
            long lastLogMs = 0L;
            while (SystemClock.elapsedRealtime() < installDeadline) {
                statusJson = queryDesktopStatus(bridge);
                String st = statusJson.optString("state");
                long nowMs = SystemClock.elapsedRealtime();
                if (nowMs - lastLogMs >= 30_000L) {
                    lastLogMs = nowMs;
                    Log.i(TAG, "install_poll state=" + st
                            + " phase=" + statusJson.optString("phase")
                            + " reason=" + statusJson.optString("reason")
                            + " installed=" + statusJson.optBoolean("installed", false));
                }
                if ("failed".equals(st) || "cancelled".equals(st)) {
                    String diag = "";
                    try {
                        W04GuestShell.CommandResult dRes = guestShell.run(
                                "timeout 20 apt-get -o Acquire::Retries=0 -o Acquire::http::Timeout=10 update 2>&1 | tail -n 15",
                                30_000L);
                        diag = dRes.output() == null ? "" : dRes.output().trim();
                        Log.w(TAG, "desktop_install_diag:\n" + diag);
                    } catch (Exception ignored) {
                        // Best-effort diagnostics.
                    }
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

        // Collect installed APT package versions & ensure wl-clipboard availability if possible.
        stage = "collect_guest_packages";
        JSONObject packages = queryGuestDesktopPackages();
        boolean wlClipboardPresent = packages.has("wl-clipboard");
        if (!wlClipboardPresent) {
            W04GuestShell.CommandResult installClip = guestShell.run(
                    "DEBIAN_FRONTEND=noninteractive apt-get update -qq >/dev/null 2>&1 "
                            + "&& DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends wl-clipboard >/dev/null 2>&1",
                    120_000L);
            if (installClip.completed() && installClip.exitCode() == 0) {
                packages = queryGuestDesktopPackages();
                wlClipboardPresent = packages.has("wl-clipboard");
            }
        }

        // Start desktop-labwc if not already awaiting-frame / ready.
        stage = "desktop_feature_start";
        long startBegin = SystemClock.elapsedRealtime();
        String currentState = statusJson.optString("state");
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

        // Only mark desktop feature ready after guest confirmed awaiting-frame / ready.
        session.markDesktopFeatureReady(true);

        // Query live guest compositor/wayvnc PIDs, verify non-root orchestella user and uml-loopback relay args.
        long labwcPid = resolveGuestPid("labwc");
        long wayvncPid = resolveGuestPid("wayvnc");
        long effectiveLabwcPid = statusJson.optLong("labwc_pid", labwcPid);
        long effectiveWayvncPid = statusJson.optLong("wayvnc_pid", wayvncPid);
        String labwcUser = resolveGuestProcessUser(effectiveLabwcPid > 0 ? effectiveLabwcPid : labwcPid);
        String wayvncUser = resolveGuestProcessUser(effectiveWayvncPid > 0 ? effectiveWayvncPid : wayvncPid);
        boolean displayRelayUmlLoopback = verifyGuestDisplayRelayUmlLoopback();
        require("orchestella".equals(labwcUser), "labwc_user_not_orchestella_" + labwcUser);
        require("orchestella".equals(wayvncUser), "wayvnc_user_not_orchestella_" + wayvncUser);
        require(displayRelayUmlLoopback, "display_relay_not_uml_loopback");

        // Launch real DesktopActivity.
        stage = "launch_desktop_activity";
        launchDesktopActivity();

        JSONObject summary = new JSONObject();
        summary.put("instance_id", instanceId)
                .put("reused_running_session", reusedRunningSession)
                .put("guest_pid", session.guestPid())
                .put("kernel_profile", session.kernelProfile())
                .put("was_already_installed", wasAlreadyInstalled)
                .put("install_elapsed_ms", installElapsedMs)
                .put("desktop_start_ms", desktopStartMs)
                .put("guest_ready_ms", guestReadyMs)
                .put("boot_and_ready_ms", SystemClock.elapsedRealtime() - bootStartMs)
                .put("guest_state_before_activity", currentState)
                .put("generation", statusJson.optString("generation"))
                .put("capture_generation", statusJson.optString("capture_generation"))
                .put("units", statusJson.opt("units") != null ? statusJson.opt("units") : JSONObject.NULL)
                .put("labwc_pid", effectiveLabwcPid)
                .put("wayvnc_pid", effectiveWayvncPid)
                .put("labwc_user", labwcUser)
                .put("wayvnc_user", wayvncUser)
                .put("distro_id", activeDistroId)
                .put("gpu_enabled", activeGpuEnabled)
                .put("display_relay_transport_uml_loopback", displayRelayUmlLoopback)
                .put("wl_clipboard_available", wlClipboardPresent)
                .put("packages", packages);
        return summary;
    }

    private void configureSignedDistroMirror(String distroId) throws Exception {
        if ("debian".equalsIgnoreCase(distroId)) {
            // Configure fast official GPG-signed Debian 13 mirror + IPv4-only APT transport
            // (strictly single-line for W04GuestShell; keeps full GPG signature verification intact).
            W04GuestShell.CommandResult mirrorRes = guestShell.run(
                    "printf 'Acquire::ForceIPv4 \"true\";\\nAcquire::Languages \"none\";\\n' > /etc/apt/apt.conf.d/99orchestella-uml-ipv4 "
                            + "&& printf 'deb http://mirrors.aliyun.com/debian trixie main contrib\\n"
                            + "deb http://mirrors.aliyun.com/debian trixie-updates main contrib\\n"
                            + "deb http://mirrors.aliyun.com/debian-security trixie-security main contrib\\n' > /etc/apt/sources.list "
                            + "&& chmod 0644 /etc/apt/sources.list /etc/apt/apt.conf.d/99orchestella-uml-ipv4 "
                            + "&& grep -q mirrors.aliyun.com /etc/apt/sources.list",
                    15_000L);
            require(mirrorRes.completed() && mirrorRes.exitCode() == 0, "configure_signed_mirror_failed");
        } else if ("ubuntu".equalsIgnoreCase(distroId)) {
            // Configure fast official GPG-signed Ubuntu 24.04 (noble) ubuntu-ports mirror + IPv4-only APT
            // without ever overwriting with Debian trixie; keeps full GPG signature verification intact.
            W04GuestShell.CommandResult mirrorRes = guestShell.run(
                    "printf 'Acquire::ForceIPv4 \"true\";\\nAcquire::Languages \"none\";\\n' > /etc/apt/apt.conf.d/99orchestella-uml-ipv4 "
                            + "&& if [ -f /etc/apt/sources.list.d/ubuntu.sources ]; then mv -f /etc/apt/sources.list.d/ubuntu.sources /etc/apt/sources.list.d/ubuntu.sources.orchestella.bak; fi "
                            + "&& printf 'deb http://mirrors.aliyun.com/ubuntu-ports noble main universe\\n"
                            + "deb http://mirrors.aliyun.com/ubuntu-ports noble-updates main universe\\n"
                            + "deb http://mirrors.aliyun.com/ubuntu-ports noble-security main universe\\n' > /etc/apt/sources.list "
                            + "&& chmod 0644 /etc/apt/sources.list /etc/apt/apt.conf.d/99orchestella-uml-ipv4 "
                            + "&& grep -q ubuntu-ports /etc/apt/sources.list",
                    15_000L);
            require(mirrorRes.completed() && mirrorRes.exitCode() == 0, "configure_signed_ubuntu_mirror_failed");
        }
    }

    private InstanceLifecycle.Instance findOrCreateDebianDesktopInstance(
            InstanceLifecycle.FileStore store,
            InstanceLifecycle.Controller controller,
            Path filesDir) throws IOException {
        Path rootsDir = filesDir.resolve("w04-desktop-roots");
        IsolatedQaExecutionEntry qa = new IsolatedQaExecutionEntry();
        if (requestedInstanceId != null && !requestedInstanceId.isEmpty()) {
            for (InstanceLifecycle.Instance existing : store.list()) {
                if (requestedInstanceId.equals(existing.id())) {
                    if (existing.state() == InstanceLifecycle.State.CREATED) {
                        controller.beginProvisioning(existing.id());
                        return controller.completeProvisioning(existing.id());
                    }
                    return existing;
                }
            }
            return qa.ensurePersistentDebianInstance(
                    store, controller, rootsDir, requestedInstanceId,
                    DEFAULT_DEBIAN_DESKTOP_RAM_MB, DEFAULT_DEBIAN_DESKTOP_DISK_BYTES,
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
                DEFAULT_DEBIAN_DESKTOP_RAM_MB, DEFAULT_DEBIAN_DESKTOP_DISK_BYTES,
                IsolatedQaExecutionEntry.DEFAULT_DEBIAN_QA_HOSTNAME, 2);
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
                if (trimmed.length() < 66) {
                    continue;
                }
                String[] parts = trimmed.split("\\s+", 2);
                if (parts.length == 2) {
                    String hash = parts[0].trim();
                    String fullPath = parts[1].trim();
                    int slash = fullPath.lastIndexOf('/');
                    String name = slash >= 0 ? fullPath.substring(slash + 1) : fullPath;
                    existingHashes.put(name, hash);
                }
            }
        }
        int updated = 0;
        for (GuestFeatureBundleExtractor.ExtractedFile file : bundle.files()) {
            String currentHash = existingHashes.get(file.fileName());
            if (file.sha256().equalsIgnoreCase(currentHash)) {
                continue;
            }
            String b64 = Base64.encodeToString(file.content(), Base64.NO_WRAP);
            W04GuestShell.CommandResult initTmp = guestShell.run(
                    "mkdir -p /usr/local/lib/orchestella && rm -f /tmp/.w04_bundle.b64 && : > /tmp/.w04_bundle.b64",
                    10_000L);
            require(initTmp.completed() && initTmp.exitCode() == 0, "sync_bundle_init_failed_" + file.fileName());
            final int chunkSize = 1500;
            for (int off = 0; off < b64.length(); off += chunkSize) {
                String chunk = b64.substring(off, Math.min(b64.length(), off + chunkSize));
                W04GuestShell.CommandResult appendRes = guestShell.run(
                        "printf '%s' '" + chunk + "' >> /tmp/.w04_bundle.b64", 10_000L);
                require(appendRes.completed() && appendRes.exitCode() == 0,
                        "sync_bundle_chunk_failed_" + file.fileName());
            }
            String modeStr = String.format(Locale.ROOT, "0%o", file.modeOctal());
            String dest = "/usr/local/lib/orchestella/" + file.fileName();
            String next = dest + ".next";
            W04GuestShell.CommandResult installRes = guestShell.run(
                    "base64 -d /tmp/.w04_bundle.b64 > " + next
                            + " && chmod " + modeStr + " " + next
                            + " && mv " + next + " " + dest
                            + " && rm -f /tmp/.w04_bundle.b64"
                            + " && sha256sum " + dest + " | awk '{print $1}'",
                    15_000L);
            require(installRes.completed() && installRes.exitCode() == 0,
                    "sync_bundle_install_failed_" + file.fileName());
            String actualHash = installRes.output() == null ? "" : installRes.output().trim();
            require(file.sha256().equalsIgnoreCase(actualHash),
                    "sync_bundle_hash_mismatch_" + file.fileName());
            updated++;
        }
        return updated;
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

    private JSONObject queryGuestDesktopPackages() throws IOException {
        W04GuestShell.CommandResult res = guestShell.run(
                "dpkg-query -W -f='${Package}=${Version}\\n' "
                        + "labwc wayvnc wlr-randr foot waybar pulseaudio pulseaudio-utils "
                        + "wayland-utils grim wl-clipboard 2>/dev/null || true",
                20_000L);
        JSONObject packages = new JSONObject();
        if (res.completed() && res.output() != null) {
            for (String line : res.output().split("\n")) {
                String trimmed = line.trim();
                int eq = trimmed.indexOf('=');
                if (eq > 0 && eq < trimmed.length() - 1) {
                    try {
                        packages.put(trimmed.substring(0, eq), trimmed.substring(eq + 1));
                    } catch (JSONException ignored) {
                        // Skip malformed line.
                    }
                }
            }
        }
        return packages;
    }

    private String resolveGuestProcessUser(long pid) {
        if (pid <= 0L) {
            return "";
        }
        try {
            W04GuestShell.CommandResult res = guestShell.run(
                    "ps -o user:32= -p " + pid + " 2>/dev/null || true", 5_000L);
            if (res.completed() && res.output() != null) {
                return res.output().trim();
            }
        } catch (Exception ignored) {
            // Optional diagnostic query.
        }
        return "";
    }

    private boolean verifyGuestDisplayRelayUmlLoopback() {
        try {
            W04GuestShell.CommandResult res = guestShell.run(
                    "ps -eo args= | grep -F 'display-relay.py' | grep -F -- '--transport uml-loopback' | grep -v grep | head -n1 || true",
                    5_000L);
            return res.completed() && res.output() != null && res.output().contains("display-relay.py")
                    && res.output().contains("--transport uml-loopback");
        } catch (Exception ignored) {
            return false;
        }
    }

    private long resolveGuestPid(String processName) {
        try {
            W04GuestShell.CommandResult res = guestShell.run(
                    "pgrep -x " + W04GuestShell.shellQuote(processName) + " | head -n1 || true", 5_000L);
            if (res.completed() && res.output() != null) {
                String trimmed = res.output().trim();
                if (!trimmed.isEmpty()) {
                    return Long.parseLong(trimmed.split("\\s+")[0]);
                }
            }
        } catch (Exception ignored) {
            // Optional diagnostic PID.
        }
        return -1L;
    }

    private long resolveGuestPatternPid(String pattern) {
        try {
            W04GuestShell.CommandResult res = guestShell.run(
                    "pgrep -f " + W04GuestShell.shellQuote(pattern) + " | head -n1 || true", 5_000L);
            if (res.completed() && res.output() != null) {
                String trimmed = res.output().trim();
                if (!trimmed.isEmpty()) {
                    return Long.parseLong(trimmed.split("\\s+")[0]);
                }
            }
        } catch (Exception ignored) {
            // Optional diagnostic PID.
        }
        return -1L;
    }

    private void launchDesktopActivity() throws ProbeFailure {
        Intent desktopIntent = DesktopLaunchIntent.create(target, instanceId, bridgeToken, false)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        desktopOpenedAtMs = SystemClock.elapsedRealtime();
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

    // ------------------------------------------------------------------ 4. First-Frame Gate

    private JSONObject verifyFirstFrameGate() throws Exception {
        stage = "first_frame_gate";
        await(() -> {
            DesktopActivity act = activities.desktop;
            if (act == null || activities.desktopPaused || act.isFinishing() || act.isDestroyed()) return false;
            DesktopSurfaceController sc = act.surfaceControllerForQa();
            if (sc == null) return false;
            return sc.view().getController().getRenderer().getRenderedFrameCount() > 0;
        }, FIRST_FRAME_TIMEOUT_MS, "first_frame_rendered");

        long firstRendererOutputMs = SystemClock.elapsedRealtime() - desktopOpenedAtMs;

        // Wait for guest STATUS desktop-labwc to confirm state="ready" via DesktopPresentationGate.
        BridgeClient bridge = session.bridgeClient();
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

        JSONObject readyStatus = readyStatusRef.get();
        String generation = readyStatus.optString("generation", "");
        String captureGeneration = readyStatus.optString("capture_generation", "");
        require(generation.matches("[0-9a-f]{32}"), "invalid_generation_hex");
        if (!captureGeneration.isEmpty()) {
            require(generation.equals(captureGeneration), "capture_generation_mismatch");
        }

        DesktopActivity desktop = requireDesktop();
        String observedGen = desktop.sessionCoordinatorForQa().observedGenerationForTest();
        require(generation.equals(observedGen), "presentation_gate_generation_mismatch");

        DoubleBufferedRenderer renderer = rendererOf(desktop);
        DisplayChannel.FrameData front = renderer.getFrontBuffer();
        require(front != null && front.width() > 0 && front.height() > 0, "front_buffer_missing");
        W04ProcSampler.FrameDiversity diversity = W04ProcSampler.inspectFrameDiversity(front);
        require(diversity.uniqueColors() > 1, "uniform_solid_first_frame");
        long confirmedFrameMs = SystemClock.elapsedRealtime() - desktopOpenedAtMs;

        // Wait for HUD tick (500ms interval) to render runtime context copy.
        AtomicReference<String> hudTextRef = new AtomicReference<>("");
        await(() -> {
            String text = onUi(() -> {
                DesktopHudController hud = desktop.hudControllerForQa();
                return hud != null && hud.hudTextView() != null
                        ? String.valueOf(hud.hudTextView().getText()) : "";
            });
            hudTextRef.set(text);
            return text.contains("UML")
                    && (text.contains("Wayland") || text.contains("2D") || text.contains("GPU")
                            || text.contains("SHM") || text.contains("ZRLE"));
        }, 5_000L, "hud_runtime_copy");

        String hudText = hudTextRef.get();
        DisplayChannel channel = session.displayChannel();
        boolean shmActive = false;
        boolean zrleEnabled = false;
        String transportLabel = "UNKNOWN";
        if (channel instanceof UmlDisplaySession umlDisplay) {
            shmActive = umlDisplay.isShmActive();
            transportLabel = umlDisplay.activeTransportLabel();
            zrleEnabled = "ZRLE".equalsIgnoreCase(transportLabel);
        } else if (channel instanceof RfbDisplaySession rfb) {
            zrleEnabled = rfb.isExperimentalZrleEnabled();
            transportLabel = zrleEnabled ? "ZRLE" : "Raw";
        }
        activeDisplayTransport = transportLabel;
        boolean hudClaimsGpu = hudText.contains("GPU 硬件加速") || hudText.contains("· GPU ·");
        require(hudText.contains("UML"), "hud_missing_uml_token");
        if (!activeGpuEnabled) {
            require(!hudText.contains("GPU 硬件加速") && !hudText.contains("· GPU ·"), "hud_forged_gpu_claim");
            if (!shmActive) {
                require(hudText.contains("ZRLE"), "hud_missing_zrle");
            }
        }

        // Capture live DesktopActivity screenshot while ready + HUD visible for evidence archival.
        boolean readyScreenshotSaved = false;
        try {
            File capFile = new File(target.getFilesDir(), READY_SCREENCAP_FILE_NAME);
            readyScreenshotSaved = device.takeScreenshot(capFile) && capFile.isFile() && capFile.length() > 0L;
        } catch (Exception ignored) {
            // Best-effort evidence screenshot.
        }

        return new JSONObject()
                .put("first_frame_ms", confirmedFrameMs)
                .put("first_renderer_output_ms", firstRendererOutputMs)
                .put("distro_id", activeDistroId)
                .put("gpu_enabled", activeGpuEnabled)
                .put("guest_state", readyStatus.optString("state"))
                .put("generation", generation)
                .put("capture_generation", captureGeneration)
                .put("observed_generation", observedGen)
                .put("frame_width", front.width())
                .put("frame_height", front.height())
                .put("rendered_frames", renderer.getRenderedFrameCount())
                .put("unique_colors", diversity.uniqueColors())
                .put("sampled_pixels", diversity.sampledPixels())
                .put("frame_sample_hash", diversity.sampleHash())
                .put("display_transport", transportLabel)
                .put("shm_active", shmActive)
                .put("zrle_enabled", zrleEnabled)
                .put("hud_text", hudText)
                .put("ready_screenshot_saved", readyScreenshotSaved)
                .put("gpu_accelerated_claimed", hudClaimsGpu);
    }

    // ------------------------------------------------------------------ 5. Input, IME & Clipboard

    private JSONObject runInteractiveAndClipboardChecks() throws Exception {
        stage = "interactive_input";
        DesktopActivity desktop = requireDesktop();
        WaylandSurfaceView surface = desktop.surfaceControllerForQa().view();
        DoubleBufferedRenderer renderer = rendererOf(desktop);
        DisplayChannel channel = session.displayChannel();
        require(channel != null && channel.isConnected(), "display_channel_disconnected");

        int viewW = onUi(surface::getWidth);
        int viewH = onUi(surface::getHeight);
        require(viewW > 0 && viewH > 0, "surface_size_zero");

        // Close any leftover foot windows so root desktop right-click hits clean desktop area.
        guestShell.run("pkill -f 'w04-probe-foot' 2>/dev/null || true", 5_000L);
        SystemClock.sleep(300L);

        // 5a. Trackpad move + single tap + touchscreen direct tap + two-finger right-click + two-finger scroll.
        TouchGestureMapper mapper = onUi(surface::getTouchGestureMapper);
        require(mapper != null, "touch_gesture_mapper_null");

        double cursorBeforeX = mapper.getCursorX();
        double cursorBeforeY = mapper.getCursorY();
        dispatchSingleFingerDrag(surface, viewW * 0.4f, viewH * 0.4f, viewW * 0.55f, viewH * 0.5f, 6);
        double cursorAfterMoveX = mapper.getCursorX();
        double cursorAfterMoveY = mapper.getCursorY();
        boolean trackpadMoved = Math.abs(cursorAfterMoveX - cursorBeforeX) > 1.0
                || Math.abs(cursorAfterMoveY - cursorBeforeY) > 1.0;

        dispatchSingleTap(surface, viewW * 0.5f, viewH * 0.5f);

        // Direct touchscreen mode check then restore TRACKPAD.
        onUi(() -> mapper.setTouchMode(TouchGestureMapper.TouchMode.TOUCHSCREEN));
        dispatchSingleTap(surface, viewW * 0.45f, viewH * 0.45f);
        onUi(() -> mapper.setTouchMode(TouchGestureMapper.TouchMode.TRACKPAD));

        // Two-finger tap -> right click on clean corner of root desktop (opens labwc root-menu).
        int framesBeforeRightClick = renderer.getRenderedFrameCount();
        String hashBeforeRightClick = W04ProcSampler.inspectFrameDiversity(renderer.getFrontBuffer()).sampleHash();
        dispatchTwoFingerTap(surface, viewW * 0.80f, viewH * 0.82f, viewW * 0.88f, viewH * 0.82f);
        boolean rightClickFrameChanged = until(() -> {
            if (renderer.getRenderedFrameCount() <= framesBeforeRightClick) return false;
            String nowHash = W04ProcSampler.inspectFrameDiversity(renderer.getFrontBuffer()).sampleHash();
            return !nowHash.equals(hashBeforeRightClick);
        }, 2_500L);
        // Dismiss context menu with Escape key.
        sendLinuxKeyTap(channel, LINUX_KEY_ESC, 0);
        SystemClock.sleep(250L);

        // Two-finger scroll gesture.
        boolean twoFingerScrollDispatched = dispatchTwoFingerScroll(
                surface, viewW * 0.45f, viewH * 0.45f, viewW * 0.55f, viewH * 0.45f, 120f);

        // External peripheral KeyEvent + PointerEvent dispatch.
        boolean externalKeyDispatched = onUi(() -> {
            long now = SystemClock.uptimeMillis();
            boolean down = desktop.dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 0));
            boolean up = desktop.dispatchKeyEvent(new KeyEvent(now, now + 15, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 0));
            return down && up;
        });
        long nowNs = System.nanoTime();
        boolean externalPointerDispatched = channel.sendInputEvent(
                PointerEvent.motion(320.0, 240.0, 10.0, 10.0, nowNs));

        // 5b. Chinese IME verification into real guest `foot` terminal window.
        stage = "chinese_ime";
        JSONObject imeResult = runChineseImeCheck(desktop, surface, channel, viewW, viewH);

        // 5c. Bidirectional Android <-> Wayland clipboard verification (digest-only, zero plaintext logs).
        stage = "clipboard_sync";
        JSONObject clipboardResult = runBidirectionalClipboardCheck(desktop);

        return new JSONObject()
                .put("trackpad_moved", trackpadMoved)
                .put("right_click_frame_changed", rightClickFrameChanged)
                .put("two_finger_scroll_dispatched", twoFingerScrollDispatched)
                .put("external_key_dispatched", externalKeyDispatched)
                .put("external_pointer_dispatched", externalPointerDispatched)
                .put("ime", imeResult)
                .put("clipboard", clipboardResult);
    }

    private JSONObject runChineseImeCheck(
            DesktopActivity desktop,
            WaylandSurfaceView surface,
            DisplayChannel channel,
            int viewW,
            int viewH) throws Exception {
        guestShell.run("pkill -f 'w04-probe-foot' 2>/dev/null || true; rm -f /tmp/w04_ime_check.txt /tmp/w04_foot_ime.log", 5_000L);
        String launchFoot = W04GuestShell.asDesktopUser(
                "setsid -f foot --app-id w04-probe-foot -e sh -c 'cat > /tmp/w04_ime_check.txt' </dev/null >/tmp/w04_foot_ime.log 2>&1");
        W04GuestShell.CommandResult launchRes = guestShell.run(launchFoot, 10_000L);
        require(launchRes.completed() && launchRes.exitCode() == 0, "launch_foot_ime_failed");

        if (!until(() -> resolveGuestPatternPid("w04-probe-foot") > 0, 8_000L)) {
            W04GuestShell.CommandResult footLog = guestShell.run(
                    "cat /tmp/w04_foot_ime.log 2>/dev/null; ls -la /run/user/1000 /run/user/1000/orchestella 2>/dev/null; ps -ef | grep -E 'labwc|foot|wayvnc' | grep -v grep",
                    5_000L);
            Log.w(TAG, "foot_ime_diag: " + (footLog.output() == null ? "" : footLog.output().trim()));
            throw new ProbeFailure("foot_ime_process_started");
        }
        SystemClock.sleep(1_000L);

        // Click center of the surface so foot holds Wayland keyboard focus.
        DisplayChannel.FrameData front = rendererOf(desktop).getFrontBuffer();
        double centerX = front != null ? front.width() / 2.0 : 640.0;
        double centerY = front != null ? front.height() / 2.0 : 360.0;
        long ts = System.nanoTime();
        channel.sendInputEvent(PointerEvent.motion(centerX, centerY, 0.0, 0.0, ts));
        channel.sendInputEvent(PointerEvent.buttonDown(centerX, centerY, PointerEvent.BUTTON_LEFT, ts + 1_000L));
        channel.sendInputEvent(PointerEvent.buttonUp(centerX, centerY, PointerEvent.BUTTON_LEFT, ts + 2_000L));
        SystemClock.sleep(300L);

        ImeBridgeInputConnection ime = onUi(surface::getImeBridgeInputConnection);
        require(ime != null, "ime_bridge_null");

        boolean committed = onUi(() -> {
            surface.requestFocus();
            boolean okText = ime.commitText(IME_CHECK_TEXT, 1);
            boolean okEnter = ime.performEditorAction(EditorInfo.IME_ACTION_NONE);
            return okText && okEnter;
        });
        require(committed, "ime_commit_text_failed");
        SystemClock.sleep(400L);
        // Send Ctrl+D so `cat > /tmp/w04_ime_check.txt` flushes EOF and exits cleanly.
        sendLinuxKeyTap(channel, LINUX_KEY_D, io.github.nyzeep.orchestella.runtime.contract.KeyEvent.MOD_CTRL);
        SystemClock.sleep(600L);

        // Read file as base64 in guest to guarantee exact UTF-8 byte fidelity across PTY.
        W04GuestShell.CommandResult readRes = guestShell.run(
                "python3 -c 'import base64,pathlib; p=pathlib.Path(\"/tmp/w04_ime_check.txt\"); "
                        + "print(base64.b64encode(p.read_bytes()).decode() if p.exists() else \"\")'",
                10_000L);
        guestShell.run("pkill -f 'w04-probe-foot' 2>/dev/null || true", 5_000L);

        byte[] rawBytes = new byte[0];
        if (readRes.completed() && readRes.output() != null && !readRes.output().trim().isEmpty()) {
            rawBytes = Base64.decode(readRes.output().trim(), Base64.DEFAULT);
        }
        String decoded = new String(rawBytes, StandardCharsets.UTF_8);
        while (decoded.endsWith("\n") || decoded.endsWith("\r")) {
            decoded = decoded.substring(0, decoded.length() - 1);
        }
        byte[] expectedBytes = IME_CHECK_TEXT.getBytes(StandardCharsets.UTF_8);
        byte[] actualBytes = decoded.getBytes(StandardCharsets.UTF_8);
        boolean matched = IME_CHECK_TEXT.equals(decoded);
        Log.i(TAG, "chinese_ime_diag matched=" + matched
                + " expectedBytes=" + expectedBytes.length
                + " actualBytes=" + actualBytes.length);
        require(matched, "chinese_ime_utf8_mismatch");

        return new JSONObject()
                .put("matched", matched)
                .put("expected_byte_len", expectedBytes.length)
                .put("actual_byte_len", actualBytes.length)
                .put("expected_sha256", W04ProcSampler.sha256Hex(expectedBytes))
                .put("actual_sha256", W04ProcSampler.sha256Hex(actualBytes));
    }

    private JSONObject runBidirectionalClipboardCheck(DesktopActivity desktop) throws Exception {
        W04GuestShell.CommandResult toolCheck = guestShell.run(
                "command -v wl-copy >/dev/null 2>&1 && command -v wl-paste >/dev/null 2>&1 && echo OK || echo MISSING",
                5_000L);
        boolean hasWlClipboard = toolCheck.completed() && toolCheck.output().contains("OK");
        if (!hasWlClipboard) {
            return new JSONObject()
                    .put("wl_clipboard_available", false)
                    .put("android_to_wayland", new JSONObject().put("matched", false).put("reason", "wl-clipboard-missing"))
                    .put("wayland_to_android", new JSONObject().put("matched", false).put("reason", "wl-clipboard-missing"));
        }

        DesktopPeripheralController peripheral = desktop.peripheralControllerForQa();
        require(peripheral != null, "peripheral_controller_null");
        onUi(() -> {
            peripheral.setClipboardSyncEnabled(true);
            ClipboardBridgeManager mgr = peripheral.clipboardManagerForQa();
            if (mgr != null) {
                mgr.onWindowFocusChanged(true);
            }
        });

        ClipboardManager androidClipboard = target.getSystemService(ClipboardManager.class);
        require(androidClipboard != null, "android_clipboard_manager_null");

        // Direction 1: Android -> Wayland (plaintext never logged or stored in JSON).
        String hostToGuest = "OrchestellaHost2Guest剪贴板-" + runToken.substring(0, 12);
        byte[] hostToGuestBytes = hostToGuest.getBytes(StandardCharsets.UTF_8);
        String expectedH2gSha = W04ProcSampler.sha256Hex(hostToGuestBytes);

        onUi(() -> {
            androidClipboard.setPrimaryClip(ClipData.newPlainText("w04", hostToGuest));
            ClipboardBridgeManager mgr = peripheral.clipboardManagerForQa();
            if (mgr != null) {
                mgr.onSystemClipChanged();
            }
        });

        String observedH2gSha = "";
        int observedH2gLen = 0;
        long h2gDeadline = SystemClock.elapsedRealtime() + 8_000L;
        while (SystemClock.elapsedRealtime() < h2gDeadline) {
            W04GuestShell.CommandResult pasteRes = guestShell.run(
                    W04GuestShell.asDesktopUser(
                            "wl-paste --no-newline 2>/dev/null | python3 -c "
                                    + "'import sys,hashlib; d=sys.stdin.buffer.read(); "
                                    + "print(len(d), hashlib.sha256(d).hexdigest())'"),
                    6_000L);
            if (pasteRes.completed() && pasteRes.output() != null) {
                String[] parts = pasteRes.output().trim().split("\\s+");
                if (parts.length >= 2) {
                    try {
                        observedH2gLen = Integer.parseInt(parts[0]);
                        observedH2gSha = parts[1];
                        if (expectedH2gSha.equals(observedH2gSha)) {
                            break;
                        }
                    } catch (NumberFormatException ignored) {
                        // Keep polling.
                    }
                }
            }
            SystemClock.sleep(400L);
        }
        boolean h2gMatched = expectedH2gSha.equals(observedH2gSha) && observedH2gLen == hostToGuestBytes.length;

        // Direction 2: Wayland -> Android (plaintext never logged or stored in JSON).
        String guestToHost = "OrchestellaGuest2Host剪贴板-" + runToken.substring(12, 24);
        byte[] guestToHostBytes = guestToHost.getBytes(StandardCharsets.UTF_8);
        String expectedG2hSha = W04ProcSampler.sha256Hex(guestToHostBytes);
        String g2hB64 = Base64.encodeToString(guestToHostBytes, Base64.NO_WRAP);

        String copyCmd = W04GuestShell.asDesktopUser(
                "python3 -c 'import base64,subprocess,sys; data=base64.b64decode(sys.argv[1]); "
                        + "p=subprocess.Popen([\"wl-copy\"], stdin=subprocess.PIPE, "
                        + "stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL); "
                        + "p.stdin.write(data); p.stdin.close()' "
                        + W04GuestShell.shellQuote(g2hB64));
        W04GuestShell.CommandResult copyRes = guestShell.run(copyCmd, 8_000L);
        require(copyRes.completed() && copyRes.exitCode() == 0, "guest_wl_copy_failed");

        AtomicReference<String> observedG2hShaRef = new AtomicReference<>("");
        AtomicReference<Integer> observedG2hLenRef = new AtomicReference<>(0);
        boolean g2hMatched = until(() -> {
            String clip = onUi(() -> {
                ClipData data = androidClipboard.getPrimaryClip();
                if (data == null || data.getItemCount() == 0) return "";
                CharSequence cs = data.getItemAt(0).coerceToText(target);
                return cs == null ? "" : cs.toString();
            });
            byte[] bytes = clip.getBytes(StandardCharsets.UTF_8);
            String sha = W04ProcSampler.sha256Hex(bytes);
            observedG2hShaRef.set(sha);
            observedG2hLenRef.set(bytes.length);
            return expectedG2hSha.equals(sha) && bytes.length == guestToHostBytes.length;
        }, 8_000L);

        Log.i(TAG, "clipboard_diag h2gMatched=" + h2gMatched + " h2gLen=" + observedH2gLen
                + " g2hMatched=" + g2hMatched + " g2hLen=" + observedG2hLenRef.get());
        require(h2gMatched, "clipboard_android_to_wayland_mismatch");
        require(g2hMatched, "clipboard_wayland_to_android_mismatch");

        return new JSONObject()
                .put("wl_clipboard_available", true)
                .put("android_to_wayland", new JSONObject()
                        .put("matched", h2gMatched)
                        .put("byte_len", observedH2gLen)
                        .put("expected_sha256", expectedH2gSha)
                        .put("actual_sha256", observedH2gSha))
                .put("wayland_to_android", new JSONObject()
                        .put("matched", g2hMatched)
                        .put("byte_len", observedG2hLenRef.get())
                        .put("expected_sha256", expectedG2hSha)
                        .put("actual_sha256", observedG2hShaRef.get()));
    }

    // ------------------------------------------------------------------ 6. Static and loaded 3-stage Resize

    private void runLoadedResizeChecks(JSONObject result) throws Exception {
        String windowId = "w045-resize-" + runToken;
        String readyFile = "/tmp/" + windowId + ".ready";
        stage = "resize_load_start";
        DoubleBufferedRenderer renderer = rendererOf(requireDesktop());
        int framesBeforeLoad = renderer.getRenderedFrameCount();
        try {
            String workload = "umask 077; printf '%s\\n' \"$$\" > " + readyFile
                    + "; i=0; while [ \"$i\" -lt 3500 ]; do "
                    + "printf 'W04_RESIZE_LOAD_%05d \\033[36mstream\\033[0m\\n' \"$i\"; "
                    + "i=$((i+1)); sleep 0.005; done";
            W04GuestShell.CommandResult launch = guestShell.run(W04GuestShell.asDesktopUser(
                    "setsid -f foot --app-id " + windowId + " -e sh -c "
                            + W04GuestShell.shellQuote(workload) + " </dev/null >/dev/null 2>&1"), 8_000L);
            require(launch.completed() && launch.exitCode() == 0, "resize_load_launch_failed");
            W04GuestShell.CommandResult ready = guestShell.run(
                    "timeout 8 sh -c 'until test -s " + readyFile + "; do sleep 0.05; done'"
                            + " && kill -0 \"$(cat " + readyFile + ")\"", 9_000L);
            require(ready.completed() && ready.exitCode() == 0, "resize_load_not_running");
            await(() -> renderer.getRenderedFrameCount() > framesBeforeLoad,
                    UI_TIMEOUT_MS, "resize_load_not_rendered");
            result.put("load_ready", true);

            stage = "high_load_resize";
            JSONArray transitions = new JSONArray();
            result.put("transitions", transitions);
            runResizeTransitions(transitions);
            W04GuestShell.CommandResult stillRunning = guestShell.run(
                    "test -s " + readyFile + " && kill -0 \"$(cat " + readyFile + ")\"", 5_000L);
            require(stillRunning.completed() && stillRunning.exitCode() == 0, "resize_load_ended_early");
        } finally {
            try {
                W04GuestShell.CommandResult cleanup = guestShell.run(
                        "pkill -f '^([[:graph:]]*/)?foot --app-id " + windowId + " ' 2>/dev/null || true; "
                                + "rm -f " + readyFile, 5_000L);
                result.put("load_cleanup_ok", cleanup.completed() && cleanup.exitCode() == 0);
            } catch (IOException cleanupFailed) {
                result.put("load_cleanup_ok", false);
            }
        }
        require(result.optBoolean("load_cleanup_ok"), "resize_load_cleanup_failed");
        result.put("all_under_3000ms", true).put("max_stale_confirmations_dropped", 0);
    }

    private void runResizeTransitions(JSONArray transitions) throws Exception {
        DesktopActivity desktop = requireDesktop();
        DesktopSessionCoordinator coordinator = desktop.sessionCoordinatorForQa();
        int originalRequest = onUi(desktop::getRequestedOrientation);
        boolean originalLandscape = onUi(() -> desktop.getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE);
        boolean restored = false;
        try {
            for (int step = 0; step < 3; step++) {
                boolean landscape = (step % 2 == 0) != originalLandscape;
                int requested = landscape ? ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
                long previousResize = coordinator.latestResizeTelemetry().generation();
                String previousCapture = coordinator.observedGenerationForTest();
                JSONObject transition = new JSONObject()
                        .put("step", step + 1)
                        .put("orientation", landscape ? "landscape" : "portrait");
                transitions.put(transition);
                onUi(() -> desktop.setRequestedOrientation(requested));

                boolean presented = until(() -> {
                    DesktopSessionCoordinator.ResizeTelemetrySnapshot snapshot = coordinator.latestResizeTelemetry();
                    String confirmedGen = snapshot.confirmedCaptureGeneration();
                    return snapshot.generation() > previousResize && snapshot.isFirstFramePresented()
                            && confirmedGen != null && confirmedGen.matches("[0-9a-f]{32}")
                            && !confirmedGen.equals(previousCapture)
                            && (snapshot.width() > snapshot.height()) == landscape;
                }, RESIZE_TIMEOUT_MS);
                DesktopSessionCoordinator.ResizeTelemetrySnapshot snapshot = coordinator.latestResizeTelemetry();
                String confirmedCaptureGen = snapshot.confirmedCaptureGeneration();
                transition.put("generation", snapshot.generation())
                        .put("confirmed_capture_generation",
                                confirmedCaptureGen == null ? JSONObject.NULL : confirmedCaptureGen)
                        .put("width", snapshot.width())
                        .put("height", snapshot.height())
                        .put("timed_out", !presented)
                        .put("enqueue_observed", snapshot.generation() > previousResize)
                        .put("compositor_applied", snapshot.isCompositorApplied())
                        .put("first_frame_presented", presented)
                        .put("t_resize_enqueued_ms", snapshot.tResizeEnqueuedNs() / 1_000_000.0)
                        .put("t_compositor_applied_ms", snapshot.tCompositorAppliedNs() / 1_000_000.0)
                        .put("t_generation_first_frame_presented_ms",
                                snapshot.tGenerationFirstFramePresentedNs() / 1_000_000.0)
                        .put("enqueue_to_compositor_ms", snapshot.enqueueToAppliedNanos() / 1_000_000.0)
                        .put("compositor_to_first_frame_ms", snapshot.appliedToPresentedNanos() / 1_000_000.0)
                        .put("total_ms", snapshot.totalNanos() / 1_000_000.0)
                        .put("stale_confirmations_dropped", snapshot.staleConfirmationsDropped());
                require(presented && confirmedCaptureGen != null, "resize_stage_timeout_step_" + (step + 1));
                require(snapshot.totalNanos() < RESIZE_BUDGET_MS * 1_000_000L,
                        "resize_exceeded_3000ms_budget_step_" + (step + 1));
                require(snapshot.staleConfirmationsDropped() == 0,
                        "resize_stale_confirmations_dropped_" + snapshot.staleConfirmationsDropped());
                await(() -> {
                    try {
                        JSONObject status = queryDesktopStatus(session.bridgeClient());
                        String capture = status.optString("capture_generation");
                        return "ready".equals(status.optString("state"))
                                && confirmedCaptureGen.equals(capture)
                                && confirmedCaptureGen.equals(status.optString("generation"))
                                && confirmedCaptureGen.equals(coordinator.observedGenerationForTest())
                                && status.optInt("capture_width") == snapshot.width()
                                && status.optInt("capture_height") == snapshot.height();
                    } catch (IOException | JSONException unavailable) {
                        return false;
                    } catch (ProbeFailure rejected) {
                        return false;
                    }
                }, RESIZE_TIMEOUT_MS, "resize_current_capture_not_confirmed_step_" + (step + 1));
                transition.put("current_capture_confirmed", true);
            }
        } finally {
            long generationBeforeRestore = coordinator.latestResizeTelemetry().generation();
            boolean lastLandscape = onUi(() -> desktop.getResources().getConfiguration().orientation
                    == Configuration.ORIENTATION_LANDSCAPE);
            onUi(() -> desktop.setRequestedOrientation(originalRequest));
            restored = lastLandscape == originalLandscape || until(() -> {
                DesktopSessionCoordinator.ResizeTelemetrySnapshot snapshot = coordinator.latestResizeTelemetry();
                return snapshot.generation() > generationBeforeRestore && snapshot.isFirstFramePresented()
                        && (snapshot.width() > snapshot.height()) == originalLandscape;
            }, RESIZE_TIMEOUT_MS);
        }
        require(restored, "resize_original_orientation_not_restored");
    }

    // ------------------------------------------------------------------ 7. Dual-Hop & 15s Background

    private JSONObject runDualHopAndBackgroundReconnect() throws Exception {
        stage = "dual_hop";
        long initialGuestPid = session.guestPid();
        int initialSessionIdentity = System.identityHashCode(session);
        JSONArray hops = new JSONArray();

        for (int i = 1; i <= 3; i++) {
            DesktopActivity desktop = requireDesktop();
            int framesBeforeHop = rendererOf(desktop).getRenderedFrameCount();

            // Click real "切换终端" button if visible, else trigger DualModeNavigation.navigateToTerminal.
            String switchLabel = target.getString(R.string.desktop_open_terminal);
            UiObject2 switchBtn = device.wait(Until.findObject(By.text(switchLabel)), 2_000L);
            if (switchBtn != null) {
                switchBtn.click();
            } else {
                onUi(() -> DualModeNavigation.navigateToTerminal(desktop, instanceId, bridgeToken));
            }

            await(() -> activities.terminal != null && !activities.terminalPaused, UI_TIMEOUT_MS,
                    "dual_hop_terminal_resumed_" + i);
            require(ExecutionSessionRegistry.get(instanceId) == session, "dual_hop_session_replaced_term_" + i);
            require(session.guestPid() == initialGuestPid, "dual_hop_guest_pid_changed_term_" + i);

            W04GuestShell.CommandResult ping = guestShell.run("echo w04_hop_" + i, 8_000L);
            require(ping.completed() && ping.output().contains("w04_hop_" + i), "dual_hop_terminal_echo_" + i);

            TerminalActivity terminal = activities.terminal;
            onUi(() -> DualModeNavigation.navigateToDesktop(terminal, instanceId, bridgeToken));
            await(() -> activities.desktop != null && !activities.desktopPaused, UI_TIMEOUT_MS,
                    "dual_hop_desktop_resumed_" + i);

            DesktopActivity resumedDesktop = requireDesktop();
            // Trigger one benign pointer nudge so a static desktop produces a fresh presented frame.
            nudgePointer(resumedDesktop);
            await(() -> {
                DisplayChannel ch = session.displayChannel();
                return ch != null && ch.isConnected()
                        && rendererOf(resumedDesktop).getRenderedFrameCount() > framesBeforeHop;
            }, FIRST_FRAME_TIMEOUT_MS, "dual_hop_desktop_frame_" + i);

            AtomicReference<JSONObject> stRef = new AtomicReference<>();
            await(() -> {
                try {
                    JSONObject s = queryDesktopStatus(session.bridgeClient());
                    stRef.set(s);
                    return "ready".equals(s.optString("state"));
                } catch (Exception ignored) {
                    return false;
                }
            }, 10_000L, "dual_hop_status_not_ready_" + i);
            JSONObject st = stRef.get();
            require(st != null && "ready".equals(st.optString("state")), "dual_hop_status_not_ready_" + i);
            require(ExecutionSessionRegistry.get(instanceId) == session, "dual_hop_session_replaced_desk_" + i);
            require(session.guestPid() == initialGuestPid, "dual_hop_guest_pid_changed_desk_" + i);

            hops.put(new JSONObject()
                    .put("hop", i)
                    .put("guest_pid", session.guestPid())
                    .put("session_identity_preserved", System.identityHashCode(ExecutionSessionRegistry.get(instanceId)) == initialSessionIdentity)
                    .put("rendered_frames_after", rendererOf(resumedDesktop).getRenderedFrameCount())
                    .put("guest_state", st.optString("state")));
        }

        // 15s background dwell and automatic reconnect check.
        stage = "background_15s_reconnect";
        DesktopActivity desktopBeforeBg = requireDesktop();
        int framesBeforeBg = rendererOf(desktopBeforeBg).getRenderedFrameCount();
        device.pressHome();
        await(() -> activities.desktopPaused, UI_TIMEOUT_MS, "desktop_backgrounded");
        SystemClock.sleep(BACKGROUND_DWELL_MS);

        long resumeStartMs = SystemClock.elapsedRealtime();
        launchDesktopActivity();
        DesktopActivity desktopAfterBg = requireDesktop();
        await(() -> {
            DisplayChannel ch = session.displayChannel();
            return ch != null && ch.isConnected();
        }, FIRST_FRAME_TIMEOUT_MS, "bg_reconnect_channel_connected");
        nudgePointer(desktopAfterBg);
        await(() -> rendererOf(desktopAfterBg).getRenderedFrameCount() > framesBeforeBg,
                FIRST_FRAME_TIMEOUT_MS, "bg_reconnect_frame_incremented");
        long reconnectMs = SystemClock.elapsedRealtime() - resumeStartMs;

        require(ExecutionSessionRegistry.get(instanceId) == session, "bg_reconnect_session_replaced");
        require(session.guestPid() == initialGuestPid, "bg_reconnect_guest_pid_changed");

        return new JSONObject()
                .put("initial_guest_pid", initialGuestPid)
                .put("hops", hops)
                .put("background_dwell_ms", BACKGROUND_DWELL_MS)
                .put("background_reconnect_ms", reconnectMs)
                .put("frames_before_background", framesBeforeBg)
                .put("frames_after_background", rendererOf(desktopAfterBg).getRenderedFrameCount())
                .put("guest_pid_preserved", session.guestPid() == initialGuestPid);
    }

    // ------------------------------------------------------------------ 8. Audio Closed Loop

    private JSONObject runAudioClosedLoop() throws Exception {
        stage = "audio_closed_loop";
        String audioSocket = session.audioConsumerSocketName();
        require(audioSocket != null && audioSocket.matches(AUDIO_SOCKET_REGEX), "invalid_audio_socket_name");

        // Generate 4s 48kHz s16le stereo 440 Hz sine wave WAV in guest as desktop user (strictly single-line).
        W04GuestShell.CommandResult genRes = guestShell.run(
                W04GuestShell.asDesktopUser(
                        "python3 -c 'import math,struct,wave; sr=48000; dur=4; freq=440.0; "
                                + "w=wave.open(\"/tmp/w04_tone_440hz.wav\",\"wb\"); "
                                + "w.setnchannels(2); w.setsampwidth(2); w.setframerate(sr); "
                                + "w.writeframes(b\"\".join(struct.pack(\"<hh\", int(16000*math.sin(2*math.pi*freq*i/sr)), int(16000*math.sin(2*math.pi*freq*i/sr))) for i in range(sr*dur))); "
                                + "w.close()'"),
                25_000L);
        require(genRes.completed() && genRes.exitCode() == 0, "generate_tone_wav_failed");

        DesktopActivity desktop = requireDesktop();
        DesktopPeripheralController peripheral = desktop.peripheralControllerForQa();
        LowLatencyAudioPlayer player = peripheral != null ? peripheral.audioPlayerForQa() : null;

        // Pass 1: Direct abstract LocalSocket PCM capture (2s) while player is paused.
        if (player != null) {
            player.pause();
            player.stop();
            SystemClock.sleep(300L);
        }

        guestShell.run(W04GuestShell.asDesktopUser(
                "setsid -f paplay /tmp/w04_tone_440hz.wav </dev/null >/dev/null 2>&1"), 8_000L);

        long pcmBytes = 0L;
        long nonzeroBytes = 0L;
        double sumSquares = 0.0;
        long sampleCount = 0L;
        long firstByteLatencyMs = -1L;

        try (LocalSocket probeSock = new LocalSocket()) {
            long connectStartMs = SystemClock.elapsedRealtime();
            probeSock.connect(new LocalSocketAddress(audioSocket, LocalSocketAddress.Namespace.ABSTRACT));
            probeSock.setSoTimeout(3_000);
            InputStream in = probeSock.getInputStream();
            byte[] buf = new byte[4096];
            long captureDeadline = SystemClock.elapsedRealtime() + 2_200L;
            while (SystemClock.elapsedRealtime() < captureDeadline) {
                int read;
                try {
                    read = in.read(buf);
                } catch (IOException timeoutOrClosed) {
                    break;
                }
                if (read < 0) break;
                if (read == 0) continue;
                if (firstByteLatencyMs < 0) {
                    firstByteLatencyMs = SystemClock.elapsedRealtime() - connectStartMs;
                }
                pcmBytes += read;
                for (int i = 0; i < read; i++) {
                    if (buf[i] != 0) nonzeroBytes++;
                }
                int aligned = read & ~1;
                for (int i = 0; i < aligned; i += 2) {
                    short sample = (short) ((buf[i] & 0xFF) | (buf[i + 1] << 8));
                    sumSquares += (double) sample * (double) sample;
                    sampleCount++;
                }
            }
        }
        double rms = sampleCount > 0 ? Math.sqrt(sumSquares / sampleCount) : 0.0;
        // Let Pass 1 paplay finish before starting Pass 2.
        SystemClock.sleep(2_500L);

        // Pass 2: Real LowLatencyAudioPlayer speaker playback path.
        require(player != null, "low_latency_audio_player_null");
        long writtenBefore = player.getTotalWrittenBytes();
        long callsBefore = player.getTotalWriteCalls();
        onUi(() -> {
            player.start();
            peripheral.onForeground();
        });
        SystemClock.sleep(300L);

        W04GuestShell.CommandResult play2 = guestShell.run(
                W04GuestShell.asDesktopUser("paplay /tmp/w04_tone_440hz.wav"), 12_000L);
        require(play2.completed() && play2.exitCode() == 0, "speaker_paplay_failed");

        long writtenDelta = Math.max(0L, player.getTotalWrittenBytes() - writtenBefore);
        long callsDelta = Math.max(0L, player.getTotalWriteCalls() - callsBefore);
        AudioStreamContract.State playerState = player.state();
        boolean focusAllowed = player.getFocusHandler().isPlaybackAllowed();
        int trackPlayState = player.getAudioTrack().getPlayState();
        Log.i(TAG, "audio_diag pcmBytes=" + pcmBytes
                + " nonzeroBytes=" + nonzeroBytes
                + " rms=" + W04ProcSampler.round2(rms)
                + " playerState=" + playerState
                + " writtenDelta=" + writtenDelta
                + " callsDelta=" + callsDelta
                + " focusAllowed=" + focusAllowed
                + " trackPlayState=" + trackPlayState);

        require(pcmBytes > 0 && nonzeroBytes > 0 && rms > 50.0, "audio_pcm_silent_or_empty");
        require(playerState == AudioStreamContract.State.RUNNING && writtenDelta > 0, "audio_player_not_pumping");

        return new JSONObject()
                .put("audio_socket", audioSocket)
                .put("direct_socket_probe", new JSONObject()
                        .put("pcm_bytes", pcmBytes)
                        .put("nonzero_bytes", nonzeroBytes)
                        .put("rms", W04ProcSampler.round2(rms))
                        .put("first_byte_latency_ms", firstByteLatencyMs))
                .put("speaker_player", new JSONObject()
                        .put("state", playerState.name())
                        .put("focus_allowed", focusAllowed)
                        .put("track_play_state", trackPlayState)
                        .put("written_bytes_delta", writtenDelta)
                        .put("written_frames_delta", writtenDelta / 4L)
                        .put("write_calls_delta", callsDelta)
                        .put("watermark_ms", W04ProcSampler.round2(player.getCompensator().getWatermarkMs()))
                        .put("underrun_count", player.getCompensator().getUnderrunCount())
                        .put("dropped_frames_count", player.getCompensator().getDroppedFramesCount()));
    }

    // ------------------------------------------------------------------ 9. 2D ZRLE 3-Scenario Bench

    private JSONObject runPerformanceBenchmarks() throws Exception {
        stage = "perf_bench";
        DesktopActivity desktop = requireDesktop();
        DoubleBufferedRenderer renderer = rendererOf(desktop);
        DisplayChannel channel = session.displayChannel();
        require(channel != null && channel.isConnected(), "bench_channel_disconnected");

        DisplayChannel.FrameData front = renderer.getFrontBuffer();
        int frameW = front != null ? front.width() : renderer.getViewportWidth();
        int frameH = front != null ? front.height() : renderer.getViewportHeight();
        double refreshHz = onUi(() -> {
            Display display = desktop.surfaceControllerForQa().view().getDisplay();
            return display == null ? 60.0 : (double) display.getRefreshRate();
        });
        boolean zrleEnabled = (channel instanceof RfbDisplaySession rfb) && rfb.isExperimentalZrleEnabled();

        JSONObject scenarios = new JSONObject();
        scenarios.put("static", measureBenchScenario("static", desktop, channel, renderer, frameW, frameH));
        scenarios.put("terminal", measureBenchScenario("terminal", desktop, channel, renderer, frameW, frameH));
        scenarios.put("drag", measureBenchScenario("drag", desktop, channel, renderer, frameW, frameH));

        return new JSONObject()
                .put("bench_seconds", benchSeconds)
                .put("frame_width", frameW)
                .put("frame_height", frameH)
                .put("viewport_width", renderer.getViewportWidth())
                .put("viewport_height", renderer.getViewportHeight())
                .put("display_refresh_hz", W04ProcSampler.round2(refreshHz))
                .put("zrle_enabled", zrleEnabled)
                .put("renderer_label", "2D 软件渲染 (Pixman)")
                .put("scenarios", scenarios);
    }

    private JSONObject measureBenchScenario(
            String scenario,
            DesktopActivity desktop,
            DisplayChannel channel,
            DoubleBufferedRenderer renderer,
            int frameW,
            int frameH) throws Exception {
        guestShell.run("pkill -f 'w04-probe-foot' 2>/dev/null || true", 5_000L);
        SystemClock.sleep(500L);

        if ("terminal".equals(scenario)) {
            int duration = benchSeconds + 4;
            guestShell.run(W04GuestShell.asDesktopUser(
                    "setsid -f foot --app-id w04-probe-foot -e sh -c 'end=$(($(date +%s)+" + duration + ")); i=0; "
                            + "while [ \"$(date +%s)\" -lt \"$end\" ]; do "
                            + "printf \"W04_BENCH_%06d \\033[32mOK\\033[0m %s\\n\" \"$i\" \"$(date +%s.%N)\"; "
                            + "i=$((i+1)); done' </dev/null >/dev/null 2>&1"), 8_000L);
            SystemClock.sleep(800L);
        } else if ("drag".equals(scenario)) {
            guestShell.run(W04GuestShell.asDesktopUser(
                    "setsid -f foot --app-id w04-probe-foot -e sh -c 'echo W04_DRAG_WINDOW; sleep " + (benchSeconds + 5) + "' </dev/null >/dev/null 2>&1"),
                    8_000L);
            SystemClock.sleep(1_000L);
        }

        List<Long> frameArrivalNs = new ArrayList<>(512);
        List<Double> presentSamplesMs = new ArrayList<>(512);
        List<Double> dragInputToDisplayMs = new ArrayList<>(512);
        java.util.concurrent.atomic.AtomicLong pendingInputSendNs = new java.util.concurrent.atomic.AtomicLong(0L);
        DisplayChannel.FrameListener listener = frame -> {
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

        long rxBefore = (channel instanceof RfbDisplaySession rfb) ? rfb.totalReceivedFrames() : 0L;
        int renderedBefore = renderer.getRenderedFrameCount();
        int droppedBefore = renderer.getDroppedFrameCount();
        W04ProcSampler.CpuSnapshot cpuBefore = W04ProcSampler.sampleCpu();
        long startNs = System.nanoTime();

        channel.registerFrameListener(listener);
        try {
            long endMs = SystemClock.elapsedRealtime() + benchSeconds * 1_000L;
            if ("drag".equals(scenario)) {
                double baseX = frameW * 0.5;
                double baseY = frameH * 0.5;
                double ampX = Math.max(80.0, frameW * 0.18);
                double ampY = Math.max(40.0, frameH * 0.12);
                long ts = System.nanoTime();
                // Use labwc default Alt+Left drag from window center so the foot window always moves.
                channel.sendInputEvent(PointerEvent.motion(baseX, baseY, 0.0, 0.0, ts));
                channel.sendInputEvent(io.github.nyzeep.orchestella.runtime.contract.KeyEvent.press(
                        LINUX_KEY_LEFTALT, io.github.nyzeep.orchestella.runtime.contract.KeyEvent.MOD_ALT, ts + 500L));
                channel.sendInputEvent(PointerEvent.buttonDown(baseX, baseY, PointerEvent.BUTTON_LEFT, ts + 1_000L));
                double prevX = baseX;
                double prevY = baseY;
                int step = 0;
                try {
                    while (SystemClock.elapsedRealtime() < endMs) {
                        double angle = step * 0.18;
                        double nextX = Math.max(40.0, Math.min(frameW - 40.0, baseX + Math.sin(angle) * ampX));
                        double nextY = Math.max(40.0, Math.min(frameH - 40.0, baseY + Math.cos(angle) * ampY));
                        long motionSendNs = System.nanoTime();
                        pendingInputSendNs.compareAndSet(0L, motionSendNs);
                        channel.sendInputEvent(PointerEvent.motion(nextX, nextY, nextX - prevX, nextY - prevY, motionSendNs));
                        prevX = nextX;
                        prevY = nextY;
                        step++;
                        SystemClock.sleep(33L);
                    }
                } finally {
                    long endTs = System.nanoTime();
                    channel.sendInputEvent(PointerEvent.buttonUp(prevX, prevY, PointerEvent.BUTTON_LEFT, endTs));
                    channel.sendInputEvent(io.github.nyzeep.orchestella.runtime.contract.KeyEvent.release(
                            LINUX_KEY_LEFTALT, 0, endTs + 500L));
                }
            } else {
                while (SystemClock.elapsedRealtime() < endMs) {
                    SystemClock.sleep(200L);
                }
            }
        } finally {
            channel.unregisterFrameListener(listener);
            guestShell.run("pkill -f 'w04-probe-foot' 2>/dev/null || true", 5_000L);
        }

        long endNs = System.nanoTime();
        W04ProcSampler.CpuSnapshot cpuAfter = W04ProcSampler.sampleCpu();
        W04ProcSampler.CpuDelta cpuDelta = W04ProcSampler.diffCpu(cpuBefore, cpuAfter);
        W04ProcSampler.MemorySnapshot mem = W04ProcSampler.sampleMemory();

        long rxAfter = (channel instanceof RfbDisplaySession rfb) ? rfb.totalReceivedFrames() : 0L;
        int renderedDelta = Math.max(0, renderer.getRenderedFrameCount() - renderedBefore);
        int droppedDelta = Math.max(0, renderer.getDroppedFrameCount() - droppedBefore);
        double elapsedSec = Math.max(0.001, (endNs - startNs) / 1_000_000_000.0);

        long listenerFrames;
        double firstFrameMs = 0.0;
        double[] intervalsMs;
        synchronized (frameArrivalNs) {
            listenerFrames = frameArrivalNs.size();
            if (!frameArrivalNs.isEmpty()) {
                firstFrameMs = W04ProcSampler.round2(
                        Math.max(0L, frameArrivalNs.get(0) - startNs) / 1_000_000.0);
            }
            if (frameArrivalNs.size() >= 2) {
                intervalsMs = new double[frameArrivalNs.size() - 1];
                for (int i = 1; i < frameArrivalNs.size(); i++) {
                    intervalsMs[i - 1] = Math.max(0L, frameArrivalNs.get(i) - frameArrivalNs.get(i - 1)) / 1_000_000.0;
                }
            } else {
                intervalsMs = new double[0];
            }
        }
        long rxDelta = (channel instanceof RfbDisplaySession) ? Math.max(0L, rxAfter - rxBefore) : listenerFrames;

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
            double[] probeLatArr = samplePostWindowInputToDisplayLatencyMs(channel, frameW, frameH);
            inputToDisplayP50Ms = W04ProcSampler.percentile(probeLatArr, 0.50);
            inputToDisplayP95Ms = W04ProcSampler.percentile(probeLatArr, 0.95);
        }

        return new JSONObject()
                .put("duration_ms", (endNs - startNs) / 1_000_000L)
                .put("rx_frames", rxDelta)
                .put("rx_fps", W04ProcSampler.round2(rxDelta / elapsedSec))
                .put("presented_frames", renderedDelta)
                .put("presented_fps", W04ProcSampler.round2(renderedDelta / elapsedSec))
                .put("dropped_frames", droppedDelta)
                .put("first_frame_ms", firstFrameMs)
                .put("frame_interval_p50_ms", W04ProcSampler.percentile(intervalsMs, 0.50))
                .put("frame_interval_p95_ms", W04ProcSampler.percentile(intervalsMs, 0.95))
                .put("input_to_display_ms", inputToDisplayP50Ms)
                .put("input_to_display_p95_ms", inputToDisplayP95Ms)
                .put("present_ms", presentMs)
                .put("app_cpu_pct", cpuDelta.appCpuPct())
                .put("uml_cpu_pct", cpuDelta.umlCpuPct())
                .put("app_pss_mb", mem.appPssMb())
                .put("uml_rss_mb", mem.umlRssMb())
                .put("total_pss_mb", mem.totalPssMb())
                .put("uml_proc_count", mem.umlProcCount());
    }

    /**
     * Measures genuine input-to-display round-trip latency after a quiet 20s capture window
     * by launching a transient foot prompt, sending 5 real ASCII key taps, and timing
     * input dispatch -> next RFB frame arrival.
     */
    private double[] samplePostWindowInputToDisplayLatencyMs(DisplayChannel channel, int frameW, int frameH) {
        List<Double> samples = new ArrayList<>(5);
        try {
            guestShell.run(W04GuestShell.asDesktopUser(
                    "setsid -f foot --app-id w04-probe-foot -e sh -c 'cat >/dev/null' </dev/null >/dev/null 2>&1"),
                    6_000L);
            SystemClock.sleep(500L);
            java.util.concurrent.atomic.AtomicLong waitSendNs = new java.util.concurrent.atomic.AtomicLong(0L);
            java.util.concurrent.atomic.AtomicLong arrivedNs = new java.util.concurrent.atomic.AtomicLong(0L);
            DisplayChannel.FrameListener latListener = f -> {
                long now = System.nanoTime();
                long s = waitSendNs.get();
                if (s > 0L && now >= s) {
                    arrivedNs.compareAndSet(0L, now);
                }
            };
            channel.registerFrameListener(latListener);
            try {
                // Focus center of the foot window.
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
                        SystemClock.sleep(5L);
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

    // ------------------------------------------------------------------ 10. Clean Stop

    private JSONObject runStopOnlyPhase() throws Exception {
        stage = "stop_only";
        Path filesDir = target.getFilesDir().toPath();
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(filesDir.resolve("instances"));
        if (requestedInstanceId != null && !requestedInstanceId.isEmpty()) {
            instanceId = requestedInstanceId;
        } else {
            for (InstanceLifecycle.Instance inst : store.list()) {
                if (ExecutionSessionRegistry.get(inst.id()) != null) {
                    instanceId = inst.id();
                    break;
                }
            }
        }
        ExecutionSession running = instanceId != null ? ExecutionSessionRegistry.get(instanceId) : null;
        if (running instanceof UmlInstanceLauncher.Session uml) {
            session = uml;
            return stopInstanceCleanly();
        }
        return new JSONObject().put("stopped", true).put("already_stopped", true);
    }

    private JSONObject stopInstanceCleanly() throws Exception {
        stage = "stop_instance";
        long startMs = SystemClock.elapsedRealtime();
        DesktopActivity desktop = activities.desktop;
        if (desktop != null && !desktop.isFinishing() && !desktop.isDestroyed()) {
            onUi(desktop::finish);
            SystemClock.sleep(300L);
        }
        ExecutionSession live = instanceId != null ? ExecutionSessionRegistry.get(instanceId) : session;
        if ("server".equals(phase)) require(live != null && live == session, "server_session_changed");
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
        return new JSONObject()
                .put("stopped", true)
                .put("forced", forced)
                .put("stop_elapsed_ms", SystemClock.elapsedRealtime() - startMs);
    }

    // ------------------------------------------------------------------ Helpers

    private Path ownerFile() {
        return target.getCacheDir().toPath().resolve("w04-owner-" + runToken);
    }

    private void verifyServiceReboot(JSONObject results, boolean verifyLan, int seconds, boolean supervised,
            boolean requireScreenOff) throws Exception {
        Path files = target.getFilesDir().toPath();
        var store = new InstanceLifecycle.FileStore(files.resolve("instances"));
        Path root = store.load(instanceId).rootVolume();
        var status = new JSONObject();
        results.put("service", status);
        var progress = new JSONObject().put("phase", "server").put("run_token", runToken)
                .put("instance_id", instanceId).put("status", "incomplete").put("phases", results);
        status.put("background_target_s", seconds).put("supervised", supervised);
        if (requireScreenOff) status.put("require_screen_off", true);
        stage = "service_deploy";
        try (var service = new W04ServiceContinuity(instanceId, files, runToken, status)) {
            W04ServiceContinuity.Checkpoint checkpoint = () -> persistResult(progress.put("stage", stage));
            checkpoint.save();
            if (supervised) require(Files.isRegularFile(ownerFile()), "owner_cancelled");
            service.deploy(session, guestShell, checkpoint);
            if (verifyLan) {
                stage = "service_lan";
                checkpoint.save();
                service.verifyLan(target.getCacheDir().toPath(), runToken);
            }
            stage = "service_controls";
            checkpoint.save();
            service.verifyControls();
            stage = "service_background";
            require(device.pressHome(), "home_failed");
            BooleanSupplier background = () -> {
                String visible = device.getCurrentPackageName();
                return activities.started == 0 && visible != null && !visible.isBlank()
                        && !target.getPackageName().equals(visible);
            };
            await(background, UI_TIMEOUT_MS, "did_not_background");
            // UI Automator may have no active window once the screen sleeps.
            // Observe our own activities, including brief returns between samples.
            int starts = activities.startCount;
            service.backgroundChecks(target, seconds, requireScreenOff,
                    () -> activities.started == 0 && activities.startCount == starts,
                    supervised ? ownerFile() : null, checkpoint);
            if (supervised) require(Files.isRegularFile(ownerFile()), "owner_cancelled");
            var previous = session;
            persistResult(progress.put("stage", "first_stop"));
            var stopped = stopInstanceCleanly();
            results.put("first_stop", stopped);
            require(!stopped.getBoolean("forced"), "service_forced_stop");
            stage = "service_release";
            await(() -> {
                try {
                    return store.load(instanceId).state() == InstanceLifecycle.State.STOPPED
                            && !previous.isRuntimeAlive() && !InstanceLaunchGuard.isInFlight(instanceId)
                            && UmlInstanceLauncher.areLeasesReleased(instanceId, root);
                } catch (IOException transientError) {
                    return false;
                }
            }, 30_000L, "service_release_timeout");
            service.verifyListenerClosed();
            session = null;
            holder = null;
            guestShell = null;
            persistResult(progress.put("stage", "second_boot"));
            results.put("second_boot", ensureDesktopReady());
            stage = "service_recovery";
            checkpoint.save();
            require(session != previous, "same_runtime");
            service.verifyColdBoot(session, guestShell);
            stage = "service_cleanup";
            checkpoint.save();
        }
        persistResult(progress.put("stage", "final_stop"));
    }

    private void prepareDocker() throws Exception {
        BridgeClient bridge = session.bridgeClient();
        stage = "docker_status";
        JSONObject status = dockerStatus(bridge);
        require(!status.optBoolean("job_active") && !"ready".equals(status.optString("state")),
                "docker_already_in_use");
        if (!status.optBoolean("installed")) {
            stage = "docker_install";
            dockerAction(bridge, "INSTALL", "installed", INSTALL_TIMEOUT_MS);
        }
    }

    private void verifyDocker(JSONObject results) throws Exception {
        prepareDocker();
        BridgeClient bridge = session.bridgeClient();
        stage = "docker_start";
        JSONObject status = dockerAction(bridge, "START", "ready", 480_000L);
        JSONObject evidence = new JSONObject();
        for (String key : List.of("docker_daemon", "docker_seccomp", "container_info", "container_run",
                "container_dns", "container_tls", "container_volume", "container_port")) {
            require("verified".equals(status.optString(key)), "missing_" + key);
            evidence.put(key, true);
        }
        evidence.put("source", status.optString("docker_probe_source", "unknown"))
                .put("storage", status.optString("docker_storage")).put("cgroup", status.optString("docker_cgroup"));
        results.put("docker", evidence);
        stage = "docker_stop";
        dockerAction(bridge, "STOP", "installed", 120_000L);
    }

    private JSONObject dockerAction(BridgeClient bridge, String action, String expected, long timeoutMs) throws Exception {
        var response = bridge.feature(action, "docker-engine");
        require(response.accepted(), "docker_rejected_" + response.responseKind());
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        do {
            SystemClock.sleep(1500);
            JSONObject status = dockerStatus(bridge);
            String state = status.optString("state");
            if (status.optBoolean("job_active")) continue;
            if (expected.equals(state)) return status;
            if ("failed".equals(state) || "cancelled".equals(state)) {
                throw new ProbeFailure("docker_" + status.optString("phase") + "_" + status.optString("reason"));
            }
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new ProbeFailure("docker_timeout");
    }

    private JSONObject dockerStatus(BridgeClient bridge) throws Exception {
        var response = bridge.feature("STATUS", "docker-engine");
        require(response.accepted(), "docker_status_" + response.responseKind());
        return new JSONObject(response.payload());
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

    private void nudgePointer(DesktopActivity desktop) {
        DisplayChannel ch = session.displayChannel();
        if (ch == null || !ch.isConnected()) return;
        long ts = System.nanoTime();
        ch.sendInputEvent(PointerEvent.motion(200.0, 200.0, 5.0, 5.0, ts));
        ch.sendInputEvent(PointerEvent.motion(210.0, 210.0, 10.0, 10.0, ts + 5_000_000L));
    }

    private static void sendLinuxKeyTap(DisplayChannel channel, int linuxKey, int modifiers) {
        long ts = System.nanoTime();
        channel.sendInputEvent(io.github.nyzeep.orchestella.runtime.contract.KeyEvent.press(linuxKey, modifiers, ts));
        channel.sendInputEvent(io.github.nyzeep.orchestella.runtime.contract.KeyEvent.release(linuxKey, modifiers, ts + 2_000_000L));
    }

    private void dispatchSingleTap(WaylandSurfaceView surface, float x, float y) {
        onUi(() -> {
            long downTime = SystemClock.uptimeMillis();
            MotionEvent down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0);
            MotionEvent up = MotionEvent.obtain(downTime, downTime + 40L, MotionEvent.ACTION_UP, x, y, 0);
            try {
                surface.onTouchEvent(down);
                surface.onTouchEvent(up);
            } finally {
                down.recycle();
                up.recycle();
            }
            return null;
        });
    }

    private void dispatchSingleFingerDrag(
            WaylandSurfaceView surface, float x0, float y0, float x1, float y1, int steps) {
        onUi(() -> {
            long downTime = SystemClock.uptimeMillis();
            MotionEvent down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x0, y0, 0);
            try {
                surface.onTouchEvent(down);
                for (int i = 1; i <= steps; i++) {
                    float t = i / (float) steps;
                    float x = x0 + (x1 - x0) * t;
                    float y = y0 + (y1 - y0) * t;
                    MotionEvent move = MotionEvent.obtain(
                            downTime, downTime + i * 16L, MotionEvent.ACTION_MOVE, x, y, 0);
                    try {
                        surface.onTouchEvent(move);
                    } finally {
                        move.recycle();
                    }
                }
                MotionEvent up = MotionEvent.obtain(
                        downTime, downTime + (steps + 1) * 16L, MotionEvent.ACTION_UP, x1, y1, 0);
                try {
                    surface.onTouchEvent(up);
                } finally {
                    up.recycle();
                }
            } finally {
                down.recycle();
            }
            return null;
        });
    }

    private void dispatchTwoFingerTap(
            WaylandSurfaceView surface, float x0, float y0, float x1, float y1) {
        onUi(() -> {
            long downTime = SystemClock.uptimeMillis();
            MotionEvent e0 = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x0, y0, 0);
            MotionEvent e1 = obtainTwoFingerEvent(
                    downTime, downTime + 10L, MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    x0, y0, x1, y1);
            MotionEvent e2 = obtainTwoFingerEvent(
                    downTime, downTime + 55L, MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    x0, y0, x1, y1);
            MotionEvent e3 = MotionEvent.obtain(downTime, downTime + 65L, MotionEvent.ACTION_UP, x0, y0, 0);
            try {
                surface.onTouchEvent(e0);
                surface.onTouchEvent(e1);
                surface.onTouchEvent(e2);
                surface.onTouchEvent(e3);
            } finally {
                e0.recycle();
                e1.recycle();
                e2.recycle();
                e3.recycle();
            }
            return null;
        });
    }

    private boolean dispatchTwoFingerScroll(
            WaylandSurfaceView surface, float x0, float y0, float x1, float y1, float dy) {
        return onUi(() -> {
            long downTime = SystemClock.uptimeMillis();
            MotionEvent e0 = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x0, y0, 0);
            MotionEvent e1 = obtainTwoFingerEvent(
                    downTime, downTime + 10L, MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    x0, y0, x1, y1);
            boolean handled = false;
            try {
                surface.onTouchEvent(e0);
                surface.onTouchEvent(e1);
                for (int i = 1; i <= 4; i++) {
                    float offset = dy * (i / 4f);
                    MotionEvent move = obtainTwoFingerEvent(
                            downTime, downTime + 20L + i * 16L, MotionEvent.ACTION_MOVE,
                            x0, y0 + offset, x1, y1 + offset);
                    try {
                        handled |= surface.onTouchEvent(move);
                    } finally {
                        move.recycle();
                    }
                }
                MotionEvent up2 = obtainTwoFingerEvent(
                        downTime, downTime + 110L, MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                        x0, y0 + dy, x1, y1 + dy);
                MotionEvent up1 = MotionEvent.obtain(downTime, downTime + 120L, MotionEvent.ACTION_UP, x0, y0 + dy, 0);
                try {
                    surface.onTouchEvent(up2);
                    surface.onTouchEvent(up1);
                } finally {
                    up2.recycle();
                    up1.recycle();
                }
            } finally {
                e0.recycle();
                e1.recycle();
            }
            return handled;
        });
    }

    private static MotionEvent obtainTwoFingerEvent(
            long downTime, long eventTime, int action, float x0, float y0, float x1, float y1) {
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[] {
            new MotionEvent.PointerProperties(), new MotionEvent.PointerProperties()
        };
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
        props[1].id = 1;
        props[1].toolType = MotionEvent.TOOL_TYPE_FINGER;

        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[] {
            new MotionEvent.PointerCoords(), new MotionEvent.PointerCoords()
        };
        coords[0].x = x0;
        coords[0].y = y0;
        coords[0].pressure = 1f;
        coords[0].size = 1f;
        coords[1].x = x1;
        coords[1].y = y1;
        coords[1].pressure = 1f;
        coords[1].size = 1f;

        return MotionEvent.obtain(downTime, eventTime, action, 2, props, coords,
                0, 0, 1f, 1f, 0, 0, 0, 0);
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
        volatile int started;
        volatile int startCount;
        volatile DesktopActivity desktop;
        volatile boolean desktopPaused;
        volatile TerminalActivity terminal;
        volatile boolean terminalPaused;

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
            } else if (activity instanceof TerminalActivity t) {
                terminal = t;
                terminalPaused = false;
            }
        }

        @Override
        public void onActivityPaused(Activity activity) {
            if (activity == desktop) {
                desktopPaused = true;
            } else if (activity == terminal) {
                terminalPaused = true;
            }
        }

        @Override public void onActivityStarted(Activity activity) { started++; startCount++; }
        @Override public void onActivityStopped(Activity activity) { started--; }
        @Override public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

        @Override
        public void onActivityDestroyed(Activity activity) {
            if (activity == desktop) {
                desktop = null;
                desktopPaused = true;
            } else if (activity == terminal) {
                terminal = null;
                terminalPaused = true;
            }
        }
    }
}
