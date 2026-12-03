package io.github.nyzeep.orchestella;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;
import android.view.Display;
import android.view.WindowManager;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.BySelector;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;
import androidx.test.uiautomator.Until;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle;
import io.github.nyzeep.orchestella.terminal.MultiTerminalSessionManager;
import io.github.nyzeep.orchestella.terminal.TerminalScreenModel;
import io.github.nyzeep.orchestella.terminal.TerminalSessionInstance;
import io.github.nyzeep.orchestella.ui.theme.ThemeStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Runs marked stimuli through the real terminal view and a dedicated UML VM in qa.w03. */
public final class W03TerminalExperienceProbe extends Instrumentation {
    private static final String QA_PACKAGE = "io.github.nyzeep.orchestella.qa.w03";
    private static final String SCHEMA = "orchestella-w03-terminal-probe-v1";
    private static final String SCHEMA_V2 = "orchestella-w03-terminal-probe-v2";
    private static final String SUITE_V1 = "v1";
    private static final String SUITE_PTY_E2E = "pty-e2e";
    private static final long BOOT_TIMEOUT_MS = 720_000;
    private static final long UI_TIMEOUT_MS = 12_000;
    private static final long STIMULUS_TIMEOUT_MS = 8_000;
    private static final long REATTACH_BG_DWELL_MS = 30_000;
    private static final String TYPING_KEYS = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final int TYPING_SAMPLES = 100;
    private static final int FLOOD_BURSTS = 8;
    private static final int FLOOD_LINES_PER_BURST = 512;
    private static final int SCROLL_LINES = 2_200;
    private static final int DECSET_2026_BURSTS = 4;
    private static final int DECSET_2026_FRAMES_PER_BURST = 6;
    private static final int DECSET_2026_TOTAL_FRAMES = DECSET_2026_BURSTS * DECSET_2026_FRAMES_PER_BURST;
    private static final int[] V2_FONT_STEPS = {12, 18, 14};
    private static final String[] UML_PROC_MARKERS = {
        "libuml_kernel", "libuml_stub", "libuml_net", "libuml_passt"
    };
    private static final String[] ALPINE_APK_FIXTURE_FILES = {
        "keys/orchestella-w0206-test@orchestella.local.rsa.pub",
        "repo/aarch64/APKINDEX.tar.gz",
        "repo/aarch64/orchestella-probe-1.0.0-r0.apk"
    };

    private Bundle arguments;
    private Context target;
    private UiDevice device;
    private String token;
    private boolean ptyE2e;
    private String requestedInstanceId;
    private String distro;
    private String profile;
    private boolean canvas;
    private JSONObject lifecycleChecks;
    private String stage = "arguments";
    private String instanceId;
    private int markerSerial;
    private PersistentTerminalSessionPool.SessionHolder holder;
    private W03TerminalIoTrace io;
    private W03TerminalFrames frames;
    private final TerminalLifecycle terminal = new TerminalLifecycle();

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        this.arguments = arguments == null ? new Bundle() : arguments;
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            target = getTargetContext();
            require(BuildConfig.IS_ISOLATED_QA_BUILD && QA_PACKAGE.equals(target.getPackageName()), "package");
            token = arguments.getString("run_token", "");
            String suite = arguments.getString("suite", SUITE_V1);
            requestedInstanceId = arguments.getString("instance_id", "");
            String renderer = arguments.getString("renderer", "");
            distro = arguments.getString("distro", "");
            profile = arguments.getString("profile", "");
            require(token.matches("[0-9a-f]{32}"), "run_token");
            require(SUITE_V1.equals(suite) || SUITE_PTY_E2E.equals(suite), "suite");
            require(requestedInstanceId.isEmpty() || requestedInstanceId.matches("[A-Za-z0-9._-]{1,64}"), "instance_id");
            require("textview".equals(renderer) || "canvas".equals(renderer), "renderer");
            require(("alpine".equals(distro) && "fast".equals(profile))
                    || (List.of("ubuntu", "debian").contains(distro) && "full".equals(profile)), "guest");
            ptyE2e = SUITE_PTY_E2E.equals(suite);
            canvas = "canvas".equals(renderer);
            lifecycleChecks = ptyE2e ? new JSONObject() : null;

