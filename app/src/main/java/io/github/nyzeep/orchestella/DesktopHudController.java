package io.github.nyzeep.orchestella;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle;
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3ColorTokens;
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Colors;
import io.github.nyzeep.orchestella.ui.theme.AppTheme;
import io.github.nyzeep.orchestella.ui.theme.ThemeApplier;
import io.github.nyzeep.orchestella.ui.theme.ThemeStore;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.function.Consumer;
import static io.github.nyzeep.orchestella.DesktopHudFormatter.Recovery;

/**
 * HUD text-plane controller split out of DesktopActivity (G-03): builds the badge
 * overlay views, owns the 500 ms refresh loop and the negotiation-failure line.
 *
 * <p>G-10: the per-tick {@code setText(badge) + append(suffix)} pair became one
 * diff-gated {@code setText} over the full text ({@link DesktopHudTextPlane}):
 * the suffix's invariant segments are pre-assembled and cached, and a tick whose
 * badge and status are both unchanged skips the view write entirely.
 */
public final class DesktopHudController {

    /** HUD refresh cadence; G-10 kept the beat and gated the per-tick work instead. */
    public static final long REFRESH_INTERVAL_MS = 500L;

    /** Translucent alpha (~84%) for the floating OE3 HUD capsule fill. */
    private static final int CAPSULE_FILL_ALPHA = 0xD6;

    /** Host liveness the refresh loop checks before re-scheduling itself. */
    public interface Host {
        boolean isFinishing();
    }

    /** Main-thread scheduling seam; production wraps a Handler, tests record directly. */
    public interface UiScheduler {
        void post(Runnable task);

        void postDelayed(Runnable task, long delayMs);

        void removeCallbacks(Runnable task);
    }

    public static UiScheduler onHandler(Handler handler) {
        return new UiScheduler() {
            @Override public void post(Runnable task) {
                handler.post(task);
            }

            @Override public void postDelayed(Runnable task, long delayMs) {
                handler.postDelayed(task, delayMs);
            }

            @Override public void removeCallbacks(Runnable task) {
                handler.removeCallbacks(task);
            }
        };
    }

    private final UiScheduler scheduler;
    private final Host host;
    private final Supplier<String> displayStatusSupplier;
    private Supplier<String> encodingLabelSupplier;
    private final DesktopHudTextPlane textPlane = new DesktopHudTextPlane();
    private final LinearLayout hudContainer;
    private final DesktopHudOverlay hudOverlay;
    private final TextView hudTextView;
    private WaylandSurfaceView surfaceView;
    private boolean isHudUpdating;
    private long framesBeforeReconnect;
    private long framesAtNegotiationFailure;
    private long compositeAtNegotiationFailure;
    private boolean hasPresentedFrame;
    private String negotiationFailure;
    private String lastConnectionGuidance;
    record Signals(boolean confirmed, boolean alive, long epoch, String diagnostic,
            boolean fallback, String reason, long inputs, boolean resizing, String errorCode,
            long compositeNs, boolean shm, boolean displayedResize, long desktopBlends) {
        Signals(boolean confirmed, boolean alive, long epoch, String diagnostic,
                boolean fallback, String reason, long inputs, boolean resizing, String errorCode,
                long compositeNs, boolean shm, boolean displayedResize) {
            this(confirmed, alive, epoch, diagnostic, fallback, reason, inputs, resizing, errorCode,
                    compositeNs, shm, displayedResize, 0);
        }
        Signals(boolean confirmed, boolean alive, long epoch, String diagnostic,
                boolean fallback, String reason, long inputs, boolean resizing, String errorCode) {
            this(confirmed, alive, epoch, diagnostic, fallback, reason, inputs, resizing, errorCode, 0, false, false);
        }

        boolean compositing() { return shm && epoch > 0 && compositeNs > 0; }
        boolean presented() { return resizing ? confirmed && displayedResize : confirmed || compositing(); }

        String windowStatus(boolean focused, boolean connected) {
            if (!focused) return "桌面未聚焦";
            if (!connected || !alive || epoch <= 0) return "桌面连接不可用";
            if (resizing) return displayedResize ? "新尺寸已显示，等待来宾确认" : "正在调整分辨率";
            if (compositing()) return "全屏应用已呈现 · Android 合成";
            if (!confirmed) return "等待当前桌面画面";
            if (!shm) return "桌面使用兼容传输";
            return fallback ? "已回退至共享内存桌面" : "共享内存桌面，暂无可见全屏图层";
        }
    }
    private Supplier<Signals> signals;
    private Consumer<Boolean> stableLayer;
    private final RecoveryTracker tracker = new RecoveryTracker();
    private boolean collapsed, narrow, side;
    private String lastCopy, detail = "";
    private Recovery recovery = Recovery.CONNECTING;
    private long phaseStarted = -1;

