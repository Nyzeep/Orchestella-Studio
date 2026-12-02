package io.github.nyzeep.orchestella.bench;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.FrameMetrics;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.InputConnection;
import android.widget.FrameLayout;
import android.widget.TextView;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

import io.github.nyzeep.orchestella.ModernTerminalView;
import io.github.nyzeep.orchestella.StickyModifierStateMachine;
import io.github.nyzeep.orchestella.TerminalInputSink;
import io.github.nyzeep.orchestella.runtime.contract.StorageContract;
import io.github.nyzeep.orchestella.terminal.TerminalScreenModel;
import io.github.nyzeep.orchestella.ui.theme.AppTheme;
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog;

/**
 * Debug-only terminal frame benchmark against the production {@link ModernTerminalView}.
 * Emits one {@code OE_BENCH {...}} JSON line per fixture.
 *
 * <p>Launch: {@code adb shell am start -W -n <pkg>/io.github.nyzeep.orchestella.bench
 * .TerminalBenchActivity --es fixture all --es renderer canvas}. The {@code all} preset
 * runs {@code flood_seq}, {@code flood_color}, {@code scroll_2000}, {@code type_100} and
 * {@code resize_font}. Select {@code grapheme_scroll} explicitly for CJK and emoji flooding.
 * A run ends with one {@code OE_BENCH_DONE {...}} line (tag
 * {@code OE_BENCH_DONE}); failures emit {@code OE_BENCH_ERROR {...}}.
 * Runs with a {@code runToken} hash the installed base APK before warm-up and
 * include its {@code apkSha256} in every result and the completion record.
 *
 * <p>Bytes for the flood fixtures are appended straight to {@link TerminalScreenModel},
 * bypassing the PTY, so a run needs no guest VM and no shell. {@code type_100} and
 * {@code resize_font} drive the real view paths (InputConnection, applyTheme).
 *
 * <p>Frame metrics are collected through {@link Window#addOnFrameMetricsAvailableListener}
 * on a dedicated thread so aggregation never competes with rendering. All durations are
 * reported in milliseconds; {@link FrameMetrics} itself reports nanoseconds.
 */
public final class TerminalBenchActivity extends Activity {
    public static final String EXTRA_FIXTURE = "fixture";
    public static final String EXTRA_RENDERER = "renderer";
    public static final String EXTRA_WARMUP_MS = "warmupMs";
    /** Stable bench alias chosen by the operator. */
    public static final String EXTRA_ALIAS = "alias";
    /** Ephemeral host-generated token for routing a run's log records. */
    public static final String EXTRA_RUN_TOKEN = "runToken";

    private static final String TAG = "OE_BENCH";
    private static final String TAG_DONE = "OE_BENCH_DONE";
    private static final String TAG_ERROR = "OE_BENCH_ERROR";

