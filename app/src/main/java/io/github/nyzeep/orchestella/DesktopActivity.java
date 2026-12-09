package io.github.nyzeep.orchestella;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import androidx.activity.ComponentActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import com.google.android.material.button.MaterialButton;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.ui.design.components.OeDialogs;
import io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle;
import io.github.nyzeep.orchestella.ui.theme.ThemeApplier;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Main Android host activity presenting the Wayland graphical desktop environment.
 *
 * <p>Conforms to ADR-0017 and Ticket 43, restructured by G-03: this activity only owns
 * lifecycle wiring, the fixed view assembly and window chrome; the session control plane
 * lives in {@link DesktopSessionCoordinator}, the surface plane in
 * {@link DesktopSurfaceController}, input in {@link DesktopInputController}, clipboard /
 * file-drop / audio in {@link DesktopPeripheralController} and HUD copy in
 * {@link DesktopHudController}.
 */
public class DesktopActivity extends ComponentActivity
        implements DesktopSessionCoordinator.Host, DesktopHudController.Host {

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService displayEvidence = Executors.newSingleThreadScheduledExecutor();

    private String instanceId;
    private String bridgeToken;
    private ExecutionSession session;

    private DesktopSessionCoordinator sessionCoordinator;
    private DesktopSurfaceController surfaceController;
    private DesktopHudController hudController;
    private DesktopInputController inputController;
    private DesktopPeripheralController peripheralController;
    private DisplayChannel observedDisplayChannel;
    private DisplayChannel.StateListener encodingStateListener;
    private Button btnSwitchTerminal;
    private int recreateRequestCount;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ThemeApplier.prepare(this);
        instanceId = getIntent() != null ? getIntent().getStringExtra(DesktopLaunchIntent.EXTRA_INSTANCE_ID) : null;
        bridgeToken = getIntent() != null ? getIntent().getStringExtra(DesktopLaunchIntent.EXTRA_BRIDGE_TOKEN) : null;
        session = ExecutionSessionRegistry.get(instanceId);
        DisplayChannel waylandChannel = session != null ? session.displayChannel() : null;
        BridgeClient bridgeClient = session != null ? session.bridgeClient() : null;

        int densityDpi = getResources().getConfiguration().densityDpi;
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        int screenHeight = getResources().getDisplayMetrics().heightPixels;
        double targetScale = DisplayDpiCalculator.calculateScale(densityDpi, screenWidth, screenHeight);

        FullLinuxContract.CapabilityMatrix matrix = resolveCapabilityMatrix();
        sessionCoordinator = new DesktopSessionCoordinator(session, instanceId, waylandChannel,
                screenWidth, screenHeight, targetScale, this, this::showNegotiationFailure, displayEvidence);
        surfaceController = new DesktopSurfaceController(this, session, waylandChannel, targetScale,
                sessionCoordinator);
        hudController = new DesktopHudController(this, this,
                () -> session != null ? session.displayStatus() : "实例未运行",
                DesktopHudController.onHandler(uiHandler), matrix);
        hudController.setEncodingLabelSupplier(this::resolveEncodingLabel);
        refreshHudRuntimeContext();
        sessionCoordinator.setUmlGpuVerdictListener(verdict -> uiHandler.post(() -> {
            if (!isFinishing() && !isDestroyed()) {
                refreshHudRuntimeContext();
            }
        }));
        hudController.setSurfaceView(surfaceController.view());
        peripheralController = new DesktopPeripheralController(this, session, bridgeClient, bridgeToken,
                target -> DesktopControlClient.of(target.bridgeClient()));
        if (waylandChannel != null) {
            peripheralController.attachDisplayChannel(waylandChannel);
        }
        inputController = new DesktopInputController(this, waylandChannel,
                () -> session != null ? session.displayChannel() : null, uiHandler);
        inputController.attachSurface(surfaceController.view());
        inputController.startMouseDetection();
        observeDisplayEncoding(waylandChannel);

        setContentView(buildContentView());
        enableImmersiveMode();
        showHeadlessRedirectIfNeeded();
        sessionCoordinator.startEvidencePolling();
    }

    /** Fixed view assembly: surface layer, top bar and bottom key bar, plus drop targets. */
    private View buildContentView() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        root.setFitsSystemWindows(false);
        WaylandSurfaceView surface = surfaceController.view();
        root.addView(surface, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(buildTopBar(), new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP));
        root.addView(inputController.buildKeyBar(), new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        peripheralController.attachFileDropTargets(root, surface);
        return root;
    }

    /**
     * Top bar (W04-11 F-01): two-row responsive assembly so portrait 360dp and 130% font scale
     * never clip the right edge of the HUD capsule. Row 1 keeps the action pills scrollable;
     * Row 2 places the HUD capsule directly under the viewport-bounded vertical container so
     * multi-line text wraps cleanly inside screen bounds and respects display cutouts.
     */
    View buildTopBar() {
        LinearLayout topBarRoot = new LinearLayout(this);
        topBarRoot.setOrientation(LinearLayout.VERTICAL);
        int barPad = getResources().getDimensionPixelSize(R.dimen.oe_space_sm);
        int gap = getResources().getDimensionPixelSize(R.dimen.oe_space_sm);
        int actionHeight = getResources().getDimensionPixelSize(R.dimen.oe_btn_h_secondary);
        topBarRoot.setPadding(barPad, barPad, barPad, barPad);
        ViewCompat.setOnApplyWindowInsetsListener(topBarRoot, (v, insets) -> {
            Insets cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout());
            v.setPadding(barPad + cutout.left, barPad + cutout.top, barPad + cutout.right, barPad);
            return insets;
        });

        LinearLayout controlsRow = new LinearLayout(this);
        controlsRow.setOrientation(LinearLayout.HORIZONTAL);
        controlsRow.setGravity(Gravity.CENTER_VERTICAL);
        controlsRow.setBaselineAligned(false);

        btnSwitchTerminal = topBarButton(R.string.desktop_open_terminal, false);
        Button btnPointerCapture = topBarButton(R.string.mouse_capture, true);
        Button btnToggleTouchMode = topBarButton(R.string.touch_mode_trackpad_label, false);

        btnSwitchTerminal.setOnClickListener(v ->
                DualModeNavigation.navigateToTerminal(DesktopActivity.this, instanceId, bridgeToken));
        inputController.attachPointerCaptureButton(btnPointerCapture);
        inputController.attachTouchModeButton(btnToggleTouchMode);

        LinearLayout.LayoutParams switchParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, actionHeight);
        LinearLayout.LayoutParams gapParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, actionHeight);
        gapParams.leftMargin = gap;
        controlsRow.addView(btnSwitchTerminal, switchParams);
        controlsRow.addView(btnPointerCapture, gapParams);
        controlsRow.addView(btnToggleTouchMode, gapParams);

        HorizontalScrollView controlsScroll = new HorizontalScrollView(this);
        controlsScroll.setHorizontalScrollBarEnabled(false);
        controlsScroll.setFillViewport(true);
        controlsScroll.addView(controlsRow);
        topBarRoot.addView(controlsScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams hudParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hudParams.topMargin = gap;
        topBarRoot.addView(hudController.hudContainer(), hudParams);
        return topBarRoot;
    }

    /**
     * Material top-bar button. Material 1.12 exposes no style-res constructor, so the
     * XML looks (Tonal / Outlined) are reproduced through the exact attributes
     * {@code ThemeApplier} role inference reads: fill for the tonal pair, a 1dp
     * outline stroke for the pointer-capture toggle (SECONDARY_ACTION).
     */
    private MaterialButton topBarButton(int labelRes, boolean outlined) {
        MaterialButton button = new MaterialButton(this, null,
                com.google.android.material.R.attr.materialButtonStyle);
        button.setText(labelRes);
        OeLegacyViewStyle.action(button);
        int pad = getResources().getDimensionPixelSize(R.dimen.oe_space_md);
        button.setPaddingRelative(pad, button.getPaddingTop(), pad, button.getPaddingBottom());
        if (outlined) {
            button.setStrokeWidth(Math.max(1, dp(1)));
            button.setStrokeColor(ColorStateList.valueOf(resolveThemeColor(
                    com.google.android.material.R.attr.colorOutline)));
            button.setBackgroundTintList(ColorStateList.valueOf(Color.TRANSPARENT));
        }
        return button;
    }

    private int resolveThemeColor(int attr) {
        TypedValue value = new TypedValue();
        getTheme().resolveAttribute(attr, value, true);
        return value.data;
    }

    private int dp(int dp) {
        return Math.round(dp * getResources().getDisplayMetrics().density);
    }

    /** Headless instances cannot host the desktop; offer the terminal hand-off instead. */
    private void showHeadlessRedirectIfNeeded() {
        if (!sessionCoordinator.isHeadlessInstance()) return;
        OeDialogs.confirm(this, getString(R.string.desktop_headless_title),
                getString(R.string.desktop_headless_message), getString(R.string.instance_open_terminal),
                getString(R.string.dialog_close), false, () -> {
                    DualModeNavigation.navigateToTerminal(DesktopActivity.this, instanceId, bridgeToken);
                    finish();
                });
    }

    /** Negotiation failure: re-check guard liveness on the UI thread before replacing HUD copy. */
    private void showNegotiationFailure(ExecutionSession target, DesktopControlClient client, long lifecycle,
            String message) {
        uiHandler.post(() -> {
            if (sessionCoordinator.isCurrentDisplay(target, client, lifecycle)) {
                hudController.showNegotiationFailure(message);
            }
        });
    }

    private FullLinuxContract.CapabilityMatrix resolveCapabilityMatrix() {
        return session != null ? session.capabilityMatrix() : null;
    }

    private ExecutionStrategyPresentation.RuntimeIdentity resolveRuntimeIdentity(
            FullLinuxContract.CapabilityMatrix matrix,
            UmlGpuCapabilityEvaluator.RuntimeVerdict umlGpuVerdict) {
        if (matrix == null) {
            return null;
        }
        return ExecutionStrategyPresentation.forStrategy(
                matrix.executionStrategy(),
                session != null ? session.kernelProfile() : null,
                matrix,
                umlGpuVerdict);
    }

    private void refreshHudRuntimeContext() {
        if (hudController == null) {
            return;
        }
        FullLinuxContract.CapabilityMatrix matrix = resolveCapabilityMatrix();
        UmlGpuCapabilityEvaluator.RuntimeVerdict umlGpuVerdict =
                session != null ? session.umlGpuRuntimeVerdict() : null;
        hudController.setRuntimeContext(
                resolveRuntimeIdentity(matrix, umlGpuVerdict),
                resolveEncodingLabel(),
                matrix != null && matrix.supportsGpuAcceleration(),
                umlGpuVerdict);
    }

    private String resolveEncodingLabel() {
        DisplayChannel channel = session != null ? session.displayChannel() : null;
        if (channel == null || !channel.isConnected()) {
            return "—";
        }
        if (channel instanceof UmlDisplaySession umlDisplay) {
            return umlDisplay.activeTransportLabel();
        }
        if (channel instanceof RfbDisplaySession) {
            return ((RfbDisplaySession) channel).isExperimentalZrleEnabled() ? "ZRLE" : "Raw";
        }
        return "Raw";
    }

    private void observeDisplayEncoding(DisplayChannel channel) {
        if (observedDisplayChannel != null && encodingStateListener != null) {
            observedDisplayChannel.removeStateListener(encodingStateListener);
        }
        observedDisplayChannel = channel;
        if (channel == null) {
            encodingStateListener = null;
            return;
        }
        encodingStateListener = (state, detail) -> uiHandler.post(() -> {
            if (!isFinishing() && !isDestroyed() && hudController != null) {
                hudController.setEncodingLabel(resolveEncodingLabel());
            }
        });
        channel.addStateListener(encodingStateListener);
    }

    private void enableImmersiveMode() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                getWindow().setDecorFitsSystemWindows(false);
                WindowInsetsController controller = getWindow().getInsetsController();
                if (controller != null) {
                    controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    controller.setSystemBarsBehavior(
                            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            } else {
                View decor = getWindow().getDecorView();
                if (decor != null) {
                    decor.setSystemUiVisibility(
                            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                                    | View.SYSTEM_UI_FLAG_FULLSCREEN);
                }
            }
        } catch (Exception ignored) {
            // Immersive styling is best-effort decoration: if the system flags cannot be
            // applied, the window simply keeps its default system chrome.
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        String requestedInstance = getIntent() != null
                ? getIntent().getStringExtra(DesktopLaunchIntent.EXTRA_INSTANCE_ID) : null;
        String requestedToken = getIntent() != null
                ? getIntent().getStringExtra(DesktopLaunchIntent.EXTRA_BRIDGE_TOKEN) : null;
        if (!Objects.equals(requestedInstance, instanceId)
                || !Objects.equals(requestedToken, bridgeToken)
                || ExecutionSessionRegistry.get(instanceId) != session) {
            // The session, display surface and input controllers are bound together in onCreate.
            if (!isFinishing() && !isDestroyed()) {
                recreateRequestCount++;
                recreate();
            }
            return;
        }
        // Order preserved from the pre-split activity: guard re-arm first, then the
        // per-foreground-entry negotiation thread.
        sessionCoordinator.onForeground();
        sessionCoordinator.runStartupNegotiation();
        enableImmersiveMode();
        surfaceController.onResume();
        DisplayChannel activeChannel = session != null ? session.displayChannel() : null;
        if (activeChannel != observedDisplayChannel) {
            observeDisplayEncoding(activeChannel);
            surfaceController.rebind(session != null ? session.displayControl() : null, activeChannel);
            inputController.setChannel(activeChannel);
            if (activeChannel != null) {
                peripheralController.attachDisplayChannel(activeChannel);
            } else {
                peripheralController.detachDisplayChannel();
            }
        }
        refreshHudRuntimeContext();
        hudController.start();
        peripheralController.onForeground();
    }

    @Override
    protected void onPause() {
        sessionCoordinator.onBackground();
        hudController.stop();
        peripheralController.onBackground();
        surfaceController.onPause();
        super.onPause();
    }

    @Override
    protected void onStop() {
        surfaceController.onStop();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        // Teardown order mirrors the pre-split activity: coordinator state, renderer
        // observer, HUD loop, peripherals, input, surface last.
        observeDisplayEncoding(null);
        sessionCoordinator.onActivityDestroyed();
        surfaceController.clearPresentationObserver();
        hudController.stop();
        peripheralController.onActivityDestroyed();
        inputController.detach();
        surfaceController.onActivityDestroyed();
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            enableImmersiveMode();
        }
        peripheralController.onWindowFocusChanged(hasFocus);
    }

    // 事件路由语义自 DesktopActivity 原实现逐字保留（G-03）；ComponentActivity 场景下
    // super.dispatchKeyEvent 对 app 层是 RestrictedApi 误报类限制，有意抑制。
    @SuppressLint("RestrictedApi")
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        Boolean handled = inputController.dispatchKeyEvent(event);
        return handled != null ? handled : super.dispatchKeyEvent(event);
    }

    @Override
    public void onPointerCaptureChanged(boolean hasCapture) {
        super.onPointerCaptureChanged(hasCapture);
        inputController.onHostPointerCaptureChanged(hasCapture);
    }

    // Package-private read-only accessors for same-package isolated QA probes (w04Qa).
    DesktopSessionCoordinator sessionCoordinatorForQa() {
        return sessionCoordinator;
    }

    DesktopSurfaceController surfaceControllerForQa() {
        return surfaceController;
    }

    DesktopPeripheralController peripheralControllerForQa() {
        return peripheralController;
    }

    DesktopHudController hudControllerForQa() {
        return hudController;
    }

    int recreateRequestCountForQa() {
        return recreateRequestCount;
    }
}