    void bindRecovery(Supplier<Signals> source, Consumer<Boolean> material) {
        signals = source;
        stableLayer = material;
    }

    void setPillCollapsed(boolean value) {
        collapsed = value;
        hudOverlay.setCollapsed(value);
        if (signals != null && surfaceView != null) renderRecovery(surfaceView.getHudBadgeInfo());
    }

    String recoveryDetail() { return detail; }
    void setNarrow(boolean value, boolean rail) {
        if (narrow == value && side == rail) return;
        narrow = value;
        side = rail;
        if (hudTextView != null) {
            if (hudContainer != null) {
                int pad = hudContainer.getResources().getDimensionPixelSize(
                        narrow ? R.dimen.oe_space_xs : R.dimen.oe_space_md);
                hudContainer.setPadding(pad, hudContainer.getPaddingTop(), pad, hudContainer.getPaddingBottom());
                hudContainer.setGravity(narrow ? Gravity.CENTER : Gravity.CENTER_VERTICAL);
            }
            hudTextView.setGravity(narrow ? Gravity.CENTER : Gravity.START);
            hudTextView.setText(narrow ? compactLabel() : lastCopy);
        }
    }

    private String compactLabel() {
        if (!side) return collapsed ? "▴" : "▾";
        boolean rtl = hudContainer.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        return collapsed != rtl ? "◀" : "▶";
    }
    boolean needsRecovery() { return recovery != Recovery.LIVE && recovery != Recovery.FALLBACK; }

    static final class RecoveryTracker {
        private long lastEpoch, reconnectSince = -1, unansweredSince = -1, previousInputs, previousFrames, previousComposite;
        private boolean wasVerified;

        void reset() {
            lastEpoch = previousInputs = previousFrames = previousComposite = 0;
            reconnectSince = unansweredSince = -1;
            wasVerified = false;
        }

        Recovery observe(Signals s, WaylandSurfaceController.HudBadgeInfo info, long now, boolean failed) {
        if ("DISPLAY_CHANNEL_REPLACED".equals(s.errorCode())) return Recovery.DISCONNECTED;
        boolean lostRelay = lastEpoch > 0 && (s.epoch() == 0 || lastEpoch != s.epoch());
        String network = s.diagnostic();
        boolean transientNetwork = "uml-network-starting".equals(network) || "uml-network-offline".equals(network)
                || "uml-network-helper_exited".equals(network) || "uml-network-no_ipv4_dns".equals(network);
        boolean displayDown = info.connectionState() != DisplayChannel.ConnectionState.CONNECTED;
        boolean networkFailed = displayDown && network != null && !transientNetwork && lastEpoch > 0;
        // The offline NAT can still carry a healthy authenticated local desktop.
        if (lastEpoch > 0 && (lostRelay || (transientNetwork && displayDown)) && reconnectSince < 0)
            reconnectSince = now;
        if (s.epoch() > 0) lastEpoch = s.epoch();
        boolean fresh = s.presented();
        if (reconnectSince >= 0 && s.epoch() > 0 && fresh && !displayDown && !lostRelay)
            reconnectSince = -1;
        if (!fresh || lostRelay || info.renderedFrames() != previousFrames
                || s.compositeNs() != previousComposite || s.inputs() < previousInputs) {
            unansweredSince = -1;
        } else if (s.inputs() > previousInputs && unansweredSince < 0) {
            unansweredSince = now;
        }
        previousInputs = s.inputs();
        previousFrames = info.renderedFrames();
        previousComposite = s.compositeNs();
        Recovery result = DesktopHudFormatter.project(info.connectionState(), fresh, wasVerified,
                reconnectSince < 0 ? -1 : now - reconnectSince, unansweredSince < 0 ? -1 : now - unansweredSince,
                s.fallback(), failed || networkFailed);
        wasVerified |= fresh;
        return result;
        }
    }