            JSONObject phases = run(distro, canvas);
            JSONObject payload = new JSONObject();
            if (ptyE2e) {
                payload.put("schema", SCHEMA_V2).put("suite", SUITE_PTY_E2E).put("run_token", token)
                        .put("renderer", renderer).put("distro", distro).put("profile", profile)
                        .put("phases", phases).put("lifecycle_checks", lifecycleChecks);
            } else {
                payload.put("schema", SCHEMA).put("run_token", token).put("renderer", renderer)
                        .put("distro", distro).put("profile", profile).put("phases", phases);
            }
            result.putString("w03_terminal_result", payload.toString());
            finish(Activity.RESULT_OK, result);
        } catch (Exception failure) {
            result.putString("w03_stage", stage);
            result.putString("w03_error", failure instanceof ProbeFailure
                    ? failure.getMessage() : failure.getClass().getSimpleName());
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private JSONObject run(String distro, boolean canvas) throws Exception {
        stage = "boot";
        device = UiDevice.getInstance(this);
        Application application = (Application) target.getApplicationContext();
        SettingsManager settings = new SettingsManager(target);
        ThemeStore theme = new ThemeStore(target);
        boolean previousCanvas = settings.isTerminalCanvasRendererEnabled();
        boolean previousKeepScreenOn = settings.isTerminalKeepScreenOn();
        int previousFont = theme.terminalFontSizeSp();
        ExecutionSession owned = null;
        application.registerActivityLifecycleCallbacks(terminal);
        try {
            wakeAndUnlock();
            settings.setTerminalCanvasRendererEnabled(canvas);
            settings.setTerminalKeepScreenOn(true);
            instanceId = ensureInstance(distro).id();
            require(ExecutionSessionRegistry.get(instanceId) == null, "runtime_already_running");
            target.startActivity(new Intent(target, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("action_launch_instance_id", instanceId));
            await(() -> ExecutionSessionRegistry.get(instanceId) != null, BOOT_TIMEOUT_MS, "uml_boot");
            owned = ExecutionSessionRegistry.get(instanceId);
            require(owned instanceof UmlInstanceLauncher.Session, "unexpected_runtime");
            await(() -> (holder = PersistentTerminalSessionPool.getInstance().getHolder(instanceId)) != null,
                    UI_TIMEOUT_MS, "holder");
            await(() -> onUi(this::attachedView) != null, UI_TIMEOUT_MS, "terminal_attach");
            require(onUi(() -> view().isCanvasRenderingEnabled()) == canvas, "renderer_not_applied");
            io = new W03TerminalIoTrace();
            holder.setIoProbe(io);
            TerminalActivity activity = terminal.current;
            int originalOrientation = onUi(activity::getRequestedOrientation);
            try (W03TerminalFrames collector = onUi(() ->
                    new W03TerminalFrames(activity.getWindow(), view().getDisplay()))) {
                frames = collector;
                awaitShell();
                return measure(theme, previousFont);
            } finally {
                runOnMainSync(() -> {
                    if (!activity.isDestroyed()) activity.setRequestedOrientation(originalOrientation);
                });
            }
        } finally {
            if (io != null) holder.setIoProbe(null);
            application.unregisterActivityLifecycleCallbacks(terminal);
            theme.setTerminalFontSizeSp(previousFont);
            settings.setTerminalCanvasRendererEnabled(previousCanvas);
            settings.setTerminalKeepScreenOn(previousKeepScreenOn);
            if (owned != null && ExecutionSessionRegistry.get(instanceId) == owned) {
                String measurementStage = stage;
                stage = "cleanup";
                TerminalActivity.requestInstancePower(instanceId, owned, true);
                ExecutionSession stopped = owned;
                await(() -> ExecutionSessionRegistry.get(instanceId) != stopped, UI_TIMEOUT_MS, "runtime_stop");
                stage = measurementStage;
            }
        }
    }

    private void wakeAndUnlock() throws Exception {
        device.wakeUp();
        KeyguardManager keyguard = target.getSystemService(KeyguardManager.class);
        if (keyguard == null || !keyguard.isKeyguardLocked()) return;
        require(!keyguard.isDeviceLocked(), "unlock_qa_device_before_running");
        device.executeShellCommand("wm dismiss-keyguard");
        await(() -> !keyguard.isKeyguardLocked(), UI_TIMEOUT_MS, "qa_keyguard");
    }

    private InstanceLifecycle.Instance ensureInstance(String distro) throws IOException {
        Path files = target.getFilesDir().toPath();
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(files.resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        Path roots = files.resolve("w03-terminal-roots");
        IsolatedQaExecutionEntry qa = new IsolatedQaExecutionEntry();
        String requestedId = requestedInstanceId == null || requestedInstanceId.isEmpty()
                ? null : requestedInstanceId;
        return switch (distro) {
            case "alpine" -> qa.ensurePersistentAlpineInstance(store, controller, roots, requestedId);
            case "ubuntu" -> qa.ensurePersistentUbuntuInstance(store, controller, roots, requestedId);
            case "debian" -> qa.ensurePersistentDebianInstance(store, controller, roots, requestedId);
            default -> throw new IllegalArgumentException("unsupported guest");
        };
    }

    private void awaitShell() throws Exception {
        stage = "shell_ready";
        await(() -> holder.getScreenModel().hasObservedShellPrompt(), BOOT_TIMEOUT_MS, "shell_prompt");
        require(command("").complete(), "shell_echo");
    }

    private JSONObject measure(ThemeStore theme, int previousFont) throws Exception {
        JSONObject phases = new JSONObject();
        phases.put("typing", phase("typing", this::typing));
        phases.put("color_flood", phase("color_flood", this::colorFlood));
        if (ptyE2e) {
            preparePkgOutput();
            phases.put("pkg_output", phase("pkg_output", this::pkgOutput));
            phases.put("flood_ctrl_c", phase("flood_ctrl_c", this::floodCtrlC));
            phases.put("sync_osc133", phase("sync_osc133", this::syncOsc133));
        }
        phases.put("scroll_2000", phase("scroll_2000", this::scrollHistory));
        phases.put("landscape", phase("landscape", samples -> orient(true, samples)));
        phases.put("portrait", phase("portrait", samples -> orient(false, samples)));
        phases.put("font_resize", phase("font_resize", samples -> {
            if (ptyE2e) resizeFontV2(theme, previousFont, samples);
            else resizeFont(theme, previousFont, samples);
        }));
        phases.put("session_switch", phase("session_switch",
                ptyE2e ? this::switchSessionsV2 : this::switchSessions));
        phases.put("reattach", phase("reattach",
                ptyE2e ? this::reattachV2 : this::reattach));
        return phases;
    }

    private JSONObject phase(String name, Workload workload) throws Exception {
        stage = name;
        JSONObject start = snapshot();
        io.beginPhase();
        double refreshHz = start.getDouble("refresh_hz");
        frames.begin(refreshHz);
        List<W03TerminalLatency.Trial> samples = new ArrayList<>();
        workload.run(samples);
        JSONObject frameReport = frames.end();
        JSONObject queue = io.endPhase().toJson();
        JSONObject end = snapshot();
        require(W03TerminalFrames.sameRefreshRate(refreshHz, end.getDouble("refresh_hz")), "refresh_rate_changed");
        W03TerminalLatency.Summary summary = W03TerminalLatency.summarize(samples);
        require(!samples.isEmpty() && 10 * summary.submitToPresent().count() >= 9 * samples.size(),
                "insufficient_latency_coverage");
        require(summary.writeToEcho().count() > 0, "no_ordered_write_to_echo");
        require(frameReport.getInt("count") > 0, "no_frame_samples");
        JSONObject latency = new JSONObject()
                .put("submit_to_write", W03TerminalFrames.quantileJson(summary.submitToWrite()))
                .put("write_to_echo", W03TerminalFrames.quantileJson(summary.writeToEcho()))
                .put("echo_to_present", W03TerminalFrames.quantileJson(summary.echoToPresent()))
                .put("submit_to_present", W03TerminalFrames.quantileJson(summary.submitToPresent()));
        return new JSONObject().put("latency", latency).put("queue", queue).put("frames", frameReport)
                .put("start", start).put("end", end).put("attempted", samples.size())
                .put("incomplete", summary.incomplete()).put("write_echo_overlaps", summary.writeEchoOverlaps());
    }

    private void colorFlood(List<W03TerminalLatency.Trial> samples) throws Exception {
        String flood = printLoop(FLOOD_LINES_PER_BURST, "\\033[38;5;%dmcolor %04d\\033[0m", true);
        for (int i = 0; i < FLOOD_BURSTS; i++) {
            // The response fence follows each uninterrupted guest burst on the same PTY.
            samples.add(command(flood));
        }
    }

    private void pkgOutput(List<W03TerminalLatency.Trial> samples) throws Exception {
        switch (distro) {
            case "alpine" -> pkgOutputAlpine(samples);
            case "debian" -> pkgOutputDebian(samples);
            case "ubuntu" -> pkgOutputUbuntu(samples);
            default -> throw new ProbeFailure("unsupported_pkg_distro");
        }
    }

    private void preparePkgOutput() throws Exception {
        if (!"alpine".equals(distro)) {
            return;
        }
        stage = "pkg_output_stage";
        Path fixturesDir = target.getFilesDir().toPath().resolve("w0206-apk-fixtures");
        for (String rel : ALPINE_APK_FIXTURE_FILES) {
            require(Files.isRegularFile(fixturesDir.resolve(rel)), "alpine_apk_fixtures_missing");
        }
        String initMarker = nextMarker();
        String initCmd = "rm -rf /tmp/w0206-apk-fix && mkdir -p /tmp/w0206-apk-fix/keys /tmp/w0206-apk-fix/repo/aarch64 "
                + "&& printf '/tmp/w0206-apk-fix/repo\\n' > /tmp/w0206-apk-fix/repositories "
                + "&& (apk --no-network del orchestella-probe >/dev/null 2>&1 || true) "
                + "&& { " + printMarker(initMarker) + "}\n";
        require(sample(initCmd, initMarker, 30_000).complete(), "alpine_apk_stage_init");

        for (String rel : ALPINE_APK_FIXTURE_FILES) {
            byte[] raw = Files.readAllBytes(fixturesDir.resolve(rel));
            String b64 = Base64.encodeToString(raw, Base64.NO_WRAP);
            String clrMarker = nextMarker();
            require(sample(": > /tmp/w0206-apk-fix/.f.b64 && { " + printMarker(clrMarker) + "}\n",
                    clrMarker, 15_000).complete(), "alpine_apk_stage_clear");
            for (int off = 0; off < b64.length(); off += 512) {
                String chunk = b64.substring(off, Math.min(b64.length(), off + 512));
                String chunkMarker = nextMarker();
                require(sample("printf '%s' '" + chunk + "' >> /tmp/w0206-apk-fix/.f.b64 && { "
                        + printMarker(chunkMarker) + "}\n", chunkMarker, 15_000).complete(),
                        "alpine_apk_stage_chunk");
            }
            String decMarker = nextMarker();
            require(sample("base64 -d /tmp/w0206-apk-fix/.f.b64 > "
                    + shellQuote("/tmp/w0206-apk-fix/" + rel)
                    + " && rm -f /tmp/w0206-apk-fix/.f.b64 && { " + printMarker(decMarker) + "}\n",
                    decMarker, 15_000).complete(), "alpine_apk_stage_decode");
        }
    }

    private void pkgOutputAlpine(List<W03TerminalLatency.Trial> samples) throws Exception {
        String marker = nextMarker();
        String apkCmd = "apk --no-network --no-cache --repositories-file /tmp/w0206-apk-fix/repositories "
                + "--keys-dir /tmp/w0206-apk-fix/keys add orchestella-probe "
                + "&& /usr/local/bin/orchestella-apk-probe "
                + "&& apk -v info "
                + "&& apk --no-network del orchestella-probe "
                + "&& rm -rf /tmp/w0206-apk-fix "
                + "&& { " + printMarker(marker) + "}\n";
        W03TerminalLatency.Trial apkTrial = sample(apkCmd, marker, 60_000);
        require(apkTrial.complete(), "pkg_output_alpine");
        samples.add(apkTrial);
        samples.add(command(""));
        samples.add(command(""));
        lifecycleChecks.put("pkg_mode", "alpine-offline-apk");
        lifecycleChecks.put("pkg_ok", true);
    }

    private void pkgOutputDebian(List<W03TerminalLatency.Trial> samples) throws Exception {
        Path fixturesDir = target.getFilesDir().toPath().resolve("w0104-fixtures");
        require(Files.isRegularFile(fixturesDir.resolve("w0104-lock.json")), "debian_apt_fixtures_missing");
        String hostFixturesPath = fixturesDir.toAbsolutePath().toString();
        String marker = nextMarker();
        String script = "FIX=\"$1\"; "
                + "cleanup() { rm -f /etc/apt/sources.list.d/w0104-offline.list; "
                + "umount /mnt/w0104-fixtures 2>/dev/null || true; }; "
                + "trap cleanup EXIT; "
                + "mkdir -p /mnt/w0104-fixtures; "
                + "mountpoint -q /mnt/w0104-fixtures "
                + "|| mount -t hostfs -o \"hostfs=$FIX\" none /mnt/w0104-fixtures "
                + "|| LIBMOUNT_FORCE_MOUNT2=always mount -t hostfs -o \"$FIX\" none /mnt/w0104-fixtures; "
                + "test -r /mnt/w0104-fixtures/w0104-lock.json; "
                + "printf \"deb [signed-by=/mnt/w0104-fixtures/apt-repo/qa-w0104-archive.gpg] "
                + "file:///mnt/w0104-fixtures/apt-repo trixie main\\n\" > /etc/apt/sources.list.d/w0104-offline.list; "
                + "apt-get update -o Dir::Etc::sourcelist=/etc/apt/sources.list.d/w0104-offline.list "
                + "-o Dir::Etc::sourceparts=- -o Acquire::AllowInsecureRepositories=false "
                + "-o Acquire::AllowDowngradeToInsecureRepositories=false "
                + "-o APT::Get::AllowUnauthenticated=false </dev/null; "
                + "DEBIAN_FRONTEND=noninteractive apt-get install -y --reinstall --no-install-recommends "
                + "-o Dpkg::Progress-Fancy=1 -o APT::Color=1 "
                + "-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold "
                + "-o Dir::Etc::sourcelist=/etc/apt/sources.list.d/w0104-offline.list -o Dir::Etc::sourceparts=- "
                + "-o APT::Get::AllowUnauthenticated=false "
                + "docker.io docker-cli containerd runc iptables nftables ca-certificates python3 </dev/null";
        String aptCmd = "SU=$([ \"$(id -u)\" -eq 0 ] || echo sudo); $SU sh -ec "
                + shellQuote(script) + " _ " + shellQuote(hostFixturesPath)
                + " && { " + printMarker(marker) + "}\n";
        W03TerminalLatency.Trial aptTrial = sample(aptCmd, marker, 300_000);
        require(aptTrial.complete(), "pkg_output_debian");
        samples.add(aptTrial);
        samples.add(command(""));
        samples.add(command(""));
        lifecycleChecks.put("pkg_mode", "debian-offline-apt");
        lifecycleChecks.put("pkg_ok", true);
    }

    private void pkgOutputUbuntu(List<W03TerminalLatency.Trial> samples) throws Exception {
        String marker = nextMarker();
        String script = "apt-get update -o Acquire::AllowInsecureRepositories=false "
                + "-o APT::Get::AllowUnauthenticated=false </dev/null; "
                + "DEBIAN_FRONTEND=noninteractive apt-get install -y --reinstall --no-install-recommends "
                + "-o Dpkg::Progress-Fancy=1 -o APT::Color=1 "
                + "-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold "
                + "curl </dev/null";
        String aptCmd = "SU=$([ \"$(id -u)\" -eq 0 ] || echo sudo); $SU sh -ec "
                + shellQuote(script) + " && { " + printMarker(marker) + "}\n";
        W03TerminalLatency.Trial aptTrial = sample(aptCmd, marker, 240_000);
        require(aptTrial.complete(), "pkg_output_ubuntu");
        samples.add(aptTrial);
        samples.add(command(""));
        samples.add(command(""));
        lifecycleChecks.put("pkg_mode", "ubuntu-online-apt");
        lifecycleChecks.put("pkg_ok", true);
    }

    private void floodCtrlC(List<W03TerminalLatency.Trial> samples) throws Exception {
        String interruptMarker = nextMarker();
        String tail = interruptMarker.substring(5, interruptMarker.length() - 1);
        String floodCmd = "( trap \"printf '\\r\\n[%s%s]\\r\\n' 'w03_' '" + tail + "'; exit 130\" INT; "
                + "i=0; while [ \"$i\" -lt 200000 ]; do "
                + "printf '\\033[38;5;%dmflood %06d\\033[0m\\n' \"$((i%216+16))\" \"$i\"; i=$((i+1)); done; "
                + "printf '%s%s\\n' 'W03_FLOOD_' 'UNINTERRUPTED' )\n";
        long charsBefore = io.currentPhasePumpChars();
        onUi(() -> view().sendTerminalText(floodCmd));
        await(() -> io.currentPhasePumpChars() - charsBefore >= 8_192, 10_000, "flood_stream_active");
        W03TerminalLatency.Trial interrupt = sample("\u0003", interruptMarker, STIMULUS_TIMEOUT_MS);
        require(interrupt.complete(), "ctrl_c_interrupt");
        require(!holder.getScreenModel().snapshot().text().contains("W03_FLOOD_UNINTERRUPTED"),
                "flood_uninterrupted");
        Double ctrlCLatencyMs = W03TerminalLatency.summarize(List.of(interrupt)).submitToPresent().p50Ms();
        require(ctrlCLatencyMs != null, "ctrl_c_latency_missing");
        lifecycleChecks.put("ctrl_c_interrupted_early", true);
        lifecycleChecks.put("ctrl_c_latency_ms", ctrlCLatencyMs);
        samples.add(interrupt);
        samples.add(command(""));
        samples.add(command(""));
    }

    private void syncOsc133(List<W03TerminalLatency.Trial> samples) throws Exception {
        String burst = "f=0; while [ \"$f\" -lt " + DECSET_2026_FRAMES_PER_BURST + " ]; do "
                + "printf '\\033[?2026h'; "
                + "l=0; while [ \"$l\" -lt 8 ]; do "
                + "printf '\\033[38;5;%dmsync f%02d l%02d\\033[0m\\n' \"$(((f*8+l)%216+16))\" \"$f\" \"$l\"; "
                + "l=$((l+1)); done; "
                + "printf '\\033[?2026l'; f=$((f+1)); done; ";
        for (int b = 0; b < DECSET_2026_BURSTS; b++) {
            samples.add(command(burst));
        }
        for (int i = 0; i < 12; i++) {
            samples.add(command("echo w03_blk_" + i + "; "));
        }
        int blocks = holder.getScreenModel().displaySnapshot().commandLineRanges().size();
        if ("full".equals(profile)) {
            require(blocks >= 6, "osc133_command_blocks");
        }
        lifecycleChecks.put("osc133_command_blocks", blocks);
        lifecycleChecks.put("decset_2026_frames", DECSET_2026_TOTAL_FRAMES);
    }

    private void typing(List<W03TerminalLatency.Trial> samples) throws Exception {
        String ready = nextMarker();
        String command = "oe_tty=$(stty -g) && stty -icanon -echo min 1 time 0 && { "
                + printMarker(ready) + "dd bs=1 count=" + TYPING_SAMPLES
                + " 2>/dev/null; stty \"$oe_tty\"; }";
        require(sample(command + "\n", ready, STIMULUS_TIMEOUT_MS).complete(), "typing_ready");
        // The foreground reader copies individual bytes back through UML's real PTY.
        // It has exclusive input until its fixed byte count has been read.
        long nextKey = SystemClock.elapsedRealtime();
        for (int i = 0; i < TYPING_SAMPLES; i++) {
            String key = String.valueOf(TYPING_KEYS.charAt(i % TYPING_KEYS.length()));
            long remaining = nextKey - SystemClock.elapsedRealtime();
            if (remaining > 0) SystemClock.sleep(remaining);
            nextKey = SystemClock.elapsedRealtime() + 100;
            W03TerminalLatency.Trial trial = sample(key, key, 1_500);
            samples.add(trial);
            require(trial.hasEcho(), "typing_echo");
        }
        require(command("").complete(), "typing_shell_return");
    }

    private void scrollHistory(List<W03TerminalLatency.Trial> samples) throws Exception {
        TerminalScreenModel model = holder.getScreenModel();
        long historyAtStart = totalHistory(model.snapshot());
        W03TerminalLatency.Trial load = command(printLoop(SCROLL_LINES, "row %04d", false));
        require(load.complete(), "history_load");
        TerminalScreenModel.Snapshot history = model.snapshot();
        // Wide terminals hit the cell cap before retaining 2,000 rows.
        require(totalHistory(history) - historyAtStart >= 2_000
                && history.historyRows >= model.historyRowCapacity(), "history_load_size");
        Rect area = onUi(() -> {
            Rect bounds = new Rect();
            view().getGlobalVisibleRect(bounds);
            return bounds;
        });
        require(area.height() > 100, "history_viewport");
        int before = onUi(() -> view().getScrollY());
        String marker = nextMarker();
        W03TerminalLatency.Trial duringScroll = send("sleep 1; " + printMarker(marker) + "\n", marker);
        int delta = area.height() / 4;
        long dragStart = SystemClock.elapsedRealtimeNanos();
        require(device.swipe(area.centerX(), area.centerY() - delta, area.centerX(), area.centerY() + delta, 400),
                "history_swipe");
        long dragEnd = SystemClock.elapsedRealtimeNanos();
        await(duringScroll::hasEcho, STIMULUS_TIMEOUT_MS, "history_scroll_echo");
        require(duringScroll.echoedBetween(dragStart, dragEnd), "echo_outside_history_drag");
        await(() -> onUi(() -> view().getScrollY()) < before, UI_TIMEOUT_MS, "history_scroll_position");
        runOnMainSync(() -> view().scrollTo(0, 0));
        await(() -> onUi(() -> view().getScrollY()) == 0, UI_TIMEOUT_MS, "history_start");
        await(() -> onUi(() -> {
            view().scrollToBottom();
            return !view().canScrollVertically(1);
        }), UI_TIMEOUT_MS, "history_end");
        await(duringScroll::complete, STIMULUS_TIMEOUT_MS, "history_echo_drawn");
        io.clearTrial();
        samples.add(duringScroll);
        samples.add(load);
        samples.add(command(""));
    }

    private static long totalHistory(TerminalScreenModel.Snapshot snapshot) {
        return snapshot.evictedHistoryRows + snapshot.historyRows;
    }

    private void orient(boolean landscape, List<W03TerminalLatency.Trial> samples) throws Exception {
        int orientation = landscape ? Configuration.ORIENTATION_LANDSCAPE : Configuration.ORIENTATION_PORTRAIT;
        int request = landscape ? ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        runOnMainSync(() -> terminal.current.setRequestedOrientation(request));
        await(() -> onUi(() -> attachedView() != null
                && attachedView().getHeight() > 100
                && terminal.current.getResources().getConfiguration().orientation == orientation
                && (terminal.current.getWindow().getDecorView().getWidth()
                    > terminal.current.getWindow().getDecorView().getHeight()) == landscape),
                UI_TIMEOUT_MS, "orientation");
        // Wait briefly for any IME/insets transition to finish settling viewport dimensions.
        SystemClock.sleep(250);
        awaitGuestSize();
        if (ptyE2e) {
            lifecycleChecks.put(landscape ? "stty_landscape_match" : "stty_portrait_match", true);
        }
        collectEchoes(samples);
    }

    private void resizeFont(ThemeStore theme, int previousFont, List<W03TerminalLatency.Trial> samples)
            throws Exception {
        int originalColumns = onUi(() -> view().getTerminalColumns());
        int requested = previousFont >= 20 ? 12 : 22;
        theme.setTerminalFontSizeSp(requested);
        await(() -> onUi(() -> view().getTerminalColumns()) != originalColumns, UI_TIMEOUT_MS, "font_grow");
        awaitGuestSize();
        collectEchoes(samples);
        theme.setTerminalFontSizeSp(previousFont);
        await(() -> onUi(() -> view().getTerminalColumns()) == originalColumns, UI_TIMEOUT_MS, "font_restore");
        awaitGuestSize();
        collectEchoes(samples);
    }

    private void resizeFontV2(ThemeStore theme, int previousFont, List<W03TerminalLatency.Trial> samples)
            throws Exception {
        int currentSp = previousFont;
        int currentCols = onUi(() -> view().getTerminalColumns());
        JSONArray verified = new JSONArray();
        for (int sp : V2_FONT_STEPS) {
            theme.setTerminalFontSizeSp(sp);
            if (sp != currentSp) {
                int beforeCols = currentCols;
                await(() -> onUi(() -> view().getTerminalColumns()) != beforeCols,
                        UI_TIMEOUT_MS, "font_resize_" + sp);
            }
            currentCols = onUi(() -> view().getTerminalColumns());
            currentSp = sp;
            awaitGuestSize();
            if ("full".equals(profile) && canvas) {
                require(holder.getScreenModel().displaySnapshot().commandLineRanges().size() >= 6,
                        "font_resize_osc133_ranges");
            }
            samples.add(command(""));
            samples.add(command(""));
            verified.put(sp);
        }
        lifecycleChecks.put("font_sizes_verified", verified);
        lifecycleChecks.put("font_stty_all_match", true);
    }

    private void awaitGuestSize() throws Exception {
        String dimensions = onUi(() -> view().getTerminalRows() + " " + view().getTerminalColumns());
        String sizeMatches = "[ \"$(stty size)\" = '" + dimensions + "' ]";
        String marker = nextMarker();
        String command = "i=0; while ! " + sizeMatches + " && [ \"$i\" -lt 10 ]; do "
                + "sleep 1; i=$((i+1)); done; if " + sizeMatches + "; then " + printMarker(marker) + "fi\n";
        W03TerminalLatency.Trial trial = sample(command, marker, 15_000);
        if (!trial.complete()) {
            throw new ProbeFailure("guest_pty_size:dims=" + dimensions.replace(' ', 'x')
                    + ",w=" + trial.hasWritten() + ",e=" + trial.hasEcho() + ",p=" + trial.hasPresentation()
                    + ",sy=" + onUi(() -> view().getScrollY())
                    + ",vh=" + onUi(() -> view().getHeight())
                    + ",ch=" + onUi(() -> view().getChildAt(0).getHeight()));
        }
    }

    private void collectEchoes(List<W03TerminalLatency.Trial> samples) throws Exception {
        for (int i = 0; i < 3; i++) samples.add(command(""));
    }

    private void switchSessions(List<W03TerminalLatency.Trial> samples) throws Exception {
        MultiTerminalSessionManager manager = MultiTerminalSessionManager.getInstance();
        TerminalSessionInstance primary = manager.getActiveSession(instanceId);
        require(primary != null, "drawer_initial_session");
        TerminalSessionInstance secondary = null;
        try {
            click(By.descContains("点按打开终端列表"));
            click(By.text(target.getString(R.string.terminal_drawer_new)));
            await(() -> manager.getActiveSession(instanceId) != null
                    && manager.getActiveSession(instanceId) != primary, UI_TIMEOUT_MS, "drawer_new_session");
            secondary = manager.getActiveSession(instanceId);
            samples.add(command(""));
            click(By.descContains("点按打开终端列表"));
            click(By.desc("切换到会话 " + primary.getTitle()));
            await(() -> manager.getActiveSession(instanceId) == primary, UI_TIMEOUT_MS, "drawer_primary");
            samples.add(command(""));
        } finally {
            if (secondary != null) manager.closeSession(instanceId, secondary.getSessionId());
        }
    }

    private void switchSessionsV2(List<W03TerminalLatency.Trial> samples) throws Exception {
        MultiTerminalSessionManager manager = MultiTerminalSessionManager.getInstance();
        TerminalSessionInstance primary = manager.getActiveSession(instanceId);
        require(primary != null, "drawer_initial_session");
        TerminalSessionInstance secondary = null;
        try {
            click(By.descContains("点按打开终端列表"));
            click(By.text(target.getString(R.string.terminal_drawer_new)));
            await(() -> manager.getActiveSession(instanceId) != null
                    && manager.getActiveSession(instanceId) != primary, UI_TIMEOUT_MS, "drawer_new_session");
            secondary = manager.getActiveSession(instanceId);
            lifecycleChecks.put("drawer_new_ok", true);
            samples.add(command(""));

            click(By.descContains("点按打开终端列表"));
            String oldTitle = secondary.getTitle();
            UiObject2 secRow = device.wait(Until.findObject(By.desc("切换到会话 " + oldTitle)), UI_TIMEOUT_MS);
            require(secRow != null, "drawer_secondary_row");
            secRow.longClick();
            UiObject2 renameTitle = device.wait(
                    Until.findObject(By.text(target.getString(R.string.terminal_drawer_rename_title))), UI_TIMEOUT_MS);
            require(renameTitle != null, "drawer_rename_dialog");
            UiObject2 field = device.wait(Until.findObject(By.text(oldTitle).focused(true)), UI_TIMEOUT_MS);
            if (field == null) {
                field = device.wait(Until.findObject(By.focused(true)), 3_000);
            }
            require(field != null, "drawer_rename_field");
            field.setText("W03-Session");
            click(By.text("确定"));
            TerminalSessionInstance renamedRef = secondary;
            await(() -> "W03-Session".equals(renamedRef.getTitle()), UI_TIMEOUT_MS, "drawer_rename_applied");
            lifecycleChecks.put("drawer_rename_ok", true);

            UiObject2 primaryRow = device.wait(
                    Until.findObject(By.desc("切换到会话 " + primary.getTitle())), 2_000);
            if (primaryRow == null) {
                click(By.descContains("点按打开终端列表"));
                primaryRow = device.wait(
                        Until.findObject(By.desc("切换到会话 " + primary.getTitle())), UI_TIMEOUT_MS);
            }
            require(primaryRow != null, "drawer_primary_row");
            primaryRow.click();
            await(() -> manager.getActiveSession(instanceId) == primary, UI_TIMEOUT_MS, "drawer_primary");
            lifecycleChecks.put("drawer_switch_ok", true);
            samples.add(command(""));

            click(By.descContains("点按打开终端列表"));
            UiObject2 renamedRow = device.wait(
                    Until.findObject(By.desc("切换到会话 W03-Session")), UI_TIMEOUT_MS);
            require(renamedRow != null, "drawer_close_row");
            UiObject2 closeBtn = renamedRow.findObject(By.text("✕"));
            require(closeBtn != null, "drawer_close_btn");
            closeBtn.click();
            UiObject2 closeTitle = device.wait(
                    Until.findObject(By.text(target.getString(R.string.terminal_drawer_close_title))), UI_TIMEOUT_MS);
            require(closeTitle != null, "drawer_close_dialog");
            click(By.text("关闭"));
            await(() -> !manager.listSessions(instanceId).contains(renamedRef), UI_TIMEOUT_MS, "drawer_close_applied");
            lifecycleChecks.put("drawer_close_ok", true);

            UiObject2 collapseBtn = device.wait(Until.findObject(By.text("收起 ❯")), 2_000);
            if (collapseBtn != null) {
                collapseBtn.click();
                await(() -> device.findObject(By.text("收起 ❯")) == null, UI_TIMEOUT_MS, "drawer_collapse");
            }
            samples.add(command(""));
        } finally {
            if (secondary != null && manager.listSessions(instanceId).contains(secondary)) {
                manager.closeSession(instanceId, secondary.getSessionId());
            }
        }
    }

    private void reattach(List<W03TerminalLatency.Trial> samples) throws Exception {
        String marker = nextMarker();
        W03TerminalLatency.Trial trial = send("sleep 3; " + printMarker(marker) + "\n", marker);
        require(device.pressHome(), "background_home");
        await(() -> terminal.stopped, UI_TIMEOUT_MS, "background_stop");
        require(!trial.hasEcho(), "echo_preceded_background");
        await(trial::hasEcho, STIMULUS_TIMEOUT_MS, "background_echo");
        require(!trial.hasPresentation(), "drew_in_background");
        wakeAndUnlock();
        // Foreground navigation from the shell mirrors bringing the existing task back.
        require(instanceId.matches("[A-Za-z0-9._-]{1,64}"), "invalid_instance_id");
        device.executeShellCommand("am start -W --activity-reorder-to-front -n "
                + QA_PACKAGE + "/" + TerminalActivity.class.getName() + " --es instanceId " + instanceId);
        await(() -> onUi(this::attachedView) != null, UI_TIMEOUT_MS, "foreground_reattach_same_holder");
        await(trial::complete, STIMULUS_TIMEOUT_MS, "reattach_presentation");
        io.clearTrial();
        samples.add(trial);
        samples.add(command(""));
    }

    private void reattachV2(List<W03TerminalLatency.Trial> samples) throws Exception {
        long historyBefore = totalHistory(holder.getScreenModel().snapshot());
        int[] scrollBefore = onUi(() -> new int[] {
                view().getScrollY(),
                view().getHeight(),
                view().getChildCount() > 0 ? view().getChildAt(0).getHeight() : 0
        });
        int scrollYBefore = scrollBefore[0];
        int bottomEdgeBefore = scrollBefore[0] + scrollBefore[1];
        require(scrollYBefore > 0, "reattach_scroll_before_zero");
        PersistentTerminalSessionPool.SessionHolder holderBefore = holder;
        String marker = nextMarker();
        W03TerminalLatency.Trial trial = send("sleep 28; " + printMarker(marker) + "\n", marker);
        try {
            if (!device.pressHome()) {
                device.executeShellCommand("input keyevent KEYCODE_HOME");
            }
            await(() -> terminal.stopped, UI_TIMEOUT_MS, "background_stop");
            long bgStartMs = SystemClock.elapsedRealtime();
            require(!trial.hasEcho(), "echo_preceded_background");
            await(trial::hasEcho, 45_000, "background_echo");
            require(!trial.hasPresentation(), "drew_in_background");
            long elapsedBgMs = SystemClock.elapsedRealtime() - bgStartMs;
            if (elapsedBgMs < REATTACH_BG_DWELL_MS) {
                SystemClock.sleep(REATTACH_BG_DWELL_MS - elapsedBgMs);
            }
            require(!trial.hasPresentation(), "drew_in_background");
            long bgDwellMs = SystemClock.elapsedRealtime() - bgStartMs;
            require(bgDwellMs >= REATTACH_BG_DWELL_MS, "reattach_bg_dwell_short");
            wakeAndUnlock();
            require(instanceId.matches("[A-Za-z0-9._-]{1,64}"), "invalid_instance_id");
            device.executeShellCommand("am start -W --activity-reorder-to-front -n "
                    + QA_PACKAGE + "/" + TerminalActivity.class.getName() + " --es instanceId " + instanceId);
            await(() -> onUi(this::attachedView) != null, UI_TIMEOUT_MS, "foreground_reattach_same_holder");
            boolean sameHolder = PersistentTerminalSessionPool.getInstance().getHolder(instanceId) == holderBefore;
            require(sameHolder, "reattach_holder_changed");
            await(trial::complete, STIMULUS_TIMEOUT_MS, "reattach_presentation");
            boolean historyPreserved = totalHistory(holder.getScreenModel().snapshot()) >= historyBefore;
            require(historyPreserved, "reattach_history_lost");
            // Pressing Home dismisses any IME left open by the drawer rename dialog, growing
            // view.getHeight() on foreground return and lowering maximumScrollY by the IME delta.
            // Verify scroll stays non-zero, viewport bottom-edge (scrollY + viewHeight) stays at
            // or past the pre-background bottom edge, and viewport remains pinned to the bottom.
            long scrollDeadline = SystemClock.elapsedRealtime() + UI_TIMEOUT_MS;
            int[] scrollAfter = null;
            boolean scrollPreserved = false;
            while (SystemClock.elapsedRealtime() < scrollDeadline) {
                scrollAfter = onUi(() -> new int[] {
                        view().getScrollY(),
                        view().getHeight(),
                        view().getChildCount() > 0 ? view().getChildAt(0).getHeight() : 0
                });
                int maxAfter = Math.max(0, scrollAfter[2] - scrollAfter[1]);
                int bottomEdgeAfter = scrollAfter[0] + scrollAfter[1];
                if (scrollAfter[0] > 0
                        && bottomEdgeAfter >= bottomEdgeBefore
                        && Math.abs(maxAfter - scrollAfter[0]) <= Math.max(128, scrollAfter[1] / 4)) {
                    scrollPreserved = true;
                    break;
                }
                SystemClock.sleep(25);
            }
            if (!scrollPreserved) {
                throw new ProbeFailure("reattach_scroll_lost:before="
                        + scrollBefore[0] + "+" + scrollBefore[1] + "/" + scrollBefore[2]
                        + ",after=" + (scrollAfter != null
                        ? scrollAfter[0] + "+" + scrollAfter[1] + "/" + scrollAfter[2] : "null"));
            }
            lifecycleChecks.put("reattach_bg_dwell_ms", bgDwellMs);
            lifecycleChecks.put("reattach_same_holder", sameHolder);
            lifecycleChecks.put("reattach_history_preserved", historyPreserved);
        } finally {
            io.clearTrial();
        }
        samples.add(trial);
        collectEchoes(samples);
    }

    private void click(BySelector selector) throws ProbeFailure {
        UiObject2 control = device.wait(Until.findObject(selector), UI_TIMEOUT_MS);
        require(control != null, "drawer_control");
        control.click();
    }

    private W03TerminalLatency.Trial command(String prefix) throws Exception {
        String marker = nextMarker();
        return sample(prefix + printMarker(marker) + "\n", marker, 45_000);
    }

    private W03TerminalLatency.Trial sample(String input, String marker, long timeoutMs) throws Exception {
        W03TerminalLatency.Trial trial = send(input, marker);
        try {
            until(trial::complete, timeoutMs);
            return trial;
        } finally {
            io.clearTrial();
        }
    }

    private W03TerminalLatency.Trial send(String input, String marker) {
        W03TerminalLatency.Trial trial = new W03TerminalLatency.Trial(marker);
        onUi(() -> io.send(view(), input, trial));
        return trial;
    }

    private String nextMarker() { return "[w03_" + token.substring(0, 12) + "_" + ++markerSerial + "]"; }

    private static String printMarker(String marker) {
        // The marker is assembled by the guest; it is absent from the typed command echo.
        return "printf '\\r\\n[%s%s]\\r\\n' 'w03_' '" + marker.substring(5, marker.length() - 1) + "'; ";
    }

    private static String printLoop(int lines, String format, boolean color) {
        return "i=0; while [ \"$i\" -lt " + lines + " ]; do printf '" + format + "\\n' "
                + (color ? "\"$((i%216+16))\" " : "") + "\"$i\"; i=$((i+1)); done; ";
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private JSONObject snapshot() throws JSONException, ProbeFailure {
        double refreshHz = onUi(() -> {
            Display display = view().getDisplay();
            return display == null ? 0d : (double) display.getRefreshRate();
        });
        require(Double.isFinite(refreshHz) && refreshHz > 0, "display_refresh_unknown");
        Intent battery = target.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int temp = battery == null ? Integer.MIN_VALUE : battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
        int level = battery == null ? -1 : battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = battery == null ? -1 : battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        int plugged = battery == null ? -1 : battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1);
        PowerManager power = target.getSystemService(PowerManager.class);
        Object thermalStatus = Build.VERSION.SDK_INT >= 29 && power != null
                ? power.getCurrentThermalStatus() : JSONObject.NULL;
        long pssKb = Debug.getPss();
        JSONObject result = new JSONObject().put("refresh_hz", refreshHz)
                .put("battery_temp_c", temp == Integer.MIN_VALUE ? JSONObject.NULL : temp / 10.0)
                .put("battery_percent", level < 0 || scale <= 0 ? JSONObject.NULL : 100.0 * level / scale)
                .put("battery_plugged", plugged < 0 ? JSONObject.NULL : plugged)
                .put("thermal_status", thermalStatus).put("pss_kb", pssKb <= 0 ? JSONObject.NULL : pssKb);
        if (ptyE2e) {
            UmlProcMemory umlMem = sampleUmlProcessMemory();
            result.put("uml_rss_kb", umlMem.procCount > 0 && umlMem.hasRss ? umlMem.rssKb : JSONObject.NULL)
                    .put("uml_hwm_kb", umlMem.procCount > 0 && umlMem.hasHwm ? umlMem.hwmKb : JSONObject.NULL)
                    .put("uml_proc_count", umlMem.procCount);
        }
        return result;
    }

    private record UmlProcMemory(int procCount, long rssKb, boolean hasRss, long hwmKb, boolean hasHwm) {}

    private static UmlProcMemory sampleUmlProcessMemory() {
        int count = 0;
        long rssSum = 0;
        long hwmSum = 0;
        boolean hasRss = false;
        boolean hasHwm = false;
        Path proc = Path.of("/proc");
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(proc)) {
            for (Path pidDir : entries) {
                String name = pidDir.getFileName().toString();
                if (!isNumericPid(name)) continue;
                String cmdline;
                try {
                    byte[] raw = Files.readAllBytes(pidDir.resolve("cmdline"));
                    if (raw.length == 0) continue;
                    cmdline = new String(raw, StandardCharsets.ISO_8859_1);
                } catch (IOException | SecurityException ignored) {
                    continue;
                }
                if (!matchesUmlProcess(cmdline)) continue;
                count++;
                try {
                    List<String> lines = Files.readAllLines(pidDir.resolve("status"), StandardCharsets.UTF_8);
                    for (String line : lines) {
                        if (line.startsWith("VmRSS:")) {
                            long kb = parseProcKb(line);
                            if (kb >= 0) {
                                rssSum += kb;
                                hasRss = true;
                            }
                        } else if (line.startsWith("VmHWM:")) {
                            long kb = parseProcKb(line);
                            if (kb >= 0) {
                                hwmSum += kb;
                                hasHwm = true;
                            }
                        }
                    }
                } catch (IOException | SecurityException ignored) {
                    // Process exited between cmdline and status reads.
                }
            }
        } catch (IOException | SecurityException ignored) {
            // /proc inaccessible.
        }
        return new UmlProcMemory(count, rssSum, hasRss, hwmSum, hasHwm);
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
        if (colon < 0) return -1;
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
        if (start < 0) return -1;
        try {
            return Long.parseLong(statusLine.substring(start, end));
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private ModernTerminalView attachedView() {
        TerminalActivity active = terminal.current;
        return active == null ? null : active.attachedTerminalView(holder);
    }

    private ModernTerminalView view() {
        ModernTerminalView view = attachedView();
        if (view == null) throw new IllegalStateException("terminal detached");
        return view;
    }

    private <T> T onUi(Supplier<T> operation) {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<RuntimeException> error = new AtomicReference<>();
        runOnMainSync(() -> {
            try { result.set(operation.get()); }
            catch (RuntimeException failure) { error.set(failure); }
        });
        if (error.get() != null) throw error.get();
        return result.get();
    }

    private static void await(BooleanSupplier condition, long timeoutMs, String label) throws ProbeFailure {
        require(until(condition, timeoutMs), label);
    }

    private static boolean until(BooleanSupplier condition, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        do {
            if (condition.getAsBoolean()) return true;
            SystemClock.sleep(15);
        } while (SystemClock.elapsedRealtime() < deadline);
        return condition.getAsBoolean();
    }

    private static void require(boolean condition, String label) throws ProbeFailure {
        if (!condition) throw new ProbeFailure(label);
    }

    private interface Workload { void run(List<W03TerminalLatency.Trial> samples) throws Exception; }

    private static final class ProbeFailure extends Exception {
        ProbeFailure(String label) { super(label); }
    }

    private static final class TerminalLifecycle implements Application.ActivityLifecycleCallbacks {
        volatile TerminalActivity current;
        volatile boolean stopped;

        @Override public void onActivityResumed(Activity activity) {
            if (activity instanceof TerminalActivity view) {
                current = view;
                stopped = false;
            }
        }

        @Override public void onActivityStopped(Activity activity) {
            if (activity == current) stopped = true;
        }

        @Override public void onActivityCreated(Activity activity, Bundle state) {
            if (activity instanceof MainActivity) {
                activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        }
        @Override public void onActivityStarted(Activity activity) {}
        @Override public void onActivityPaused(Activity activity) {}
        @Override public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}
        @Override public void onActivityDestroyed(Activity activity) {}
    }
}
