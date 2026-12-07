package io.github.nyzeep.orchestella;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle;
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3ColorTokens;
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Colors;
import io.github.nyzeep.orchestella.ui.theme.AppTheme;
import io.github.nyzeep.orchestella.ui.theme.ThemeApplier;
import io.github.nyzeep.orchestella.ui.theme.ThemeStore;
import java.util.function.Supplier;

/**
 * HUD text-plane controller split out of DesktopActivity (G-03): builds the badge
 * overlay views, owns the 500 ms refresh loop and the negotiation-failure line.
 *
 * <p>G-10: the per-tick {@code setText(badge) + append(suffix)} pair became one
 * diff-gated {@code setText} over the full text ({@link DesktopHudTextPlane}):
 * the suffix's invariant segments are pre-assembled and cached, and a tick whose
 * badge and status are both unchanged skips the view write entirely. The copy and
 * the {@link #REFRESH_INTERVAL_MS} beat stay unchanged.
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
        if (liveEncoding == null || liveEncoding.trim().isEmpty()) {
            return false;
        }
        String trimmed = liveEncoding.trim();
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
            isHudUpdating = true;
            scheduler.post(hudUpdater);
        }
    }

    /** Stops the refresh loop and drops pending ticks. */
    public void stop() {
        isHudUpdating = false;
        scheduler.removeCallbacks(hudUpdater);
    }

    /** Negotiation-failure line: replaces the HUD copy outright (next tick re-applies badge+suffix). */
    public void showNegotiationFailure(String message) {
        textPlane.invalidate();
        if (hudTextView != null) {
            hudTextView.setText(message);
        }
    }

    private final Runnable hudUpdater = new Runnable() {
        @Override
        public void run() {
            if (isHudUpdating && surfaceView != null && !host.isFinishing()) {
                // G-10：文案预组装 + diff 门控——状态串不变时复用缓存后缀，全文不变时
                // 跳过 setText；节拍与最终文案内容与 pre-G-10 逐字节一致。
                syncEncodingLabelIfNeeded();
                String badgeText = hudOverlay.formatBadge(surfaceView.getHudBadgeInfo());
                String fullText = textPlane.composeTickText(badgeText, displayStatusSupplier.get());
                if (fullText != null && hudTextView != null) {
                    hudTextView.setText(fullText);
                }
                scheduler.postDelayed(this, REFRESH_INTERVAL_MS);
            }
        }
    };
}