    private void renderRecovery(WaylandSurfaceController.HudBadgeInfo info) {
        Signals s = signals.get();
        long now = android.os.SystemClock.elapsedRealtime();
        if (s.presented() && ((s.confirmed() && info.renderedFrames() > framesAtNegotiationFailure)
                || (s.compositing() && s.compositeNs() > compositeAtNegotiationFailure))) negotiationFailure = null;
        Recovery previous = recovery;
        recovery = tracker.observe(s, info, now, negotiationFailure != null);
        if (previous != recovery || phaseStarted < 0) phaseStarted = now;
        String status = switch (recovery) {
            case CONNECTING -> s.resizing() ? "◷ 分辨率协商中，等待新尺寸首帧" :
                    info.connectionState() == DisplayChannel.ConnectionState.CONNECTED
                    ? "◷ 等待已确认的桌面首帧" : "◷ 正在连接桌面";
            case LIVE -> s.resizing() ? "● 新尺寸已显示，等待来宾确认"
                    : s.compositing() ? "● 全屏应用已呈现 · Android 合成"
                    : s.shm() && s.confirmed() && s.desktopBlends() > 0
                    ? "● 桌面已呈现 · Vulkan 透明混合 " + s.desktopBlends() + " 次 · Pixman"
                    : s.shm() ? "● 桌面已呈现 · 共享内存" : "● 已呈现";
            case FALLBACK -> s.shm() ? "▽ 已回退至共享内存桌面" : "▽ 已切换至兼容传输";
            case STALE -> "△ 输入后画面暂未更新";
            case RECONNECTING -> String.format(java.util.Locale.ROOT, "↻ 网络通道重连中（%.1f 秒）",
                    (now - tracker.reconnectSince) / 1000.0);
            case DISCONNECTED -> "× 桌面连接中断";
        };
        if (recovery == Recovery.CONNECTING) status += String.format(java.util.Locale.ROOT,
                "（%.1f 秒）", (now - phaseStarted) / 1000.0);
        String reason = switch (recovery) {
            case FALLBACK -> s.reason();
            case DISCONNECTED -> "DISPLAY_CHANNEL_REPLACED".equals(s.errorCode())
                    ? "显示通道已更换，请先安全离开旧桌面，再从终端重新打开" : negotiationFailure != null ? negotiationFailure :
                    s.diagnostic() != null ? s.diagnostic() : s.errorCode();
            case RECONNECTING -> s.alive() ? "Guest 会话仍在后台运行" : "等待通道恢复";
            case STALE -> "可请求刷新或返回终端检查会话";
            default -> "";
        };
        detail = reason == null ? status : status + (reason.isBlank() ? "" : "\n" + reason);
        DesktopHudFormatter.RuntimeContext c = runtimeContext();
        String dims = c == null ? "未知引擎 · — · 未验证" : c.engineLabel() + " · "
                + (info.connectionState() == DisplayChannel.ConnectionState.CONNECTED ? c.controlTransportLabel() : "—")
                + " · " + c.controlRendererLabel();
        String copy = collapsed ? status + "  " + dims + "  ▴" : detail + "\n" + dims + "  ▾";
        if (!copy.equals(lastCopy)) {
            hudTextView.setText(narrow ? compactLabel() : copy);
            hudContainer.setContentDescription(copy + (collapsed ? "，展开桌面控制" : "，收拢桌面控制"));
            if (previous != recovery && hudContainer.isShown()) hudContainer.announceForAccessibility(status);
            lastCopy = copy;
        }
        stableLayer.accept(s.resizing());
    }

