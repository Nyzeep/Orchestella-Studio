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
import android.widget.ScrollView;
import android.graphics.drawable.GradientDrawable;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityManager;
import android.widget.Toast;
import androidx.core.graphics.ColorUtils;
import io.github.nyzeep.orchestella.ui.design.tokens.OeMotion;
import io.github.nyzeep.orchestella.ui.oe3.glass.GlassMode;
import io.github.nyzeep.orchestella.ui.oe3.glass.GlassTier;
import io.github.nyzeep.orchestella.ui.oe3.glass.GlassDeviceCap;
import io.github.nyzeep.orchestella.ui.oe3.glass.Oe3GlassStrategy;
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3GlassLevel;
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3MaterialRole;
import io.github.nyzeep.orchestella.ui.theme.ThemeStore;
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

    private final String interactiveUiToken = "desktop:" + java.util.UUID.randomUUID();
    private String instanceId;
    private String bridgeToken;
    private ExecutionSession session;

    private DesktopSessionCoordinator sessionCoordinator;
    private DesktopSurfaceController surfaceController;
    private DesktopHudController hudController;
    private DesktopInputController inputController;
    private DesktopPeripheralController peripheralController;
    private volatile DisplayChannel observedDisplayChannel;
    private DisplayChannel.StateListener encodingStateListener;
    private Button btnSwitchTerminal;
    private int recreateRequestCount;
    private DesktopGlassControlPill pill;
    private View tools, keys;
    private ScrollView dock;
    private DesktopActionRail railActions;
    private Button touchMode, clipboard, pointerCapture, dockVulkan;
    private boolean layoutAwaitingFrame;
    private androidx.core.view.OneShotPreDrawListener wakeLayout;
    private long layoutResizeGeneration;
    private boolean collapsed;
    private Object activeHostDialog;
    private volatile int windowAction;
    private Button cubeAction, waylandMenu;
    private Thread waylandWorker;
    private Runnable waylandTimeout;
    private String lastWaylandAction;
    private boolean desktopForeground;
    private androidx.activity.OnBackPressedCallback tinyBack;
    private record PhysicalKey(int device, int scan, int code) {}
    private record Route(ExecutionSession owner, DisplayChannel link, long epoch) {}
    private final java.util.Set<PhysicalKey> consumed = new java.util.HashSet<>();
    private final java.util.Set<PhysicalKey> nativeKeys = new java.util.HashSet<>();
    private final java.util.Map<PhysicalKey, Route> guestKeys = new java.util.HashMap<>();
    private final Runnable idleCollapse = () -> {
        AccessibilityManager a11y = getSystemService(AccessibilityManager.class);
        if (hasWindowFocus() && pill != null && !pill.hasFocus() && !pill.pointerInside
                && !pill.imeOpen
                && (!pill.side || (pill.shortSide && !pill.showKeys)) && activeHostDialog == null
                && (a11y == null || !a11y.isTouchExplorationEnabled())) setCollapsed(true, false);
    };

    /** Static L0 material on a bounded sibling of SurfaceView. Never reads or copies guest pixels. */
    private final class DesktopGlassControlPill extends LinearLayout {
        final Oe3MaterialRole role = Oe3MaterialRole.EmphasizedOverlay;
        final Oe3GlassLevel level;
        Boolean lastSolid;
        boolean pointerInside;
        boolean compact, tiny, showKeys, side, shortSide, singleTarget, imeOpen;
        int insetBottom;
        private android.graphics.drawable.Drawable expandedHud;
        DesktopGlassControlPill() {
            super(DesktopActivity.this);
            setClipToPadding(false); // the compact line occupies all 48dp; cutout sides are positioned explicitly
            ThemeApplier.setRole(this, ThemeApplier.Role.PRESERVE);
            ThemeStore theme = new ThemeStore(getContext());
            level = Oe3GlassStrategy.INSTANCE.resolveLevel(GlassMode.Companion.fromKey(theme.uiGlassMode()),
                    theme.uiGlassLevelKeyOrNull());
            material(false);
        }
        void material(boolean resize) {
            AccessibilityManager am = getSystemService(AccessibilityManager.class);
            android.app.UiModeManager mode = getSystemService(android.app.UiModeManager.class);
            boolean contrast = (Build.VERSION.SDK_INT >= 36 && am != null && am.isHighContrastTextEnabled())
                    || (Build.VERSION.SDK_INT >= 34 && mode != null && mode.getContrast() > 0f);
            boolean solid = Oe3GlassStrategy.INSTANCE.resolveTier(level, false, Build.VERSION.SDK_INT, false,
                    GlassDeviceCap.L0, true, role, resize, contrast, false) == GlassTier.Solid;
            if (Boolean.valueOf(solid).equals(lastSolid)) return;
            lastSolid = solid;
            ThemeStore settings = new ThemeStore(getContext());
            var palette = settings.resolve(getContext());
            int fill = palette.getSurface();
            int ink = palette.getText();
            int edge = ColorUtils.blendARGB(fill, ink, solid ? .48f : .30f);
            int body = ColorUtils.blendARGB(fill, palette.getPrimary(), .09f);
            int top = ColorUtils.blendARGB(body, Color.WHITE, level == Oe3GlassLevel.Ultra ? .20f : .10f);
            GradientDrawable shell = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    solid ? new int[]{fill, fill} : new int[]{top, body,
                            ColorUtils.blendARGB(body, fill, .55f), ColorUtils.setAlphaComponent(body, 245)});
            shell.setCornerRadius(dp(Math.min(24, settings.surfaceCornerRadiusDp())));
            if (railActions != null) railActions.material(solid);
            shell.setStroke(Math.max(1, dp(1)), edge);
            setBackground(shell);
        }
        @Override protected void onMeasure(int width, int height) {
            int limit = Math.min(dp(680), MeasureSpec.getSize(width));
            int h = MeasureSpec.getSize(height), target = dp(48);
            boolean rail = side && !showKeys;
            compact = side || (MeasureSpec.getMode(height) != MeasureSpec.UNSPECIFIED && h < dp(208));
            tiny = compact && (h < target || limit - getPaddingLeft() - getPaddingRight() < target);
            if (tinyBack != null) tinyBack.setEnabled(tiny);
            if (dock != null) {
                int keyPad = keys.getPaddingLeft();
                int verticalPad = compact ? 0 : keyPad;
                if (keys.getPaddingTop() != verticalPad) keys.setPadding(keyPad, verticalPad, keyPad, verticalPad);
                View a = getChildAt(1);
                a.setImportantForAccessibility(tiny ? IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        : IMPORTANT_FOR_ACCESSIBILITY_YES);
                hudController.setNarrow(compact, rail);
                View badge = getChildAt(1);
                if (expandedHud == null) expandedHud = badge.getBackground();
                android.graphics.drawable.Drawable desired = rail ? null : expandedHud;
                if (badge.getBackground() != desired) badge.setBackground(desired);
                setClipToOutline(rail);
                dock.setVisibility(rail && !collapsed && !tiny ? VISIBLE : GONE);
                tools.setVisibility(!rail && !collapsed && (!compact || !showKeys) && !tiny ? VISIBLE : GONE);
                keys.setVisibility(!collapsed && (!compact || showKeys) && !tiny ? VISIBLE : GONE);
            }
            if (!compact) {
                // The MATCH_PARENT action strip otherwise inherits the width of the HUD/key
                // row, clipping the third W04 action even when the viewport has room.
                int mode = waylandMenu != null && !collapsed ? MeasureSpec.EXACTLY : MeasureSpec.AT_MOST;
                super.onMeasure(MeasureSpec.makeMeasureSpec(limit, mode), height);
                return;
            }
            int usable = Math.max(0, limit - getPaddingLeft() - getPaddingRight());
            int anchor = tiny ? 0 : target;
            if (rail) {
                int inner = tiny ? 0 : usable;
                getChildAt(1).measure(exact(inner), exact(anchor));
                int room = Math.max(0, h - anchor);
                if (dock.getVisibility() == VISIBLE) {
                    // Size the viewport in whole tap targets. The scroll view
                    // keeps overflow reachable without a sliced bottom label.
                    int visible = railActions.viewportHeight(room);
                    dock.measure(exact(inner), MeasureSpec.makeMeasureSpec(visible, MeasureSpec.AT_MOST));
                }
                setMeasuredDimension(tiny ? 0 : limit, anchor +
                        (dock.getVisibility() == VISIBLE ? dock.getMeasuredHeight() : 0));
                return;
            }
            int strip = collapsed || tiny ? 0 : Math.max(0, usable - anchor);
            getChildAt(1).measure(exact(anchor), exact(anchor));
            View row = showKeys ? keys : tools;
            if (strip > 0) row.measure(exact(strip), exact(Math.min(h, target)));
            setMeasuredDimension(tiny ? 0 : getPaddingLeft() + anchor + strip + getPaddingRight(),
                    tiny ? 0 : Math.max(anchor, strip == 0 ? 0 : row.getMeasuredHeight()));
        }
        private int exact(int n) { return MeasureSpec.makeMeasureSpec(n, MeasureSpec.EXACTLY); }
        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            if (!compact) {
                super.onLayout(changed, l, t, r, b);
                return;
            }
            int x = tiny ? 0 : getPaddingLeft(), anchor = tiny ? 0 : dp(48);
            if (side && !showKeys) {
                int edge = x + getChildAt(1).getMeasuredWidth();
                getChildAt(1).layout(x, 0, edge, anchor);
                if (dock.getVisibility() == VISIBLE) dock.layout(x, anchor, edge, getMeasuredHeight());
                return;
            }
            getChildAt(1).layout(x, 0, x + anchor, anchor);
            x += anchor;
            layoutStrip(tools, x);
            layoutStrip(keys, x);
        }
        private void layoutStrip(View row, int x) {
            if (tiny || row.getVisibility() != VISIBLE) row.layout(0, 0, 0, 0);
            else row.layout(x, 0, x + row.getMeasuredWidth(), row.getMeasuredHeight());
        }
        @Override public boolean dispatchTouchEvent(MotionEvent event) {
            resetIdle();
            return super.dispatchTouchEvent(event);
        }
        @Override public boolean dispatchHoverEvent(MotionEvent event) {
            pointerInside = event.getActionMasked() != MotionEvent.ACTION_HOVER_EXIT;
            resetIdle();
            return super.dispatchHoverEvent(event);
        }
    }

    private void resetIdle() {
        uiHandler.removeCallbacks(idleCollapse);
        if (!collapsed && hasWindowFocus()) uiHandler.postDelayed(idleCollapse, 5000L);
    }

    private void setCollapsed(boolean value, boolean keyboardFocus) {
        if (pill != null && pill.singleTarget && !value) {
            var controller = ViewCompat.getWindowInsetsController(pill);
            if (controller != null) controller.hide(WindowInsetsCompat.Type.ime());
            showMore();
            return;
        }
        collapsed = value;
        if (pill == null) return;
        pill.showKeys = false;
        boolean restore = keyboardFocus || (value && pill.hasFocus());
        tools.setVisibility(value ? View.GONE : View.VISIBLE);
        keys.setVisibility(value ? View.GONE : View.VISIBLE);
        hudController.setPillCollapsed(value);
        pill.requestLayout();
        if (restore) hudController.hudContainer().requestFocus();
        // Business state and hit testing change immediately; only the painted transition animates.
        View label = hudController.hudTextView();
        float offset = value ? dp(2) : 0;
        label.animate().cancel();
        if (android.animation.ValueAnimator.areAnimatorsEnabled())
            label.animate().translationX(offset).setDuration(OeMotion.DURATION_MICRO_MS).start();
        else label.setTranslationX(offset);
        resetIdle();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ThemeApplier.prepare(this);
        instanceId = getIntent() != null ? getIntent().getStringExtra(DesktopLaunchIntent.EXTRA_INSTANCE_ID) : null;
        bridgeToken = getIntent() != null ? getIntent().getStringExtra(DesktopLaunchIntent.EXTRA_BRIDGE_TOKEN) : null;
        session = desktopSessionForInstance(instanceId);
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

    /** Keep rendering and input in the same safe rectangle. A landscape rail
     * spends width instead of height and never triggers a resize on idle. */
    private final class DesktopWorkspace extends FrameLayout {
        Insets safe = Insets.NONE;
        boolean beforeShortSide;
        DesktopWorkspace() { super(DesktopActivity.this); }

        @Override protected void onMeasure(int width, int height) {
            int w = MeasureSpec.getSize(width), h = MeasureSpec.getSize(height);
            int available = h - safe.top - safe.bottom;
            boolean side = w > h && w - safe.left - safe.right >= dp(480) && available >= dp(48);
            pill.singleTarget = side && available < dp(48) * 2;
            boolean shortSide = side && available <= dp(480);
            int railWidth = dp(shortSide ? 48 : 68);
            var canvas = (LayoutParams) surfaceController.view().getLayoutParams();
            var controls = (LayoutParams) pill.getLayoutParams();
            if (pill.side != side) {
                pill.side = side;
                pill.forceLayout();
                resetIdle();
            }
            if (shortSide != pill.shortSide) {
                if (shortSide) beforeShortSide = collapsed;
                pill.shortSide = shortSide;
                if (!pill.showKeys) setCollapsed(shortSide || beforeShortSide, false);
            }
            if (pill.singleTarget && !collapsed) setCollapsed(true, false);
            boolean rail = side && !pill.showKeys;
            int edge = rail ? railWidth : 0;
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            int bottom = side && pill.showKeys ? dp(48) : 0;
            canvas.setMargins(safe.left + (rtl ? edge : 0), safe.top,
                    safe.right + (rtl ? 0 : edge), safe.bottom + bottom);
            controls.width = rail ? railWidth : LayoutParams.WRAP_CONTENT;
            controls.gravity = rail ? Gravity.END | Gravity.TOP : Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            if (side) {
                controls.setMargins(safe.left, safe.top, safe.right, safe.bottom);
                int pad = rail ? (shortSide ? 0 : dp(4)) : dp(8);
                pill.setPadding(pad, 0, pad, 0);
            } else {
                controls.setMargins(0, 0, 0, Math.max(safe.bottom, pill.insetBottom));
                int pad = getResources().getDimensionPixelSize(R.dimen.oe_space_sm);
                pill.setPadding(pad + safe.left, pad + safe.top, pad + safe.right, pad);
            }
            super.onMeasure(width, height);
            // FrameLayout's CENTER_VERTICAL applies the entire IME margin twice.
            if (rail) controls.topMargin = safe.top + Math.max(0, available - pill.getMeasuredHeight()) / 2;
        }
    }

    private View buildContentView() {
        DesktopWorkspace root = new DesktopWorkspace();
        root.setBackgroundColor(0xFF000000);
        root.setFitsSystemWindows(false);
        WaylandSurfaceView surface = surfaceController.view();
        root.addView(surface, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(buildTopBar(), new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            Insets reserved = insets.getInsets(WindowInsetsCompat.Type.displayCutout()
                    | WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.ime());
            boolean imeVisible = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom > 0;
            if (pill != null && pill.imeOpen != imeVisible) {
                pill.imeOpen = imeVisible;
                if (imeVisible) {
                    uiHandler.removeCallbacks(idleCollapse);
                } else {
                    resetIdle();
                }
            }
            if (!root.safe.equals(reserved)) {
                root.safe = reserved;
                root.requestLayout();
            }
            return insets;
        });
        ViewCompat.requestApplyInsets(root);
        surface.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, oright, ob) -> {
            if (r - l == oright - ol && b - t == ob - ot) return;
            reconcileDesktopSurface(surface);
        });
        root.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, oright, ob) -> {
            if (oright > ol && ob > ot && (r - l != oright - ol || b - t != ob - ot)) {
                layoutResizeGeneration = sessionCoordinator.latestResizeTelemetry().generation();
                layoutAwaitingFrame = true;
                pill.material(true);
            }
        });
        hudController.bindRecovery(this::readRecoverySignals,
                pendingResize -> pill.material(pendingResize || layoutAwaitingFrame));
        hudController.hudContainer().setOnClickListener(v -> {
            setCollapsed(!collapsed, false);
            if (collapsed && activeHostDialog == null) surface.requestFocus();
        });
        // If the IME leaves less than one real target, the canvas stays unobstructed.
        ViewCompat.addAccessibilityAction(surface, "收拢桌面控制", (v, args) -> { setCollapsed(true, false); return true; });
        ViewCompat.addAccessibilityAction(surface, "桌面工具", (v, args) -> { showMore(); return true; });
        ViewCompat.addAccessibilityAction(surface, "返回终端", (v, args) -> btnSwitchTerminal.performClick());
        if (waylandMenu != null) {
            ViewCompat.addAccessibilityAction(surface, "全屏 Vulkan", (v, args) -> {
                showWaylandActions();
                return true;
            });
        }
        tinyBack = new androidx.activity.OnBackPressedCallback(false) {
            @Override public void handleOnBackPressed() {
                setCollapsed(true, false);
                var controller = ViewCompat.getWindowInsetsController(surface);
                if (controller != null) controller.hide(WindowInsetsCompat.Type.ime());
                showMore();
            }
        };
        getOnBackPressedDispatcher().addCallback(this, tinyBack);
        pill.getViewTreeObserver().addOnGlobalFocusChangeListener((oldFocus, newFocus) -> resetIdle());
        setCollapsed(false, false);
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
        pill = new DesktopGlassControlPill();
        LinearLayout topBarRoot = pill;
        topBarRoot.setOrientation(LinearLayout.VERTICAL);
        int barPad = getResources().getDimensionPixelSize(R.dimen.oe_space_sm);
        int gap = getResources().getDimensionPixelSize(R.dimen.oe_space_sm);
        int actionHeight = getResources().getDimensionPixelSize(R.dimen.oe_btn_h_secondary);
        topBarRoot.setPadding(barPad, barPad, barPad, barPad);
        ViewCompat.setOnApplyWindowInsetsListener(topBarRoot, (v, insets) -> {
            Insets cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout());
            Insets bottom = insets.getInsets(WindowInsetsCompat.Type.ime() | WindowInsetsCompat.Type.systemBars());
            v.setPadding(barPad + cutout.left, barPad + cutout.top, barPad + cutout.right, barPad);
            if (v.getLayoutParams() instanceof FrameLayout.LayoutParams lp) {
                int margin = Math.max(cutout.bottom, bottom.bottom);
                pill.insetBottom = margin;
                if (lp.bottomMargin != margin) { lp.bottomMargin = margin; v.setLayoutParams(lp); }
            }
            return insets;
        });

        LinearLayout controlsRow = new LinearLayout(this);
        controlsRow.setOrientation(LinearLayout.HORIZONTAL);
        controlsRow.setGravity(Gravity.CENTER_VERTICAL);
        controlsRow.setBaselineAligned(false);

        btnSwitchTerminal = topBarButton(R.string.desktop_open_terminal, false);
        Button btnPointerCapture = topBarButton(R.string.mouse_capture, true);
        pointerCapture = btnPointerCapture;
        Button btnToggleTouchMode = topBarButton(R.string.touch_mode_trackpad_label, false);
        touchMode = btnToggleTouchMode;

        btnSwitchTerminal.setOnClickListener(v -> {
            settleWindowKeys();
            DualModeNavigation.navigateToTerminal(DesktopActivity.this, instanceId, bridgeToken);
        });
        inputController.attachPointerCaptureButton(btnPointerCapture);
        inputController.attachTouchModeButton(btnToggleTouchMode);

        LinearLayout.LayoutParams switchParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, actionHeight);
        LinearLayout.LayoutParams gapParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, actionHeight);
        gapParams.setMarginStart(gap);
        if (supportsWaylandActions()) {
            cubeAction = addAction(controlsRow, "启动立方体", () -> runWaylandAction(WindowAction.CUBE));
            cubeAction.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            waylandMenu = addAction(controlsRow, "全屏 Vulkan ▾", this::showWaylandActions);
            waylandMenu.setContentDescription("全屏 Vulkan，展开应用控制");
        }
        controlsRow.addView(btnSwitchTerminal, switchParams);
        controlsRow.addView(btnPointerCapture, gapParams);
        controlsRow.addView(btnToggleTouchMode, gapParams);
        addAction(controlsRow, "屏幕键盘", () -> inputController.virtualKeyBar().toggleSoftKeyboard());
        clipboard = addAction(controlsRow, "", this::toggleClipboard);
        updateClipboardLabel();
        addAction(controlsRow, "刷新 / 重连", this::requestRecovery);
        addAction(controlsRow, "更多设置", this::showMore);
        addAction(controlsRow, "安全离开", this::leaveDesktop);
        if (waylandMenu != null) {
            for (int i = 1; i < controlsRow.getChildCount(); i++) {
                var params = (LinearLayout.LayoutParams) controlsRow.getChildAt(i).getLayoutParams();
                params.setMarginStart(gap);
            }
            for (Button button : new Button[]{cubeAction, waylandMenu, btnSwitchTerminal}) {
                button.setPaddingRelative(gap, button.getPaddingTop(), gap, button.getPaddingBottom());
            }
        }

        HorizontalScrollView controlsScroll = new HorizontalScrollView(this);
        controlsScroll.setHorizontalScrollBarEnabled(waylandMenu != null);
        controlsScroll.setFillViewport(true);
        tools = controlsScroll;
        controlsScroll.addView(controlsRow);
        topBarRoot.addView(controlsScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams hudParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hudParams.topMargin = gap;
        topBarRoot.addView(hudController.hudContainer(), hudParams);
        keys = inputController.buildKeyBar();
        topBarRoot.addView(keys);
        dock = buildLandscapeDock();
        topBarRoot.addView(dock);
        return topBarRoot;
    }

    private final class DockScrollView extends ScrollView {
        private final android.graphics.Paint cuePaint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path cuePath = new android.graphics.Path();

        DockScrollView() {
            super(DesktopActivity.this);
            cuePaint.setStyle(android.graphics.Paint.Style.STROKE);
            cuePaint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            cuePaint.setStrokeJoin(android.graphics.Paint.Join.ROUND);
            cuePaint.setStrokeWidth(Math.max(1f, dp(2)));
        }

        @Override protected void dispatchDraw(android.graphics.Canvas canvas) {
            super.dispatchDraw(canvas);
            boolean moreBelow = canScrollVertically(1);
            boolean moreAbove = canScrollVertically(-1);
            if (!moreBelow && !moreAbove) return;
            var palette = new ThemeStore(getContext()).resolve(getContext());
            cuePaint.setColor(ColorUtils.setAlphaComponent(palette.getText(), 210));
            float cx = getWidth() / 2f;
            float half = dp(5);
            float h = dp(3);
            if (moreBelow) {
                float cy = getHeight() - dp(4);
                cuePath.reset();
                cuePath.moveTo(cx - half, cy - h);
                cuePath.lineTo(cx, cy + h);
                cuePath.lineTo(cx + half, cy - h);
                canvas.drawPath(cuePath, cuePaint);
            }
            if (moreAbove) {
                float cy = dp(4);
                cuePath.reset();
                cuePath.moveTo(cx - half, cy + h);
                cuePath.lineTo(cx, cy - h);
                cuePath.lineTo(cx + half, cy + h);
                canvas.drawPath(cuePath, cuePaint);
            }
        }
    }

    private ScrollView buildLandscapeDock() {
        ScrollView scroll = new DockScrollView();
        scroll.setVisibility(View.GONE);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setScrollbarFadingEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        railActions = new DesktopActionRail(this, Boolean.TRUE.equals(pill.lastSolid));
        LinearLayout row = railActions;
        scroll.addView(row, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        // Keep "返回终端" first so even a 1-row landscape IME viewport exposes it in 1 tap.
        dockAction(row, "终端", "返回终端", () -> btnSwitchTerminal.performClick());
        dockAction(row, "键盘", "打开屏幕键盘", () -> inputController.virtualKeyBar().toggleSoftKeyboard());
        dockAction(row, "工具", "桌面工具与连接状态", this::showMore);
        dockAction(row, "窗口", "排列或切换窗口", this::showWindowLayout);
        dockAction(row, "按键", "显示虚拟按键", this::showGuestKeys);
        if (waylandMenu != null)
            dockVulkan = dockAction(row, "全屏", "全屏 Vulkan，展开应用控制", this::showWaylandActions);
        dockAction(row, "状态", "桌面状态与恢复详情", this::showDesktopStatus);
        return scroll;
    }

    private Button dockAction(LinearLayout row, String label, String description, Runnable action) {
        MaterialButton button = (MaterialButton) addAction(row, label, action);
        button.setContentDescription(description);
        button.setTooltipText(description);
        railActions.style(button);
        button.setOnClickListener(view -> {
            railActions.focusItem(view);
            action.run();
        });
        return button;
    }

    private void showGuestKeys() {
        setCollapsed(false, false);
        pill.showKeys = true;
        pill.requestLayout();
        surfaceController.view().requestFocus();
    }

    private void showWindowLayout() {
        var shortcuts = VirtualKeyBar.WindowShortcut.values();
        String[] labels = {"靠左半屏  ·  Super + ←", "靠右半屏  ·  Super + →", "最大化或还原  ·  Super + M",
                "新建桌面终端  ·  Super + Enter", "切换窗口  ·  Alt + Tab"};
        Route target = new Route(session, observedDisplayChannel,
                session == null ? -1 : session.desktopTransportEpoch());
        chooseDesktopAction("窗口快捷键", labels, which -> {
            VirtualKeyBar bar = inputController.virtualKeyBar();
            if (!currentRoute(target, bar.getChannel()) || sessionCoordinator.needsNewDisplayBinding()
                    || !bar.pressWindowShortcut(shortcuts[which])) {
                Toast.makeText(this, "窗口快捷键未送达，请核对桌面连接。", Toast.LENGTH_SHORT).show();
            }
            surfaceController.view().post(() -> {
                if (desktopForeground && activeHostDialog == null) surfaceController.view().requestFocus();
            });
        });
    }

    private Button addAction(LinearLayout row, String name, Runnable action) {
        MaterialButton b = topBarButton(R.string.dialog_close, false);
        b.setText(name);
        b.setMinHeight(dp(48));
        b.setOnClickListener(v -> action.run());
        row.addView(b);
        return b;
    }

    private void toggleClipboard() {
        boolean next = !peripheralController.isClipboardSyncEnabled();
        new SettingsManager(this).setDesktopClipboardSyncEnabled(next);
        peripheralController.setClipboardSyncEnabled(next);
        updateClipboardLabel();
    }
    private void updateClipboardLabel() {
        clipboard.setText(peripheralController.isClipboardSyncEnabled() ? "剪贴板同步：开" : "剪贴板同步：关");
    }
    private void requestRecovery() {
        if (sessionCoordinator.needsNewDisplayBinding()) {
            leaveDesktop();
            return;
        }
        boolean force = hudController.needsRecovery();
        boolean queued = sessionCoordinator.requestDisplayRecovery(force);
        Toast.makeText(this, queued ? (force ? "已请求刷新，等待已确认的新帧" : "已请求核对画面状态")
                        : "暂不能发起刷新或已有请求，请查看状态",
                Toast.LENGTH_SHORT).show();
    }
    private void leaveDesktop() {
        boolean replaced = sessionCoordinator.needsNewDisplayBinding();
        String explanation = replaced ? "新显示通道需要新窗口。安全离开旧桌面后，请从终端重新打开。"
                + "Guest 不会停止；若同一实例的其他桌面不再更新 GPU 状态，可重新打开对应窗口。"
                : "关闭此桌面窗口，不停止 Guest。";
        confirmDesktopAction(replaced ? "安全离开旧桌面？" : "离开桌面？", explanation, "安全离开", "取消", this::finish);
    }

    private Object beginHostDialog() {
        settleWindowKeys();
        // The host menu shares the guest window. A visible terminal IME can
        // otherwise cover most of the menu in landscape. Hide, never toggle.
        var ime = getSystemService(android.view.inputmethod.InputMethodManager.class);
        if (ime != null) ime.hideSoftInputFromWindow(getWindow().getDecorView().getWindowToken(), 0);
        Object token = new Object();
        activeHostDialog = token;
        return token;
    }

    private void endHostDialog(Object token) {
        if (activeHostDialog == token) activeHostDialog = null;
    }

    private void confirmDesktopAction(String title, String message, String ok, String cancel, Runnable action) {
        confirmDesktopAction(title, message, ok, cancel, false, action);
    }

    private void confirmDesktopAction(String title, String message, String ok, String cancel,
            boolean destructive, Runnable action) {
        if (isFinishing() || isDestroyed()) return;
        Object token = beginHostDialog();
        var handle = OeDialogs.confirm(this, title, message, ok, cancel, destructive, destructive, action,
                ignored -> endHostDialog(token));
        if (handle == null || !handle.isShowing()) endHostDialog(token);
    }

    // OeDialogHost is a sibling overlay, not a new Android window. Its own dismissal/replace
    // receipt (rather than focus or alpha) decides when new physical keys can return to Guest.
    void chooseDesktopAction(String title, String[] options, java.util.function.IntConsumer pick) {
        var host = io.github.nyzeep.orchestella.ui.design.components.OeDialogHost.of(this);
        if (host == null || isFinishing() || isDestroyed()) return;
        Object token = beginHostDialog();
        host.show(new io.github.nyzeep.orchestella.ui.design.components.OeDialogSpec(
                title, null, java.util.Arrays.asList(options), which -> { pick.accept(which); return kotlin.Unit.INSTANCE; },
                null, null, null, null, null, true, null, false,
                ignored -> { endHostDialog(token); return kotlin.Unit.INSTANCE; }));
    }

    private void showDesktopStatus() {
        confirmDesktopAction("恢复详情", hudController.recoveryDetail(),
                getString(R.string.dialog_close), null, () -> {});
    }

    private void showMore() {
        var options = new java.util.LinkedHashMap<String, Runnable>();
        // Keep exit-to-terminal and IME dismissal at the top on short/IME viewports.
        options.put("返回终端", () -> btnSwitchTerminal.performClick());
        if (pill.imeOpen || pill.singleTarget) {
            options.put("收起键盘", () -> {
                var ime = getSystemService(android.view.inputmethod.InputMethodManager.class);
                if (ime != null) ime.hideSoftInputFromWindow(getWindow().getDecorView().getWindowToken(), 0);
            });
        }
        options.put("恢复详情", this::showDesktopStatus);
        options.put("刷新 / 重连", this::requestRecovery);
        options.put("窗口快捷键", this::showWindowLayout);
        if (observedDisplayChannel instanceof UmlDisplaySession display && display.offersLayerBlend()) {
            boolean enable = !display.layerBlendActive();
            options.put(enable ? "试用 Vulkan 透明混合" : "恢复 Pixman 透明混合", () -> {
                if (!desktopForeground || observedDisplayChannel != display || !display.offersLayerBlend()) return;
                boolean accepted = display.requestLayerBlend(enable);
                String text = !accepted ? "通道不可用，继续使用 Pixman"
                        : enable ? "已请求透明混合。跨系统传输可能较慢，实际采用次数见状态栏。"
                        : "已恢复 Pixman，应用仍可使用 Vulkan";
                Toast.makeText(this, text, Toast.LENGTH_LONG).show();
            });
        }
        if (pill.singleTarget)
            options.put("屏幕键盘", () -> inputController.virtualKeyBar().toggleSoftKeyboard());
        else options.put("虚拟按键", this::showGuestKeys);
        options.put("切换触控模式（当前为" + touchMode.getText() + "）", () -> touchMode.performClick());
        options.put("触控板灵敏度", () -> touchMode.performLongClick());
        if (pointerCapture.isEnabled() && pointerCapture.getVisibility() == View.VISIBLE)
            options.put(pointerCapture.getText().toString(), () -> pointerCapture.performClick());
        options.put(clipboard.getText().toString(), this::toggleClipboard);
        if (waylandMenu != null && supportsWaylandActions()) options.put("全屏 Vulkan", this::showWaylandActions);
        options.put("收拢桌面控制", () -> setCollapsed(true, false));
        options.put("安全离开", this::leaveDesktop);
        String[] actions = options.keySet().toArray(new String[0]);
        chooseDesktopAction("桌面控制", actions, which -> options.get(actions[which]).run());
    }

    private boolean supportsWaylandActions() {
        return WaylandAppControl.supported(BuildConfig.IS_ISOLATED_QA_BUILD, getPackageName(),
                DesktopEntryPolicy.isQaDesktopEntryEnabled(), session instanceof UmlInstanceLauncher.Session
                        && observedDisplayChannel instanceof UmlDisplaySession);
    }

    private enum WindowAction {
        CUBE(WaylandAppControl.Action.CUBE), STOP(WaylandAppControl.Action.STOP),
        FOOT(WaylandAppControl.Action.FOOT), ATTACH("正在接入应用"), DETACH("正在切回桌面");

        final WaylandAppControl.Action guest;
        final String progress;

        WindowAction(WaylandAppControl.Action guest) {
            this.guest = guest;
            progress = guest.progress;
        }

        WindowAction(String progress) {
            guest = null;
            this.progress = progress;
        }
    }

    private void showWaylandActions() {
        if (waylandMenu == null || !supportsWaylandActions() || !desktopForeground || isFinishing() || isDestroyed()) return;
        // A platform popup scrolls on a short display and owns keyboard navigation until dismissal.
        Object token = beginHostDialog();
        var popup = new android.widget.PopupMenu(this, waylandMenu.isShown() ? waylandMenu
                : dockVulkan != null && dockVulkan.isShown() ? dockVulkan : surfaceController.view());
        var menu = popup.getMenu();
        if (waylandWorker == null) {
            menu.add("启动立方体").setOnMenuItemClickListener(item -> runWaylandAction(WindowAction.CUBE));
            menu.add("接入当前应用").setOnMenuItemClickListener(item -> runWaylandAction(WindowAction.ATTACH));
            menu.add("切回桌面合成").setOnMenuItemClickListener(item -> runWaylandAction(WindowAction.DETACH));
            menu.add("退出当前应用").setOnMenuItemClickListener(item -> {
                confirmDesktopAction("退出当前全屏应用？",
                        "将关闭此桌面用户通过 wl-vk 启动的应用，未保存的内容可能丢失。只想保留应用时，请选「切回桌面合成」。",
                        "退出应用", "取消", true, () -> runWaylandAction(WindowAction.STOP));
                return true;
            });
            menu.add("打开桌面终端").setOnMenuItemClickListener(item -> runWaylandAction(WindowAction.FOOT));
        }
        menu.add("状态与用法").setOnMenuItemClickListener(item -> {
            String current = readRecoverySignals().windowStatus(desktopForeground, displayConnected());
            String last = lastWaylandAction == null ? "" : (waylandWorker == null ? "\n上次操作：" : "\n操作中：")
                    + lastWaylandAction;
            confirmDesktopAction("全屏 Vulkan", "打开时状态：" + current + last
                            + "\n\n立方体按 Esc 退出。也可在桌面终端运行 wl-vk，再选「接入当前应用」。"
                            + "全屏接入支持单屏、正常方向和 1 倍或 2 倍缩放。"
                            + "\n\n切回桌面合成会保留应用。退出失败时可在桌面终端运行 wl-vk --stop。",
                    getString(R.string.dialog_close), null, () -> {});
            return true;
        });
        popup.setOnDismissListener(ignored -> endHostDialog(token));
        popup.show();
    }

    private void reportWayland(String message) {
        lastWaylandAction = message;
        readRecoverySignals();
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private boolean displayConnected() {
        return observedDisplayChannel != null && observedDisplayChannel.isConnected()
                && desktopSessionForInstance(instanceId) == session && !sessionCoordinator.needsNewDisplayBinding();
    }

    private String waylandLaunchBlocker(UmlInstanceLauncher.Session owner, UmlDisplaySession display,
            HostCompositorBridge bridge, BridgeClient control) {
        if (owner.desktopTransportEpoch() <= 0 || !display.isConnected())
            return "桌面连接尚未就绪，请等待重连或点「刷新 / 重连」。";
        if (control == null || "failed".equals(control.readinessState()))
            return "实例控制通道已断开，请返回终端检查会话。";
        if (!display.isShmActive())
            return "当前没有使用共享内存显示。请切换到共享内存桌面后重试。";
        if (sessionCoordinator.isWaitingForResizeFrame())
            return sessionCoordinator.hasDisplayedPendingResize()
                    ? "新尺寸已显示，请等待来宾确认后再接入。" : "桌面正在调整分辨率，请等待新尺寸画面。";
        if (!sessionCoordinator.hasCurrentPresentationEvidence())
            return "当前连接尚未验证桌面画面，请点「刷新 / 重连」后重试。";
        if (owner.getGpuDaemonPid() <= 0)
            return "实例的图形服务未运行，请检查 GPU 设置和运行状态。";
        if (bridge == null || !bridge.isSocketListening())
            return "全屏合成服务尚未就绪，请稍后重试或继续使用桌面合成。";
        return null;
    }

    private boolean runWaylandAction(WindowAction action) {
        if (waylandWorker != null || !desktopForeground || !supportsWaylandActions()
                || isFinishing() || isDestroyed() || !(observedDisplayChannel instanceof UmlDisplaySession display)
                || !(session instanceof UmlInstanceLauncher.Session owner)) return true;
        long epoch = owner.desktopTransportEpoch();
        long revision = sessionCoordinator.currentStreamRevision();
        BridgeClient control = owner.bridgeClient();
        HostCompositorBridge bridge = display.hostCompositorBridge();
        if (owner.displayChannel() != display || desktopSessionForInstance(instanceId) != owner
                || !owner.isRuntimeAlive()) {
            reportWayland("桌面通道已更换，请重新打开桌面。");
            return true;
        }
        boolean attach = action == WindowAction.CUBE || action == WindowAction.ATTACH;
        String blocker = attach ? waylandLaunchBlocker(owner, display, bridge, control) : null;
        if (blocker != null) {
            reportWayland(blocker);
            return true;
        }
        int request = ++windowAction;
        java.util.function.BooleanSupplier current = () -> request == windowAction
                && !Thread.currentThread().isInterrupted() && owner == ExecutionSessionRegistry.get(instanceId)
                && display == owner.displayChannel() && owner.desktopTransportEpoch() == epoch
                && owner.bridgeClient() == control && DesktopEntryPolicy.isQaDesktopEntryEnabled()
                && (!attach || (sessionCoordinator.currentStreamRevision() == revision && display.isShmActive()
                        && control != null && !"failed".equals(control.readinessState())
                        && !sessionCoordinator.isWaitingForResizeFrame()
                        && display.hostCompositorBridge() == bridge && bridge.isSocketListening()));
        cubeAction.setEnabled(false);
        cubeAction.setText(action.progress + "…");
        reportWayland(action.progress + "…");
        waylandWorker = new Thread(() -> {
            String result;
            try {
                // The HUD can retain a static frame during a routine HELLO/PING. A new
                // action still waits off the UI thread for the original authenticated bridge.
                if (attach) {
                    for (int i = 0; i < 80 && current.getAsBoolean()
                            && "reauthenticating".equals(control.readinessState()); i++) Thread.sleep(25);
                }
                result = attach && !control.isReady()
                        ? "控制通道尚未完成认证，请稍后重试。"
                        : performWaylandAction(action, owner, display, bridge, current);
            } catch (InterruptedException cancelled) {
                return;
            } catch (RuntimeException unavailable) {
                result = WaylandAppControl.Result.FAILED.message;
            }
            String message = result;
            uiHandler.post(() -> {
                if (request != windowAction || !desktopForeground || isFinishing() || isDestroyed()) return;
                boolean valid = current.getAsBoolean();
                endWaylandAction();
                reportWayland(valid ? message : "连接已变化。请检查桌面，重新接入或退出当前应用。");
            });
        }, "wayland-app-control");
        waylandTimeout = () -> {
            if (request != windowAction) return;
            endWaylandAction();
            reportWayland(WaylandAppControl.Result.TIMEOUT.message);
        };
        uiHandler.postDelayed(waylandTimeout, action == WindowAction.CUBE ? 26_000 : 18_000);
        waylandWorker.start();
        return true;
    }

    private void endWaylandAction() {
        windowAction++;
        if (waylandWorker == null) return;
        uiHandler.removeCallbacks(waylandTimeout);
        waylandTimeout = null;
        waylandWorker.interrupt();
        waylandWorker = null;
        cubeAction.setText("启动立方体");
        cubeAction.setEnabled(true);
    }

    /** No waiting on the HUD thread, display evidence executor or any user terminal. */
    private static String performWaylandAction(WindowAction action, UmlInstanceLauncher.Session owner,
            UmlDisplaySession display, HostCompositorBridge bridge, java.util.function.BooleanSupplier current)
            throws InterruptedException {
        if (action.guest != null) {
            var result = WaylandAppControl.run(owner.secondaryTerminals(), action.guest, current);
            if (result == WaylandAppControl.Result.STOPPED && current.getAsBoolean()) {
                display.setWindowComposition(false);
            }
            if (result != WaylandAppControl.Result.LAYERS) return result.message;
        }
        if (!current.getAsBoolean()) return WaylandAppControl.Result.FAILED.message;
        if (action == WindowAction.DETACH) {
            return display.setWindowComposition(false) ? "已切回桌面合成，未关闭应用。"
                    : "未能切回桌面，请刷新后重试。";
        }
        long before = bridge.lastCompositeNs();
        display.setWindowComposition(true);
        for (int i = 0; i < 60 && current.getAsBoolean(); i++) {
            if (display.hasSceneStream() && bridge.lastCompositeNs() > before
                    && bridge.getStats().activeLayers() == 1
                    && display.presentationPolicyDecision().tier()
                    == HostCompositePolicy.PresentationTier.HOST_COMPOSITE_ACTIVE) {
                return "已接入全屏应用。按 Esc 可退出立方体。";
            }
            // A late layer relay can retry its metadata connection, never the application launch.
            if (i == 19 && !display.hasSceneStream()) display.setWindowComposition(true);
            Thread.sleep(100);
        }
        return action == WindowAction.CUBE
                ? "立方体已启动，全屏接入超时。请查看桌面，再接入或退出当前应用。"
                : "未收到新的全屏画面。请确认应用正在运行，再重新接入。";
    }

    private DesktopHudController.Signals readRecoverySignals() {
        DisplayChannel channel = observedDisplayChannel;
        UmlDisplaySession uml = channel instanceof UmlDisplaySession u ? u : null;
        long events = uml != null ? uml.acceptedInputCount()
                : channel instanceof RfbDisplaySession r ? r.statistics().inputEvents() : 0;
        if (layoutAwaitingFrame) {
            var resize = sessionCoordinator.latestResizeTelemetry();
            if (resize.generation() > layoutResizeGeneration && resize.isFirstFramePresented())
                layoutAwaitingFrame = false;
        }
        boolean shm = uml != null && uml.isShmActive();
        boolean rfbFallback = uml != null && uml.wasShmFallbackTriggered()
                && uml.activeTransport() == UmlDisplaySession.ActiveTransport.RFB;
        var policy = shm ? uml.presentationPolicyDecision() : null;
        boolean shmFallback = shm && policy.tier() == HostCompositePolicy.PresentationTier.FALLBACK_SHM
                && policy.reasonCode() != HostCompositePolicy.ReasonCode.SHM_ACTIVE;
        long compositeNs = 0;
        if (desktopForeground && (hasWindowFocus() || activeHostDialog != null) && shm
                && policy.tier() == HostCompositePolicy.PresentationTier.HOST_COMPOSITE_ACTIVE
                && uml.hasSceneStream()) {
            HostCompositorBridge bridge = uml.hostCompositorBridge();
            if (bridge != null && !bridge.isOwnSurfaceAttached() && bridge.hasActiveLayers()) {
                long stamp = bridge.lastCompositeNs();
                if (sessionCoordinator.isCurrentComposite(stamp)) compositeNs = stamp;
            }
        }
        var signals = new DesktopHudController.Signals(sessionCoordinator.hasCurrentPresentationEvidence(),
                session instanceof RuntimeOwnedSession r && r.isRuntimeAlive(),
                session == null ? 0 : session.desktopTransportEpoch(),
                session == null ? null : session.networkDiagnostic(),
                rfbFallback || shmFallback, shmFallback ? "全屏合成中断，可重新接入应用"
                        : uml == null ? null : uml.lastFallbackReason(), events, sessionCoordinator.isWaitingForResizeFrame(),
                sessionCoordinator.needsNewDisplayBinding() ? "DISPLAY_CHANNEL_REPLACED"
                        : channel == null ? "NO_DISPLAY_CHANNEL" : channel.state() == DisplayChannel.ConnectionState.ERROR
                        ? (uml != null ? uml.message() : "DISPLAY_CHANNEL_ERROR") : "DISPLAY_CHANNEL_CLOSED",
                compositeNs, shm, sessionCoordinator.hasDisplayedPendingResize(),
                shm ? uml.desktopVulkanBlends() : 0);
        if (waylandMenu != null) {
            String current = signals.windowStatus(desktopForeground && hasWindowFocus(), displayConnected());
            String description = "全屏 Vulkan，展开应用控制。当前：" + current;
            if (!description.equals(waylandMenu.getContentDescription()))
                waylandMenu.setContentDescription(description);
            if (dockVulkan != null && !description.equals(dockVulkan.getContentDescription()))
                dockVulkan.setContentDescription(description);
        }
        return signals;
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
        confirmDesktopAction(getString(R.string.desktop_headless_title),
                getString(R.string.desktop_headless_message), getString(R.string.instance_open_terminal),
                getString(R.string.dialog_close), () -> {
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
        return "—";
    }

    private void observeDisplayEncoding(DisplayChannel channel) {
        if (observedDisplayChannel != null && encodingStateListener != null) {
            observedDisplayChannel.removeStateListener(encodingStateListener);
        }
        observedDisplayChannel = channel;
        sessionCoordinator.forgetPresentation();
        if (channel == null) {
            encodingStateListener = null;
            return;
        }
        var lastStream = new java.util.concurrent.atomic.AtomicReference<String>();
        encodingStateListener = (state, detail) -> {
            if (channel != observedDisplayChannel) return;
            String next = state != DisplayChannel.ConnectionState.CONNECTED ? null :
                    channel instanceof UmlDisplaySession u ? u.activeTransport().name() : "RFB";
            String previous = lastStream.getAndSet(next);
            if (previous != null && !previous.equals(next)) sessionCoordinator.onStreamDiscontinuity();
            uiHandler.post(() -> {
                if (channel == observedDisplayChannel && !isFinishing() && !isDestroyed() && hudController != null)
                    hudController.setEncodingLabel(resolveEncodingLabel());
            });
        };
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

    static ExecutionSession desktopSessionForInstance(String instanceId) {
        ExecutionSession requested = ExecutionSessionRegistry.get(instanceId);
        return requested instanceof UmlInstanceLauncher.Session &&
                !UmlInstanceLauncher.isUmlDesktopTransportEnabledForBuild() ? null : requested;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
    }

    @Override
    protected void onStart() {
        super.onStart();
        ServerLeaseRegistry.getInstance().enterInteractiveUi(interactiveUiToken);
    }

    private void reconcileDesktopSurface(WaylandSurfaceView surface) {
        if (!desktopForeground || isFinishing() || isDestroyed()) return;
        int w = surface.getWidth(), h = surface.getHeight();
        if (w <= 0 || h <= 0) return;
        if (session instanceof UmlInstanceLauncher.Session) {
            sessionCoordinator.reconcileForegroundViewport(w, h);
        }
        surface.getController().reconcileViewport(w, h);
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
                || desktopSessionForInstance(instanceId) != session) {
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
        desktopForeground = true;
        if (session instanceof UmlInstanceLauncher.Session) {
            // Both DisplayMetrics and the previous layout may still describe the sleeping display.
            WaylandSurfaceView surface = surfaceController.view();
            wakeLayout = androidx.core.view.OneShotPreDrawListener.add(surface, () -> {
                wakeLayout = null;
                if (!desktopForeground || isFinishing() || isDestroyed()) return;
                reconcileDesktopSurface(surface);
                sessionCoordinator.runStartupNegotiation();
            });
            ViewCompat.requestApplyInsets(surface.getRootView());
            surface.requestLayout();
        } else {
            sessionCoordinator.runStartupNegotiation();
        }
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
        if (waylandWorker != null) {
            lastWaylandAction = "操作已中断，请检查桌面，再尝试接入或退出当前应用。";
        }
        endWaylandAction();
        uiHandler.removeCallbacks(idleCollapse);
        if (sessionCoordinator != null) {
            settleWindowKeys();
        }
        desktopForeground = false;
        if (wakeLayout != null) {
            wakeLayout.removeListener();
            wakeLayout = null;
        }
        if (waylandMenu != null) readRecoverySignals();
        if (sessionCoordinator != null) {
            sessionCoordinator.onBackground();
            hudController.stop();
            peripheralController.onBackground();
            surfaceController.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        ServerLeaseRegistry.getInstance().exitInteractiveUi(interactiveUiToken);
        if (surfaceController != null) {
            surfaceController.onStop();
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        ServerLeaseRegistry.getInstance().exitInteractiveUi(interactiveUiToken);
        // Teardown order mirrors the pre-split activity: coordinator state, renderer
        // observer, HUD loop, peripherals, input, surface last.
        if (sessionCoordinator != null) {
            observeDisplayEncoding(null);
            sessionCoordinator.onActivityDestroyed();
            surfaceController.clearPresentationObserver();
            hudController.stop();
            peripheralController.onActivityDestroyed();
            inputController.detach();
            surfaceController.onActivityDestroyed();
        }
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (waylandMenu != null) readRecoverySignals();
        if (!hasFocus) settleWindowKeys();
        if (hasFocus) {
            enableImmersiveMode();
            resetIdle();
        }
        if (peripheralController != null) peripheralController.onWindowFocusChanged(hasFocus);
    }

    private boolean currentRoute(Route r, DisplayChannel ch) {
        return desktopForeground && r.owner() != null && r.owner() == session && ExecutionSessionRegistry.get(instanceId) == r.owner()
                && ch != null && ch == r.link() && ch == session.displayChannel() && ch.isConnected()
                && r.epoch() == session.desktopTransportEpoch() && (!session.requiresVerifiedCaptureGeneration() || r.epoch() > 0);
    }

    private void settleWindowKeys() {
        consumed.clear();
        nativeKeys.clear();
        if (guestKeys.isEmpty()) return;
        var owned = new java.util.HashMap<>(guestKeys);
        guestKeys.clear(); // losing focus, pausing and the real late UP can all follow
        long now = android.os.SystemClock.uptimeMillis();
        owned.forEach((id, target) -> {
            // Release only keys actually delivered. Old meta bits would synthesize phantom
            // modifiers in RFB after the physical modifiers have been released.
            KeyEvent up = new KeyEvent(now, now, KeyEvent.ACTION_UP, id.code(), 0, 0, id.device(), id.scan());
            inputController.dispatchKeyEvent(up, ch -> currentRoute(target, ch), ch -> {});
        });
    }

    // Preserve physical-key ownership across focus moves; native handling is not a guest receipt.
    @SuppressLint("RestrictedApi")
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (inputController == null) {
            return super.dispatchKeyEvent(event);
        }
        int key = event.getKeyCode();
        PhysicalKey id = new PhysicalKey(event.getDeviceId(), event.getScanCode(), key);
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN, up = event.getAction() == KeyEvent.ACTION_UP;
        if (!down && !up) return super.dispatchKeyEvent(event);
        if (activeHostDialog != null) {
            if (down) nativeKeys.add(id); else nativeKeys.remove(id);
            return super.dispatchKeyEvent(event);
        }
        if (consumed.contains(id)) { if (up) consumed.remove(id); return true; }
        if (nativeKeys.contains(id)) { if (up) nativeKeys.remove(id); return super.dispatchKeyEvent(event); }
        Route owner = up ? guestKeys.remove(id) : guestKeys.get(id);
        if (owner != null) {
            inputController.dispatchKeyEvent(event, ch -> currentRoute(owner, ch), ch -> {});
            return true;
        }
        if (up || event.getRepeatCount() > 0) return super.dispatchKeyEvent(event);
        if (key == KeyEvent.KEYCODE_MENU && pill != null && pill.tiny) {
            consumed.add(id); showMore(); return true;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN && DesktopKeyMapper.hostShortcut(event)) {
            if (event.getRepeatCount() == 0) {
                consumed.add(id);
                switch (key) {
                    case KeyEvent.KEYCODE_H -> setCollapsed(!collapsed, true);
                    case KeyEvent.KEYCODE_T -> btnSwitchTerminal.performClick();
                    case KeyEvent.KEYCODE_R -> requestRecovery();
                    case KeyEvent.KEYCODE_K -> inputController.virtualKeyBar().toggleSoftKeyboard();
                    case KeyEvent.KEYCODE_C -> toggleClipboard();
                    case KeyEvent.KEYCODE_P -> touchMode.performClick();
                    case KeyEvent.KEYCODE_COMMA -> showMore();
                    case KeyEvent.KEYCODE_X -> leaveDesktop();
                    default -> { }
                }
            }
            return true;
        }
        if (pill != null && pill.hasFocus()) {
            if (key == KeyEvent.KEYCODE_ESCAPE) {
                consumed.add(id);
                if (!pill.side && !collapsed) setCollapsed(true, false);
                surfaceController.view().requestFocus();
                return true;
            }
            // Native focus traversal and button activation must not fall through to guest input.
            nativeKeys.add(id);
            return super.dispatchKeyEvent(event);
        }
        Route route = new Route(session, session == null ? null : session.displayChannel(),
                session == null ? -1 : session.desktopTransportEpoch());
        Boolean handled = inputController.dispatchKeyEvent(event, ch -> currentRoute(route, ch),
                ch -> guestKeys.put(id, route));
        if (!guestKeys.containsKey(id)) {
            if (Boolean.TRUE.equals(handled)) consumed.add(id); else nativeKeys.add(id);
        }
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