    private static final String FIXTURE_ALL = "all";
    private static final String FIXTURE_GRAPHEME_SCROLL = "grapheme_scroll";
    private static final String RENDERER_TEXTVIEW = "textview";
    private static final String RENDERER_CANVAS = "canvas";
    private static final Pattern ALIAS_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,48}");
    private static final Pattern RUN_TOKEN_PATTERN = Pattern.compile("[0-9a-f]{32}");
    private static final List<String> FIXTURES = List.of(
            "flood_seq", "flood_color", "scroll_2000", "type_100", "resize_font"
    );

    /** Chunk size used by the two flood fixtures; 8 KiB keeps one append well under a frame. */
    private static final int FLOOD_CHUNK_CHARS = 8 * 1024;
    /** Feed cadence for flood fixtures; the view's own flush is 32 ms, so this saturates it. */
    private static final long FLOOD_STEP_MS = 16L;
    private static final int SCROLL_SWIPES = 20;
    private static final int SWIPE_STEPS = 8;
    private static final long SWIPE_STEP_MS = 16L;
    private static final long SWIPE_SETTLE_MS = 160L;
    private static final int TYPE_ASCII_CHARS = 100;
    private static final int TYPE_CJK_CHARS = 20;
    private static final long TYPE_STEP_MS = 16L;
    private static final int[] RESIZE_SIZES_SP = {10, 20, 10, 20, 10, 20, 10, 20, 10, 20, 10};
    private static final long RESIZE_STEP_MS = 400L;
    private static final long SETTLE_BETWEEN_FIXTURES_MS = 900L;
    private static final long TAIL_MS = 350L;
    private static final long FRAME_DRAIN_RETRY_MS = 32L;
    private static final long FRAME_DRAIN_TIMEOUT_MS = 2_000L;
    private static final long DEFAULT_WARMUP_MS = 600L;
    private static final int MAX_LAYOUT_RETRIES = 50;
    private static final int APK_READ_BUFFER_BYTES = 64 * 1024;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final Deque<String> pendingFixtures = new ArrayDeque<>();

    /**
     * Overlay label naming the fixture in flight. The measured view keeps MATCH_PARENT, so
     * this adds no layout change; it exists because the raw terminal (dark canvas, raw text)
     * reads as a broken app to anyone glancing at the device mid-run.
     */
    private TextView benchHint;

    private Thread apkDigestThread;
    private HandlerThread metricsThread;
    private Handler metricsHandler;
    private FrameCollector collector;
    private ModernTerminalView terminalView;
    private TerminalScreenModel model;
    private AppTheme benchTheme;

    private int benchColumns;
    private int benchRows;
    private String benchAlias = "";
    private String benchRenderer;
    private String runToken;
    private String apkSha256;
    private float refreshRateHz;
    private long measureStartedAtNanos;
    private long nativeBeforeBytes;
    private long javaBeforeBytes;
    private int layoutRetries;

    private String seqPayload;
    private String colorPayload;
    private String requestedSpec = FIXTURE_ALL;
    private int completedFixtures;
    private boolean started;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        benchTheme = ThemeCatalog.INSTANCE.getMascotLight();

        Intent intent = getIntent();
        String requestedToken = optionalStringExtra(intent, EXTRA_RUN_TOKEN);
        if (requestedToken != null && !RUN_TOKEN_PATTERN.matcher(requestedToken).matches()) {
            failRun("setup", "invalid run token");
            return;
        }
        runToken = requestedToken;
        LaunchOptions options;
        try {
            options = LaunchOptions.parse(
                    optionalStringExtra(intent, EXTRA_FIXTURE),
                    optionalStringExtra(intent, EXTRA_RENDERER),
                    optionalStringExtra(intent, EXTRA_ALIAS));
        } catch (IllegalArgumentException invalid) {
            failRun("setup", invalid.getMessage());
            return;
        }
        requestedSpec = options.requested();
        benchAlias = options.alias();
        pendingFixtures.addAll(options.fixtures());

        buildUi(options.renderer());
        seqPayload = buildSeqPayload(200_000);
        colorPayload = buildColorPayload(20_000);

        if (runToken == null) {
            startBenchmark();
            return;
        }
        apkDigestThread = new Thread(this::verifyInstalledApk, "oe-bench-apk-digest");
        apkDigestThread.start();
    }

    private void verifyInstalledApk() {
        String digest = null;
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            digest = hashInstalledApk(getApplicationInfo().sourceDir);
        } catch (IOException | RuntimeException unavailable) {
            // The host gets a fixed diagnostic without the installed file's path.
        }
        if (Thread.currentThread().isInterrupted()) return;
        String verifiedDigest = digest;
        mainHandler.post(() -> {
            apkDigestThread = null;
            if (isFinishing() || isDestroyed()) return;
            if (verifiedDigest == null) {
                failRun("setup", "installed APK SHA-256 unavailable");
                return;
            }
            apkSha256 = verifiedDigest;
            startBenchmark();
        });
    }

    static String hashInstalledApk(String sourceDir) throws IOException {
        if (sourceDir == null || sourceDir.isEmpty()) {
            throw new IOException("installed APK path unavailable");
        }
        // An interruptible channel lets destruction stop the read on a large APK.
        try (BufferedInputStream apk = new BufferedInputStream(
                Channels.newInputStream(FileChannel.open(Paths.get(sourceDir))), APK_READ_BUFFER_BYTES)) {
            apk.mark(1);
            if (apk.read() == -1) throw new IOException("installed APK is empty");
            apk.reset();
            return StorageContract.sha256Hex(apk);
        }
    }

    private void startBenchmark() {
        metricsThread = new HandlerThread("oe-bench-metrics");
        metricsThread.start();
        metricsHandler = new Handler(metricsThread.getLooper());
        collector = new FrameCollector(System::nanoTime);

        mainHandler.postDelayed(this::startWhenDrawn, 400L);
    }

    private static String optionalStringExtra(Intent intent, String key) {
        if (intent == null || !intent.hasExtra(key)) return null;
        String value = intent.getStringExtra(key);
        return value == null ? "" : value;
    }

    record LaunchOptions(String requested, List<String> fixtures, String renderer, String alias) {
        static LaunchOptions parse(String fixtureSpec, String renderer, String alias) {
            if (renderer != null && !RENDERER_TEXTVIEW.equals(renderer) && !RENDERER_CANVAS.equals(renderer)) {
                throw new IllegalArgumentException("invalid renderer; expected textview or canvas");
            }
            String requested = fixtureSpec == null ? "" : fixtureSpec.trim();
            if (requested.isEmpty()) requested = FIXTURE_ALL;
            if (alias != null && !ALIAS_PATTERN.matcher(alias).matches()) {
                throw new IllegalArgumentException("invalid alias");
            }
            String stableAlias = alias == null ? "" : alias;
            List<String> fixtures = new ArrayList<>();
            for (String fixture : requested.split(",")) {
                String id = fixture.trim();
                if (id.isEmpty()) continue;
                if (FIXTURE_ALL.equals(id)) {
                    return new LaunchOptions(FIXTURE_ALL, FIXTURES, renderer, stableAlias);
                }
                if (!FIXTURES.contains(id) && !FIXTURE_GRAPHEME_SCROLL.equals(id)) {
                    throw new IllegalArgumentException("unknown fixture id");
                }
                if (!fixtures.contains(id)) fixtures.add(id);
            }
            if (fixtures.isEmpty()) throw new IllegalArgumentException("no fixtures selected");
            return new LaunchOptions(String.join(",", fixtures), List.copyOf(fixtures), renderer, stableAlias);
        }
    }

    private void buildUi(String renderer) {
        FrameLayout root = new FrameLayout(this);
        terminalView = new ModernTerminalView(this);
        if (renderer != null) terminalView.setCanvasRenderingEnabled(RENDERER_CANVAS.equals(renderer));
        // ModernTerminalView attaches only its active renderer as the direct child.
        benchRenderer = terminalView.getChildAt(0) instanceof TextView ? RENDERER_TEXTVIEW : RENDERER_CANVAS;
        terminalView.setId(ViewGroup.generateViewId());
        terminalView.applyTheme(benchTheme, 12, 0f, 0f);
        root.addView(terminalView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        benchHint = new TextView(this);
        showBenchHint(pendingFixtures.getFirst());
        benchHint.setTextSize(12f);
        benchHint.setTextColor(0xFFF3ECFF);
        // Opaque: the terminal keeps drawing behind this chip, so a translucent fill would
        // let raw fixture text bleed through it.
        benchHint.setBackgroundColor(0xFF1A1526);
        int padH = Math.round(12 * getResources().getDisplayMetrics().density);
        int padV = Math.round(5 * getResources().getDisplayMetrics().density);
        benchHint.setPadding(padH, padV, padH, padV);
        FrameLayout.LayoutParams hintParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintParams.gravity = android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL;
        // The window draws edge to edge, so clear the status bar or the clock sits on top of
        // the chip. The terminal view itself stays MATCH_PARENT and unchanged.
        hintParams.topMargin = statusBarHeight() + Math.round(10 * getResources().getDisplayMetrics().density);
        root.addView(benchHint, hintParams);
        setContentView(root);

        model = new TerminalScreenModel(80, 24);
        model.setResponseSink(ignored -> {});
        terminalView.setSessionScreen(model);
        terminalView.setSizeListener((columns, rows) -> {
            benchColumns = columns;
            benchRows = rows;
        });
    }

    private void showBenchHint(String fixture) {
        benchHint.setText("terminal-bench · " + benchRenderer + " · " + fixture);
    }

    /** Status bar height in px; 0 when the resource is missing (headless/automotive builds). */
    private int statusBarHeight() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : 0;
    }

    private void startWhenDrawn() {
        if (started || isFinishing()) return;
        if (terminalView.getWidth() <= 0 || terminalView.getHeight() <= 0) {
            // A cold start on a slow device can outlive the first post; retry for a few
            // seconds before treating the window as headless.
            if (++layoutRetries > MAX_LAYOUT_RETRIES) {
                failRun("setup", "terminal view has zero size; cannot measure frames");
                return;
            }
            mainHandler.postDelayed(this::startWhenDrawn, 100L);
            return;
        }
        started = true;
        try {
            getWindow().addOnFrameMetricsAvailableListener(collector, metricsHandler);
        } catch (RuntimeException unavailable) {
            failRun("setup", "frame metrics listener unavailable");
            return;
        }
        mainHandler.postDelayed(this::warmUp, 500L);
    }

    private float resolveRefreshRateHz() {
        try {
            Display display = terminalView.getDisplay();
            return display == null ? Float.NaN : display.getRefreshRate();
        } catch (RuntimeException unavailable) {
            return Float.NaN;
        }
    }

    /**
     * JIT/class-load warm-up outside the measured window. Without it the first fixture of a
     * cold process pays for dex verification and would look like a permanent regression.
     */
    private void warmUp() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 200; i++) text.append("warm-up line ").append(i).append('\n');
        model.append(text.toString());
        for (int i = 0; i < 30; i++) terminalView.setSessionScreen(model);
        long warmupMs = Math.max(DEFAULT_WARMUP_MS, warmUpExtraMs());
        mainHandler.postDelayed(this::runNext, warmupMs);
    }

    private long warmUpExtraMs() {
        Intent intent = getIntent();
        if (intent == null) return 0L;
        return Math.max(0L, intent.getIntExtra(EXTRA_WARMUP_MS, 0));
    }

    private void runNext() {
        if (isFinishing()) return;
        String fixture = pendingFixtures.pollFirst();
        if (fixture == null) {
            showBenchHint("完成，退出中");
            logDone();
            mainHandler.postDelayed(this::finish, 200L);
            return;
        }
        showBenchHint(fixture);
        resetSession();
        try {
            switch (fixture) {
                case "flood_seq": runFlood(fixture, seqPayload); break;
                case "flood_color": runFlood(fixture, colorPayload); break;
                case FIXTURE_GRAPHEME_SCROLL: runFlood(fixture, buildGraphemePayload(12_000)); break;
                case "scroll_2000": runScroll(fixture); break;
                case "type_100": runType(fixture); break;
                case "resize_font": runResize(fixture); break;
                default: failRun(fixture, "unreachable fixture id"); break;
            }
        } catch (RuntimeException failure) {
            failRun(fixture, "fixture failed to start");
        }
    }

    private void resetSession() {
        model = new TerminalScreenModel(80, 24);
        model.setResponseSink(ignored -> {});
        terminalView.setSessionScreen(model);
        terminalView.scrollToBottom();
    }

    // --- fixtures -------------------------------------------------------------------------

    private void runFlood(String fixture, String payload) {
        if (!beginMeasurement(fixture)) return;
        floodStep(fixture, payload, 0);
    }

    private void floodStep(String fixture, String payload, int offset) {
        if (isFinishing()) return;
        int end = Math.min(payload.length(), offset + FLOOD_CHUNK_CHARS);
        if (end > offset) {
            String part = payload.substring(offset, end);
            // The parser runs on the UI thread exactly as it does inside the production flush;
            // appendOutput only schedules the next render because this is a session screen.
            model.append(part);
            terminalView.appendOutput(part);
        }
        if (end >= payload.length()) {
            finishMeasurement(fixture);
            return;
        }
        mainHandler.postDelayed(() -> floodStep(fixture, payload, end), FLOOD_STEP_MS);
    }

    private void runScroll(String fixture) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 2000; i++) text.append("scrollback ").append(i).append(" abcdefghijklmnopqrstuvwxyz\n");
        model.append(text.toString());
        // Let the 2000 rows settle and lay out before timing starts: the fixture measures
        // dragging, not the initial population.
        terminalView.setSessionScreen(model);
        mainHandler.postDelayed(() -> {
            terminalView.scrollToBottom();
            mainHandler.postDelayed(() -> {
                if (beginMeasurement(fixture)) swipe(fixture, 0);
            }, 300L);
        }, 400L);
    }

    private void swipe(String fixture, int index) {
        if (isFinishing()) return;
        if (index >= SCROLL_SWIPES) {
            finishMeasurement(fixture);
            return;
        }
        int width = Math.max(1, terminalView.getWidth());
        int height = Math.max(1, terminalView.getHeight());
        float x = width / 2f;
        // Alternating directions exercise both "read older output" and "return to bottom".
        boolean towardsOlder = index % 2 == 0;
        float fromY = towardsOlder ? height * 0.25f : height * 0.75f;
        float toY = towardsOlder ? height * 0.85f : height * 0.15f;
        long downTime = SystemClock.uptimeMillis();
        dispatchTouch(MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, fromY, 0));
        swipeStep(fixture, index, downTime, x, fromY, toY, 1);
    }

    private void swipeStep(String fixture, int index, long downTime, float x,
            float fromY, float toY, int step) {
        if (isFinishing()) return;
        long now = SystemClock.uptimeMillis();
        if (step <= SWIPE_STEPS) {
            float y = fromY + (toY - fromY) * ((float) step / SWIPE_STEPS);
            dispatchTouch(MotionEvent.obtain(downTime, now, MotionEvent.ACTION_MOVE, x, y, 0));
            mainHandler.postDelayed(
                    () -> swipeStep(fixture, index, downTime, x, fromY, toY, step + 1), SWIPE_STEP_MS);
            return;
        }
        dispatchTouch(MotionEvent.obtain(downTime, now, MotionEvent.ACTION_UP, x, toY, 0));
        mainHandler.postDelayed(() -> swipe(fixture, index + 1), SWIPE_SETTLE_MS);
    }

    private void dispatchTouch(MotionEvent event) {
        try {
            terminalView.dispatchTouchEvent(event);
        } finally {
            event.recycle();
        }
    }

    private void runType(String fixture) {
        // Local echo: input is routed through the real TerminalInputConnection and then pressed
        // back into the model, standing in for the guest's tty echo without a PTY. appendOutput
        // is used instead of setSessionScreen because the latter rebuilds the input connection
        // and would close the connection mid-fixture.
        TerminalInputSink echo = new TerminalInputSink() {
            @Override public void sendBytes(byte[] bytes) {
                if (bytes == null || bytes.length == 0) return;
                String text = new String(bytes, StandardCharsets.UTF_8);
                model.append(text);
                terminalView.appendOutput(text);
            }
        };
        terminalView.setStickyStateMachine(new StickyModifierStateMachine());
        terminalView.setInputSink(echo);
        terminalView.setTerminalInputEnabled(true);
        terminalView.setSessionScreen(model);
        terminalView.startCursorBlink();

        InputConnection connection = terminalView.getCurrentInputConnection();
        if (connection == null) {
            failRun(fixture, "terminal input connection unavailable");
            return;
        }
        final int[] calls = {0};
        final int totalCalls = TYPE_ASCII_CHARS + TYPE_CJK_CHARS;
        if (!beginMeasurement(fixture)) return;
        mainHandler.postDelayed(new Runnable() {
            @Override public void run() {
                if (isFinishing()) return;
                if (calls[0] >= totalCalls) {
                    connection.finishComposingText();
                    finishMeasurement(fixture);
                    return;
                }
                int index = calls[0]++;
                if (index % 6 == 5) {
                    // One CJK character per composition batch: typing through an IME.
                    String cjk = CJK_CHARS[(index / 6) % CJK_CHARS.length];
                    connection.beginBatchEdit();
                    connection.setComposingText(cjk, 1);
                    connection.commitText(cjk, 1);
                    connection.endBatchEdit();
                } else {
                    char ascii = (char) ('a' + (index % 26));
                    connection.commitText(String.valueOf(ascii), 1);
                }
                mainHandler.postDelayed(this, TYPE_STEP_MS);
            }
        }, TYPE_STEP_MS);
    }

    private static final String[] CJK_CHARS = {
            "终", "端", "渲", "染", "帧", "性", "能", "基", "线", "测",
            "试", "洪", "泛", "输", "出", "滚", "动", "输", "入", "好"
    };

    private void runResize(String fixture) {
        if (!beginMeasurement(fixture)) return;
        resizeStep(fixture, 0);
    }

    private void resizeStep(String fixture, int index) {
        if (isFinishing()) return;
        if (index >= RESIZE_SIZES_SP.length) {
            finishMeasurement(fixture);
            return;
        }
        terminalView.applyTheme(benchTheme, RESIZE_SIZES_SP[index], 0f, 0f);
        mainHandler.postDelayed(() -> resizeStep(fixture, index + 1), RESIZE_STEP_MS);
    }

    // --- measurement ----------------------------------------------------------------------

    private boolean beginMeasurement(String fixture) {
        if (isFinishing()) return false;
        refreshRateHz = resolveRefreshRateHz();
        if (!Float.isFinite(refreshRateHz) || refreshRateHz <= 0f) {
            failRun(fixture, "display refresh rate unavailable");
            return false;
        }
        nativeBeforeBytes = Debug.getNativeHeapAllocatedSize();
        javaBeforeBytes = usedJavaBytes();
        measureStartedAtNanos = collector.begin(refreshRateHz);
        return true;
    }

    private void finishMeasurement(String fixture) {
        mainHandler.postDelayed(() -> {
            if (isFinishing()) return;
            long endNanos = collector.closeWindow();
            long elapsedMs = Math.max(1L, (endNanos - measureStartedAtNanos) / 1_000_000L);
            int nativeKb = (int) ((Debug.getNativeHeapAllocatedSize() - nativeBeforeBytes) / 1024L);
            int javaKb = (int) ((usedJavaBytes() - javaBeforeBytes) / 1024L);
            if (resolveRefreshRateHz() != refreshRateHz) {
                failRun(fixture, "display refresh rate changed or became unavailable during measurement");
                return;
            }
            awaitFrameDrain(fixture, SystemClock.uptimeMillis() + FRAME_DRAIN_TIMEOUT_MS,
                    () -> reportMeasurement(fixture, elapsedMs, javaKb, nativeKb));
        }, TAIL_MS);
    }

    private static long usedJavaBytes() {
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    private void awaitFrameDrain(String fixture, long deadlineMs, Runnable report) {
        if (isFinishing()) return;
        if (collector.isDrained()) {
            report.run();
            return;
        }
        if (SystemClock.uptimeMillis() >= deadlineMs) {
            failRun(fixture, "frame metrics did not reach the measurement cutoff");
            return;
        }
        // Produce an out-of-window frame even when the terminal has stopped invalidating.
        getWindow().getDecorView().postInvalidateOnAnimation();
        mainHandler.postDelayed(() -> awaitFrameDrain(fixture, deadlineMs, report), FRAME_DRAIN_RETRY_MS);
    }

    private void reportMeasurement(String fixture, long elapsedMs, int javaKb, int nativeKb) {
        FrameCollector frames = collector;
        metricsHandler.post(() -> {
            FrameCollector.Summary summary = frames.summarize();
            int pssKb = summary.frames > 0 ? totalPssKb() : 0;
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (summary.frames == 0) {
                    failRun(fixture, "no frames captured; the window may be hidden or not drawing");
                    return;
                }
                int historyRows = -1;
                try {
                    historyRows = model.snapshot().historyRows;
                } catch (RuntimeException ignored) {
                    // Frame metrics remain valid when the scrollback snapshot is unavailable.
                }
                logResult(fixture, summary, elapsedMs, historyRows, javaKb, nativeKb, pssKb);
                mainHandler.postDelayed(() -> {
                    if (isFinishing()) return;
                    resetSession();
                    mainHandler.postDelayed(this::runNext, SETTLE_BETWEEN_FIXTURES_MS);
                }, 50L);
            });
        });
    }

    private static int totalPssKb() {
        try {
            Debug.MemoryInfo memory = new Debug.MemoryInfo();
            Debug.getMemoryInfo(memory);
            return memory.getTotalPss();
        } catch (RuntimeException ignored) {
            return 0;
        }
    }

    private void logResult(String fixture, FrameCollector.Summary summary, long elapsedMs,
            int historyRows, int javaKb, int nativeKb, int pssKb) {
        try {
            JSONObject json = newSuccessRecord();
            json.put("fixture", fixture);
            json.put("renderer", benchRenderer);
            json.put("device", benchAlias);
            json.put("alias", benchAlias);
            json.put("api", Build.VERSION.SDK_INT);
            json.put("frames", summary.frames);
            json.put("janky", summary.jankyFrames);
            json.put("jankyRatio", summary.jankyRatio);
            json.put("maxConsecutiveJanky", summary.maxConsecutiveJanky);
            json.put("frameBudgetMs", summary.frameBudgetMs);
            json.put("p50", round1(summary.p50Ms));
            json.put("p95", round1(summary.p95Ms));
            json.put("p99", round1(summary.p99Ms));
            json.put("max", round1(summary.maxMs));
            json.put("fps", round1(summary.frames * 1000.0 / elapsedMs));
            json.put("javaKb", javaKb);
            json.put("nativeKb", nativeKb);
            json.put("pssKb", pssKb > 0 ? pssKb : JSONObject.NULL);
            json.put("cols", benchColumns);
            json.put("rows", benchRows);
            json.put("historyRows", historyRows);
            json.put("refreshHz", refreshRateHz);
            json.put("durationMs", elapsedMs);
            json.put("drawP95", round1(summary.drawP95Ms));
            json.put("layoutP95", round1(summary.layoutP95Ms));
            json.put("dropped", summary.dropped);
            Log.i(TAG, json.toString());
            completedFixtures++;
        } catch (JSONException failure) {
            failRun(fixture, "json encode failed");
        }
    }

    private JSONObject newLogRecord() throws JSONException {
        return new JSONObject().putOpt(EXTRA_RUN_TOKEN, runToken);
    }

    private JSONObject newSuccessRecord() throws JSONException {
        if (runToken != null && apkSha256 == null) {
            throw new JSONException("installed APK SHA-256 unavailable");
        }
        return newLogRecord().putOpt("apkSha256", apkSha256);
    }

    private void logDone() {
        try {
            JSONObject json = newSuccessRecord();
            json.put("requested", requestedSpec);
            json.put("completed", completedFixtures);
            json.put("ok", true);
            Log.i(TAG_DONE, json.toString());
        } catch (JSONException failure) {
            failRun("done", "json encode failed");
        }
    }

    private void failRun(String fixture, String message) {
        logError(fixture, message);
        finish();
    }

    private void logError(String fixture, String message) {
        try {
            JSONObject json = newLogRecord();
            json.put("fixture", fixture);
            json.put("error", message);
            Log.e(TAG_ERROR, json.toString());
        } catch (JSONException ignored) {
            Log.e(TAG_ERROR, "{\"fixture\":\"unknown\",\"error\":\"encode failed\"}");
        }
    }

    private static double round1(double value) {
        return Double.parseDouble(String.format(Locale.US, "%.1f", value));
    }

    private static String buildSeqPayload(int lines) {
        StringBuilder text = new StringBuilder(lines * 7);
        for (int i = 1; i <= lines; i++) text.append(i).append('\n');
        return text.toString();
    }

    private static String buildColorPayload(int lines) {
        StringBuilder text = new StringBuilder(lines * 24);
        for (int i = 1; i <= lines; i++) {
            text.append("\u001b[3").append(i % 8).append('m')
                    .append("line ").append(i)
                    .append("\u001b[0m\n");
        }
        return text.toString();
    }

    private static String buildGraphemePayload(int lines) {
        StringBuilder text = new StringBuilder(lines * 53);
        for (int i = 1; i <= lines; i++) {
            text.append("\u001b[3").append(i % 8).append('m')
                    .append("终端滚动 ").append(i).append(" 中文 👩‍💻 👨‍👩‍👧‍👦 彩色输出")
                    .append("\u001b[0m\r\n");
        }
        return text.toString();
    }

    @Override
    protected void onDestroy() {
        if (apkDigestThread != null) {
            apkDigestThread.interrupt();
            apkDigestThread = null;
        }
        mainHandler.removeCallbacksAndMessages(null);
        if (collector != null && metricsThread != null) {
            try {
                getWindow().removeOnFrameMetricsAvailableListener(collector);
            } catch (RuntimeException ignored) {
                // Window already detached; nothing to unregister.
            }
        }
        if (metricsThread != null) metricsThread.quitSafely();
        metricsThread = null;
        collector = null;
        terminalView = null;
        model = null;
        super.onDestroy();
    }

    /** Collects reports by intended vsync on the same monotonic clock as System.nanoTime(). */
    static final class FrameCollector implements Window.OnFrameMetricsAvailableListener {
        private final LongSupplier nanoTime;
        private long[] totals = new long[512];
        private long[] draws = new long[512];
        private long[] layouts = new long[512];
        private int count;
        private boolean collecting;
        private boolean drained;
        private boolean previousInWindow;
        private int droppedFrames;
        private int overdueFrames;
        private int consecutiveOverdue;
        private int maxConsecutiveOverdue;
        private long startedNanos;
        private long cutoffNanos;
        private float refreshRateHz;
        private double frameBudgetNanos;

        FrameCollector(LongSupplier nanoTime) {
            this.nanoTime = nanoTime;
        }

        synchronized long begin(float refreshRateHz) {
            count = 0;
            droppedFrames = 0;
            overdueFrames = 0;
            consecutiveOverdue = 0;
            maxConsecutiveOverdue = 0;
            collecting = true;
            drained = false;
            previousInWindow = false;
            cutoffNanos = Long.MAX_VALUE;
            this.refreshRateHz = refreshRateHz;
            frameBudgetNanos = 1_000_000_000.0 / refreshRateHz;
            startedNanos = nanoTime.getAsLong();
            return startedNanos;
        }

        synchronized long closeWindow() {
            cutoffNanos = nanoTime.getAsLong();
            return cutoffNanos;
        }

        synchronized boolean isDrained() {
            return drained;
        }

        @Override
        public void onFrameMetricsAvailable(Window window, FrameMetrics metrics,
                int dropCountSinceLastInvocation) {
            record(metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP),
                    metrics.getMetric(FrameMetrics.TOTAL_DURATION),
                    metrics.getMetric(FrameMetrics.DRAW_DURATION),
                    metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION),
                    dropCountSinceLastInvocation);
        }

        synchronized void record(long vsyncNanos, long total, long draw, long layout, int dropped) {
            if (!collecting || drained) return;
            if (vsyncNanos <= 0 || vsyncNanos < startedNanos) {
                previousInWindow = false;
                consecutiveOverdue = 0;
                return;
            }
            if (vsyncNanos >= cutoffNanos) {
                // HWUI delivers reports in order. The first report beyond the half-open
                // window confirms delivery of preceding reports that survived the queue.
                drained = true;
                return;
            }
            // Only gaps bracketed by two in-window reports can be attributed to this fixture.
            if (dropped > 0) {
                if (previousInWindow) droppedFrames += dropped;
                consecutiveOverdue = 0;
            }
            previousInWindow = true;
            if (total <= 0) {
                consecutiveOverdue = 0;
                return; // FrameMetrics uses -1 for an unavailable metric.
            }
            if (total > frameBudgetNanos) {
                overdueFrames++;
                consecutiveOverdue++;
                maxConsecutiveOverdue = Math.max(maxConsecutiveOverdue, consecutiveOverdue);
            } else {
                consecutiveOverdue = 0;
            }
            if (count == totals.length) grow();
            totals[count] = total;
            draws[count] = Math.max(0L, draw);
            layouts[count] = Math.max(0L, layout);
            count++;
        }

        private void grow() {
            int next = totals.length * 2;
            totals = Arrays.copyOf(totals, next);
            draws = Arrays.copyOf(draws, next);
            layouts = Arrays.copyOf(layouts, next);
        }

        synchronized Summary summarize() {
            if (!drained) throw new IllegalStateException("frame metrics have not drained");
            Summary summary = new Summary();
            summary.frames = count;
            summary.dropped = droppedFrames;
            summary.frameBudgetMs = 1000.0 / refreshRateHz;
            summary.maxConsecutiveJanky = maxConsecutiveOverdue;
            if (count == 0) return summary;
            summary.jankyRatio = overdueFrames / (double) count;
            // Keep the two-period threshold used by the v1 baseline's janky field.
            long jankyThresholdNanos = (long) (2_000_000_000.0 / refreshRateHz);
            int janky = 0;
            for (int i = 0; i < count; i++) if (totals[i] > jankyThresholdNanos) janky++;
            summary.jankyFrames = janky;
            Arrays.sort(totals, 0, count);
            Arrays.sort(draws, 0, count);
            Arrays.sort(layouts, 0, count);
            summary.p50Ms = nanosToMs(percentile(totals, count, 50));
            summary.p95Ms = nanosToMs(percentile(totals, count, 95));
            summary.p99Ms = nanosToMs(percentile(totals, count, 99));
            summary.maxMs = nanosToMs(totals[count - 1]);
            summary.drawP95Ms = nanosToMs(percentile(draws, count, 95));
            summary.layoutP95Ms = nanosToMs(percentile(layouts, count, 95));
            return summary;
        }

        private static long percentile(long[] sorted, int count, int percentile) {
            int index = (int) Math.ceil(percentile / 100.0 * count) - 1;
            return sorted[index];
        }

        private static double nanosToMs(long nanos) {
            return nanos / 1_000_000.0;
        }

        static final class Summary {
            int frames;
            int jankyFrames;
            double jankyRatio;
            int maxConsecutiveJanky;
            double frameBudgetMs;
            double p50Ms;
            double p95Ms;
            double p99Ms;
            double maxMs;
            double drawP95Ms;
            double layoutP95Ms;
            int dropped;
        }
    }
}