    /** Production constructor: builds the OE3 pill capsule container and monospace HUD text. */
    public DesktopHudController(Context context, Host host, Supplier<String> displayStatusSupplier,
            UiScheduler scheduler, FullLinuxContract.CapabilityMatrix capabilityMatrix) {
        this.host = host;
        this.displayStatusSupplier = displayStatusSupplier;
        this.scheduler = scheduler;
        this.hudTextView = buildHudTextView(context);
        this.hudContainer = buildHudContainer(context);
        this.hudContainer.addView(
                this.hudTextView,
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));
        this.hudOverlay = new DesktopHudOverlay(this.hudContainer, capabilityMatrix);
        this.textPlane.setGpuAccelerated(
                capabilityMatrix != null && capabilityMatrix.supportsGpuAcceleration());
    }

    /** Test constructor: null views are allowed; only the loop gating and copy are exercised. */
    DesktopHudController(Host host, Supplier<String> displayStatusSupplier, UiScheduler scheduler,
            DesktopHudOverlay hudOverlay, TextView hudTextView, LinearLayout hudContainer) {
        this.host = host;
        this.displayStatusSupplier = displayStatusSupplier;
        this.scheduler = scheduler;
        this.hudOverlay = hudOverlay;
        this.hudTextView = hudTextView;
        this.hudContainer = hudContainer;
    }

    /** The status suffix appended below the badge on every refresh tick (honest 2D default). */
    public static String composeStatusSuffix(String displayStatus) {
        return DesktopHudTextPlane.composeStatusSuffix(displayStatus);
    }

    /** The status suffix appended below the badge with explicit honest 2D vs GPU disclosure. */
    public static String composeStatusSuffix(String displayStatus, boolean gpuAccelerated) {
        return DesktopHudTextPlane.composeStatusSuffix(displayStatus, gpuAccelerated);
    }

    /** The status suffix appended below the badge with optional W04-08 UML GPU runtime verdict. */
    public static String composeStatusSuffix(
            String displayStatus,
            boolean gpuAccelerated,
            UmlGpuCapabilityEvaluator.RuntimeVerdict umlGpuVerdict) {
        return DesktopHudTextPlane.composeStatusSuffix(displayStatus, gpuAccelerated, umlGpuVerdict);
    }

    /** Formats an already resolved runtime identity for the HUD without starting display. */
    public static String formatRuntimeIdentity(ExecutionStrategyPresentation.RuntimeIdentity identity) {
        return identity.getLabelWithGraphics();
    }

    /**
     * Feeds resolved runtime identity, negotiated RFB encoding (e.g. {@code ZRLE}/{@code Raw}),
     * and GPU state into the unified OE3 HUD capsule. GPU is strictly gated by the capability matrix.
     */
    public void setRuntimeContext(
            ExecutionStrategyPresentation.RuntimeIdentity identity,
            String encodingLabel,
            boolean gpuAccelerated) {
        setRuntimeContext(identity, encodingLabel, gpuAccelerated, null);
    }

    /**
     * Feeds resolved runtime identity, negotiated RFB encoding, GPU state, and optional W04-08
     * UML GPU runtime verdict into the unified OE3 HUD capsule and diff-gated text plane.
     */
    public void setRuntimeContext(
            ExecutionStrategyPresentation.RuntimeIdentity identity,
            String encodingLabel,
            boolean gpuAccelerated,
            UmlGpuCapabilityEvaluator.RuntimeVerdict umlGpuVerdict) {
        if (hudOverlay != null) {
            DesktopHudFormatter.RuntimeContext resolved =
                    hudOverlay.setRuntimeContext(identity, encodingLabel, gpuAccelerated, umlGpuVerdict);
            textPlane.setGpuAccelerated(resolved.gpuAccelerated());
            textPlane.setUmlGpuVerdict(resolved.umlGpuVerdict());
        } else {
            textPlane.setGpuAccelerated(false);
            textPlane.setUmlGpuVerdict(umlGpuVerdict);
        }
        textPlane.invalidate();
    }

    /** Package-private test seam returning the current text-plane suffix for {@code displayStatus}. */
    String statusSuffixForCurrentContext(String displayStatus) {
        return textPlane.statusSuffixFor(displayStatus);
    }

    /** Updates the negotiated RFB encoding label (e.g. {@code ZRLE} or {@code Raw}) on the live capsule. */
    public void setEncodingLabel(String encodingLabel) {
        if (hudOverlay != null) {
            hudOverlay.setEncodingLabel(encodingLabel);
        }
        textPlane.invalidate();
    }

    /** Supplies live display transport/encoding label polled on each HUD refresh tick (W04-11 F-02). */
    public void setEncodingLabelSupplier(Supplier<String> encodingLabelSupplier) {
        this.encodingLabelSupplier = encodingLabelSupplier;
    }

    /** Pulls the latest transport/encoding label from {@link #encodingLabelSupplier} when changed. */
    boolean syncEncodingLabelIfNeeded() {
        if (encodingLabelSupplier == null || hudOverlay == null) {
            return false;
        }
        String liveEncoding = encodingLabelSupplier.get();
        String trimmed = liveEncoding == null || liveEncoding.isBlank() ? "—" : liveEncoding.trim();
        DesktopHudFormatter.RuntimeContext current = hudOverlay.getRuntimeContext();
        if (current != null && trimmed.equals(current.encodingLabel())) {
            return false;
        }
        hudOverlay.setEncodingLabel(trimmed);
        textPlane.invalidate();
        return true;
    }

    /** Returns the currently active unified runtime capsule context, if configured. */
    public DesktopHudFormatter.RuntimeContext runtimeContext() {
        return hudOverlay != null ? hudOverlay.getRuntimeContext() : null;
    }

    /** Badge container: OE3 translucent pill capsule inside the top bar. */
    public static LinearLayout buildHudContainer(Context context) {
        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.HORIZONTAL);
        container.setGravity(Gravity.CENTER_VERTICAL);
        container.setMinimumHeight(context.getResources().getDimensionPixelSize(R.dimen.oe_btn_h_secondary));
        ThemeApplier.setRole(container, ThemeApplier.Role.PRESERVE);

        Oe3ColorTokens colors = resolveOe3Colors(context);
        GradientDrawable capsule = new GradientDrawable();
        capsule.setShape(GradientDrawable.RECTANGLE);
        capsule.setCornerRadius(context.getResources().getDimension(R.dimen.oe_corner_md));
        int translucentFill = (colors.getSurfaceFloating() & 0x00FFFFFF) | (CAPSULE_FILL_ALPHA << 24);
        capsule.setColor(translucentFill);
        capsule.setStroke(Math.max(1, dp(context, 1)), colors.getDivider());
        container.setBackground(capsule);

        container.setClickable(true);
        container.setFocusable(true);
        container.setContentDescription(context.getString(R.string.desktop_hud_toggle_content_desc));
        int side = context.getResources().getDimensionPixelSize(R.dimen.oe_space_md);
        int vertical = context.getResources().getDimensionPixelSize(R.dimen.oe_space_xs);
        container.setPadding(side, vertical, side, vertical);
        return container;
    }

    /** Monospace HUD text styled with OE3 onSurface contrast; the tick loop owns later copy. */
    public static TextView buildHudTextView(Context context) {
        TextView text = new TextView(context);
        ThemeApplier.setRole(text, ThemeApplier.Role.PRESERVE);
        Oe3ColorTokens colors = resolveOe3Colors(context);
        text.setTextColor(colors.getOnSurface());
        text.setTextSize(12f);
        text.setTypeface(OeLegacyViewStyle.monoTypeface(context));
        text.setHorizontallyScrolling(false);
        text.setMaxLines(3);
        text.setEllipsize(android.text.TextUtils.TruncateAt.END);
        text.setText("等待显示");
        return text;
    }

    private static Oe3ColorTokens resolveOe3Colors(Context context) {
        ThemeStore store = new ThemeStore(context);
        AppTheme theme = store.resolve();
        return Oe3Colors.INSTANCE.resolve(theme, theme.isDark() && store.uiPureBlack());
    }

    private static int dp(Context context, int dp) {
        return Math.round(dp * context.getResources().getDisplayMetrics().density);
    }

    /** The overlay container handed to the top bar. */
    public LinearLayout hudContainer() {
        return hudContainer;
    }

    /** The HUD text view (also the failure-line surface). */
    public TextView hudTextView() {
        return hudTextView;
    }

    /** The surface feeding {@link WaylandSurfaceController.HudBadgeInfo}; set once after assembly. */
    public void setSurfaceView(WaylandSurfaceView surfaceView) {
        this.surfaceView = surfaceView;
    }

    /** Starts the 500 ms refresh loop exactly once. */
    public void start() {
        if (!isHudUpdating) {
            negotiationFailure = null;
            isHudUpdating = true;
            scheduler.post(hudUpdater);
        }
    }

    /** Stops the refresh loop and drops pending ticks. */
    public void stop() {
        isHudUpdating = false;
        tracker.reset();
        phaseStarted = -1;
        scheduler.removeCallbacks(hudUpdater);
    }

    /** Keep the failure visible until the next foreground entry or a successfully presented frame. */
    public void showNegotiationFailure(String message) {
        negotiationFailure = message;
        compositeAtNegotiationFailure = System.nanoTime();
        framesAtNegotiationFailure = surfaceView != null ? surfaceView.getHudBadgeInfo().renderedFrames() : 0L;
        textPlane.invalidate();
        if (hudTextView != null) {
            hudTextView.setText(message);
        }
    }

    private String connectionGuidance(WaylandSurfaceController.HudBadgeInfo info) {
        if (info.connectionState() == DisplayChannel.ConnectionState.CONNECTED) {
            if (info.renderedFrames() > framesBeforeReconnect
                    && (negotiationFailure == null || info.renderedFrames() > framesAtNegotiationFailure)) {
                hasPresentedFrame = true;
                negotiationFailure = null;
                return null;
            }
        } else {
            framesBeforeReconnect = info.renderedFrames();
        }

        Context context = hudContainer.getContext();
        if (negotiationFailure != null || info.connectionState() == DisplayChannel.ConnectionState.ERROR
                || (hasPresentedFrame && info.connectionState() != DisplayChannel.ConnectionState.CONNECTED)) {
            return context.getString(R.string.desktop_connection_interrupted);
        }
        return context.getString(info.connectionState() == DisplayChannel.ConnectionState.CONNECTED
                ? R.string.desktop_waiting_first_frame : R.string.desktop_connecting);
    }

    private final Runnable hudUpdater = new Runnable() {
        @Override
        public void run() {
            if (isHudUpdating && surfaceView != null && !host.isFinishing()) {
                // G-10：文案预组装 + diff 门控——状态串不变时复用缓存后缀，全文不变时
                // 跳过 setText，保持既有刷新节拍。
                syncEncodingLabelIfNeeded();
                WaylandSurfaceController.HudBadgeInfo info = surfaceView.getHudBadgeInfo();
                if (signals != null) {
                    renderRecovery(info);
                    scheduler.postDelayed(this, REFRESH_INTERVAL_MS);
                    return;
                }
                String guidance = hudContainer != null ? connectionGuidance(info) : null;
                if (hudContainer != null && !Objects.equals(guidance, lastConnectionGuidance)) {
                    String description = hudContainer.getContext().getString(R.string.desktop_hud_toggle_content_desc);
                    hudContainer.setContentDescription(guidance == null ? description : guidance + " " + description);
                    lastConnectionGuidance = guidance;
                }
                String badgeText = hudOverlay.formatBadge(info);
                if (guidance != null) {
                    badgeText = guidance + "\n" + badgeText;
                }
                if (negotiationFailure != null) {
                    badgeText += "\n" + negotiationFailure;
                }
                String fullText = textPlane.composeTickText(badgeText, displayStatusSupplier.get());
                if (fullText != null && hudTextView != null) {
                    hudTextView.setText(fullText);
                }
                scheduler.postDelayed(this, REFRESH_INTERVAL_MS);
            }
        }
    };
}
