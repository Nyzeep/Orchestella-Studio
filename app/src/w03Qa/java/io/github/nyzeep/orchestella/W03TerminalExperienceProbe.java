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
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.json.JSONException;
import org.json.JSONObject;

/** Runs marked stimuli through the real terminal view and a dedicated UML VM in qa.w03. */
public final class W03TerminalExperienceProbe extends Instrumentation {
    private static final String QA_PACKAGE = "io.github.nyzeep.orchestella.qa.w03";
    private static final String SCHEMA = "orchestella-w03-terminal-probe-v1";
    private static final long BOOT_TIMEOUT_MS = 720_000;
    private static final long UI_TIMEOUT_MS = 12_000;
    private static final long STIMULUS_TIMEOUT_MS = 8_000;
    private static final String TYPING_KEYS = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final int TYPING_SAMPLES = 100;
    private static final int FLOOD_BURSTS = 8;
    private static final int FLOOD_LINES_PER_BURST = 512;
    private static final int SCROLL_LINES = 2_200;

    private Bundle arguments;
    private Context target;
    private UiDevice device;
    private String token;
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
            String renderer = arguments.getString("renderer", "");
            String distro = arguments.getString("distro", "");
            String profile = arguments.getString("profile", "");
            require(token.matches("[0-9a-f]{32}"), "run_token");
            require("textview".equals(renderer) || "canvas".equals(renderer), "renderer");
            require(("alpine".equals(distro) && "fast".equals(profile))
                    || (List.of("ubuntu", "debian").contains(distro) && "full".equals(profile)), "guest");

            JSONObject phases = run(distro, "canvas".equals(renderer));
            result.putString("w03_terminal_result", new JSONObject()
                    .put("schema", SCHEMA).put("run_token", token).put("renderer", renderer)
                    .put("distro", distro).put("profile", profile).put("phases", phases).toString());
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
        return switch (distro) {
            case "alpine" -> qa.ensurePersistentAlpineInstance(store, controller, roots);
            case "ubuntu" -> qa.ensurePersistentUbuntuInstance(store, controller, roots);
            case "debian" -> qa.ensurePersistentDebianInstance(store, controller, roots);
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
        phases.put("scroll_2000", phase("scroll_2000", this::scrollHistory));
        phases.put("landscape", phase("landscape", samples -> orient(true, samples)));
        phases.put("portrait", phase("portrait", samples -> orient(false, samples)));
        phases.put("font_resize", phase("font_resize", samples -> resizeFont(theme, previousFont, samples)));
        phases.put("session_switch", phase("session_switch", this::switchSessions));
        phases.put("reattach", phase("reattach", this::reattach));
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
                && terminal.current.getResources().getConfiguration().orientation == orientation
                && (terminal.current.getWindow().getDecorView().getWidth()
                    > terminal.current.getWindow().getDecorView().getHeight()) == landscape),
                UI_TIMEOUT_MS, "orientation");
        awaitGuestSize();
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

    private void awaitGuestSize() throws Exception {
        String dimensions = onUi(() -> view().getTerminalRows() + " " + view().getTerminalColumns());
        String sizeMatches = "[ \"$(stty size)\" = '" + dimensions + "' ]";
        String marker = nextMarker();
        String command = "i=0; while ! " + sizeMatches + " && [ \"$i\" -lt 10 ]; do "
                + "sleep 1; i=$((i+1)); done; if " + sizeMatches + "; then " + printMarker(marker) + "fi\n";
        require(sample(command, marker, 15_000).complete(), "guest_pty_size");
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
        return new JSONObject().put("refresh_hz", refreshHz)
                .put("battery_temp_c", temp == Integer.MIN_VALUE ? JSONObject.NULL : temp / 10.0)
                .put("battery_percent", level < 0 || scale <= 0 ? JSONObject.NULL : 100.0 * level / scale)
                .put("battery_plugged", plugged < 0 ? JSONObject.NULL : plugged)
                .put("thermal_status", thermalStatus).put("pss_kb", pssKb <= 0 ? JSONObject.NULL : pssKb);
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
