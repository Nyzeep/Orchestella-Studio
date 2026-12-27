package io.github.nyzeep.orchestella;

import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.ComponentActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.GravityCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.BridgeControl;
import io.github.nyzeep.orchestella.runtime.engineqemu.QemuProcessLauncher;
import io.github.nyzeep.orchestella.ui.design.components.OeDialogs;
import io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle;
import io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle.ButtonSize;
import io.github.nyzeep.orchestella.ui.design.components.TerminalChrome;
import io.github.nyzeep.orchestella.ui.design.tokens.OeTypeRole;
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3RuntimeIdentityView;
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3ColorTokens;
import io.github.nyzeep.orchestella.ui.theme.AppTheme;
import io.github.nyzeep.orchestella.ui.theme.SurfaceOpacity;
import io.github.nyzeep.orchestella.ui.theme.ThemeApplier;
import io.github.nyzeep.orchestella.ui.theme.ThemeStore;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle;
import io.github.nyzeep.orchestella.terminal.MultiTerminalSessionManager;
import io.github.nyzeep.orchestella.terminal.TerminalDrawerPanel;
import io.github.nyzeep.orchestella.terminal.TerminalSessionInstance;
import io.github.nyzeep.orchestella.flutterbridge.WorkstationRoute;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.function.Consumer;

/**
 * Modern Full Linux terminal activity featuring:
 * <ul>
 *   <li>ANSI 16/256/TrueColor VT100 renderer with Dracula palette via {@link ModernTerminalView};</li>
 *   <li>Sticky modifier extra keys bar via {@link MobileAuxiliaryKeyBar};</li>
 *   <li>Soft keyboard adaptive viewport scrolling and edge-to-edge status bar insets.</li>
 * </ul>
 * Conforms to ADR-0002, US-26, and US-27.
 */
public class TerminalActivity extends ComponentActivity {

    /**
     * Optional command handed over by another screen (for example the developer-toolchain
     * card). It is not executed on arrival: the first successful connect opens the existing
     * "send command" dialog with the text already filled in, so the user still decides when
     * to run it and against which prompt.
     */
    public static final String EXTRA_COMMAND_DRAFT = "commandDraft";
    private static final String STATE_INSTANCE_ID = "terminalInstanceId";
    private static final String STATE_FILE_PENDING = "terminalFilePending";

    /**
     * W1-05 (T-14): single-batch budget for the coalescing UI buffer. A stalled
     * main thread used to let {@code pendingOutput} grow without bound; over the
     * budget the oldest bytes are dropped (the canonical screen model in the
     * session pool keeps everything) and a one-time marker is injected.
     */
    private static final int PENDING_OUTPUT_BUDGET_CHARS = 64 * 1024;

    private Handler ui;
    private ModernTerminalView terminalView;
    private TerminalPasteConfirmation pasteConfirmation;
    private FrameLayout contentArea;
    private View offlineCardView;
    private View offlineCardSurface;
    private TextView tvOfflineTitle;
    private TextView tvOfflineMessage;
    private Button btnOfflineAction;
    private Button btnOfflineBack;
    private MobileAuxiliaryKeyBar auxiliaryKeyBar;
    private StickyModifierStateMachine stickyStateMachine;
    private ExecutionSession session;
    private ThemeStore themeStore;
    private TerminalChrome terminalChrome;
    private SettingsManager settingsManager;
    private final Runnable appearanceTask = this::applyAppearance;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener appearanceListener =
            (preferences, key) -> {
                if (ui == null) return;
                // A theme import can touch many keys. Repaint the console only once per batch.
                ui.removeCallbacks(appearanceTask);
                ui.post(appearanceTask);
            };
    private volatile PersistentTerminalSessionPool.SessionHolder attachedHolder;
    private PersistentTerminalSessionPool.SessionHolder ownerHolder;
    private Runnable detachBridgeActions;
    private TerminalWorkspace workspace;
    private boolean openingTerminal;
    private Consumer<String> terminalOutputListener;
    private volatile int bindingGeneration;
    private volatile boolean terminalConnected;
    private String commandDraft;
    private boolean commandDraftOffered;
    private volatile boolean foregroundActive;
    private boolean terminalResumed;
    private volatile int foregroundGeneration;
    private volatile io.github.nyzeep.orchestella.runtime.contract.BridgeClient activeBridgeClient;
    private String bridgeStatus = "正在启动";
    private final java.util.concurrent.ExecutorService resizeExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "terminal-resize-queue");
                thread.setDaemon(true);
                return thread;
            });
    private final Runnable resizeTask = this::sendTerminalResize;
    private final String interactiveUiToken = "terminal:" + java.util.UUID.randomUUID();
    private String instanceId;
    private String bridgeToken;
    private InstanceSessionReconciler sessionReconciler;
    private InstanceLifecycle.FileStore instanceStore;
    private InstanceLifecycle.Controller instanceController;
    private WorkspaceDrawer drawerLayout;
    private LinearLayout rootLayout;
    private TerminalDrawerPanel drawerPanel;
    private Button drawerSettingsButton;
    private Button drawerPowerButton;
    private Button drawerFilesButton;
    private TerminalFileExchange fileExchange;
    private final java.util.concurrent.ExecutorService powerExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "terminal-power");
                thread.setDaemon(true);
                return thread;
            });
    /**
     * Floating session chip (2026-11-14 terminal round). The old 40dp header
     * row above the viewport is gone — the user asked for the output-view bar
     * to disappear while the terminal runs — so the session-list entry is an
     * overlay that costs zero layout height and dims itself when idle.
     */
    private TextView floatingSessionChip;
    private LinearLayout workspaceDock;
    private Button sideSessionButton;
    private enum DockPlacement { BOTTOM, SIDE, INPUT_ONLY }
    private DockPlacement dockPlacement;
    private int tinyWindowAction = View.NO_ID;
    private boolean compactWorkspace;
    private boolean shortSessionTitle;
    private TerminalPtyHub observedHub;
    private final Runnable onHubChange = () -> runOnUiThread(() -> {
        if (!isDestroyed() && observedHub != null) refreshNewTerminalAction();
    });
    private boolean railPinned;
    private boolean drawerOpening;
    private Button railPinButton;
    private Button chromeModeButton;
    private ExecutionStrategyPresentation.RuntimeIdentity sessionRuntimeIdentity;
    private final Runnable dimSessionChip = () -> {
        if (!compactWorkspace && floatingSessionChip != null) floatingSessionChip.setAlpha(0.38f);
    };
    private MultiTerminalSessionManager multiManager;
    private final java.util.concurrent.atomic.AtomicBoolean sessionDeathHandled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private long nextInputNoticeAt;
    private final java.util.concurrent.ExecutorService terminalBgExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "terminal-bg-decode");
                t.setDaemon(true);
                return t;
            });
    private String terminalBgUri;
    private int terminalBgGeneration;
    /** Session-18 W-C.3: set when a direct launch must ask which instance. */
    private java.util.List<InstanceLifecycle.Instance> pendingInstancePicker;
    /**
     * G-10：直启路径的异步实例解析状态机与专用后台 executor。store 读取不再占用
     * 主线程；解析期间主线程渲染占位卡（占位卡族同款），结果回主线程 bind。
     */
    private TerminalDirectLaunchCoordinator<InstanceLifecycle.Instance> directLaunchCoordinator;
    private final java.util.concurrent.ExecutorService directLaunchExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "terminal-directlaunch-store");
                t.setDaemon(true);
                return t;
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        fileExchange = new TerminalFileExchange(this,
                savedInstanceState != null && savedInstanceState.getBoolean(STATE_FILE_PENDING));
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        String requestedId = getIntent().getStringExtra("instanceId");
        String restoredId = savedInstanceState != null ? savedInstanceState.getString(STATE_INSTANCE_ID) : null;
        instanceId = restoredId != null ? restoredId : requestedId;
        if (restoredId == null || restoredId.equals(requestedId)) {
            bridgeToken = getIntent().getStringExtra("bridgeToken");
        }
        commandDraft = takeCommandDraft(getIntent(), instanceId);
        // Direct launch (desktop shortcut / notification) may carry no instanceId.
        // The store read used to run synchronously here on the main thread; since
        // G-10 it runs on the background executor (startDirectLaunchResolution below):
        // the resolving placeholder card renders first, and the outcomes keep the
        // pre-G-10 semantics — one stored instance binds it, several ask via the
        // picker (session-18 W-C.3), zero instances or an unreadable store keeps
        // the missing-instance card (never guess).
        final boolean directLaunchResolutionRequired = instanceId == null || instanceId.isEmpty();
        session = ExecutionSessionRegistry.get(instanceId);
        ui = new Handler(Looper.getMainLooper());
        stickyStateMachine = new StickyModifierStateMachine();

        themeStore = new ThemeStore(this);
        settingsManager = new SettingsManager(this);
        compactWorkspace = getSharedPreferences("terminal_workspace", MODE_PRIVATE).getBoolean("compact", true);
        // The guest shell owns prompts, history and completion. All input streams to it.
        ThemeApplier.prepare(this);

        rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setBackgroundColor(themeStore.resolve().getTerminalBackground());

        // 1. Content area with modern terminal view and offline/crashed recovery card
        contentArea = new FrameLayout(this);
        terminalView = new ModernTerminalView(this);
        TerminalInputSink inputSink = new TerminalInputSink() {
            @Override
            public void sendBytes(byte[] bytes) {
                sendRaw(bytes);
            }

            @Override
            public boolean trySendBytes(byte[] bytes) {
                return sendRaw(bytes);
            }
        };
        terminalView.setInputSink(inputSink);
        pasteConfirmation = new TerminalPasteConfirmation(this, terminalView,
                () -> terminalResumed && terminalConnected && attachedHolder != null
                        && !isFinishing() && !isDestroyed());
        terminalView.setPasteInterceptor(pasteConfirmation::allowPaste);
        terminalView.setStickyStateMachine(stickyStateMachine);
        terminalView.setSizeListener((columns, rows) -> scheduleTerminalResize());
        terminalView.setTerminalInputEnabled(false);
        // W2-02 端到端链路（输入提交→写完成→pump→首帧呈现）：每次 renderScreen
        // 重建后的首帧经探针转给当前活跃会话；holder 侧 IoProbe 未设置时
        // reportPresent 零开销转发，不进采样。lambda 只隐式捕获 this，
        // holder 每次经字段 attachedHolder 现读，会话切换无需重接探针。
        terminalView.setPresentProbe(nanos -> {
            PersistentTerminalSessionPool.SessionHolder holder = attachedHolder;
            if (holder != null) holder.reportPresent(nanos);
        });
        terminalView.setModelPresentProbe(() -> {
            PersistentTerminalSessionPool.SessionHolder holder = attachedHolder;
            return holder != null && holder.isTracingPresentation();
        }, (model, nanos, snapshotVersion, snapshot, start, end) -> {
            PersistentTerminalSessionPool.SessionHolder holder = attachedHolder;
            if (holder != null && holder.getScreenModel() == model) {
                holder.reportModelPresent(nanos, snapshotVersion, snapshot, start, end);
            }
        });
        contentArea.addView(terminalView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        offlineCardView = buildOfflineCardView();
        ThemeApplier.setRole(offlineCardView, ThemeApplier.Role.PRESERVE);
        offlineCardView.setVisibility(View.GONE);
        contentArea.addView(offlineCardView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // The compact slot shares the keyboard dock; classic mode retains the floating overlay.
        floatingSessionChip = new SessionChip();
        ThemeApplier.setRole(floatingSessionChip, ThemeApplier.Role.PRESERVE);
        OeLegacyViewStyle.text(floatingSessionChip, OeTypeRole.Caption);
        floatingSessionChip.setSingleLine(true);
        floatingSessionChip.setEllipsize(TextUtils.TruncateAt.END);
        floatingSessionChip.setMaxWidth(dpToPx(180));
        floatingSessionChip.setGravity(Gravity.CENTER);
        floatingSessionChip.setPadding(dpToPx(10), dpToPx(4), dpToPx(10), dpToPx(4));
        applyChromeColors(TerminalChrome.resolve(this, themeStore.resolve(), themeStore));
        floatingSessionChip.setOnClickListener(v -> setDrawerOpen(!drawerOpening));
        floatingSessionChip.setFocusable(true);
        floatingSessionChip.setFocusableInTouchMode(false);
        ViewCompat.setAccessibilityDelegate(floatingSessionChip, new androidx.core.view.AccessibilityDelegateCompat() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    androidx.core.view.accessibility.AccessibilityNodeInfoCompat info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Button.class.getName());
                if (adjacentSession(-1) != null) info.addAction(
                        new androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                                R.id.terminal_previous_session, getString(R.string.terminal_previous_session)));
                if (adjacentSession(1) != null) info.addAction(
                        new androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                                R.id.terminal_next_session, getString(R.string.terminal_next_session)));
            }
            @Override public boolean performAccessibilityAction(View host, int action, Bundle args) {
                if (action == R.id.terminal_previous_session || action == R.id.terminal_next_session) {
                    TerminalSessionInstance target = adjacentSession(action == R.id.terminal_previous_session ? -1 : 1);
                    if (target == null) return false;
                    selectSession(target); return true;
                }
                return super.performAccessibilityAction(host, action, args);
            }
        });
        FrameLayout.LayoutParams chipLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        chipLp.topMargin = dpToPx(8);
        chipLp.rightMargin = dpToPx(8);
        contentArea.addView(floatingSessionChip, chipLp);
        final int minTouchTargetPx = dpToPx(48);
        floatingSessionChip.addOnLayoutChangeListener((v, left, top, right, bottom, ol, ot, or, ob) -> {
            android.graphics.Rect hitRect = new android.graphics.Rect();
            v.getHitRect(hitRect);
            int padX = Math.max(0, (minTouchTargetPx - hitRect.width() + 1) / 2);
            int padY = Math.max(0, (minTouchTargetPx - hitRect.height() + 1) / 2);
            hitRect.inset(-padX, -padY);
            if (v.getParent() == contentArea) {
                contentArea.setTouchDelegate(new android.view.TouchDelegate(hitRect, v));
            } // Dock chip has its own non-overlapping 48dp target.
        });

        rootLayout.addView(contentArea, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // 2. Mobile auxiliary key bar (floating dynamically above the soft keyboard)
        auxiliaryKeyBar = new MobileAuxiliaryKeyBar(this);
        auxiliaryKeyBar.setInputSink(inputSink);
        auxiliaryKeyBar.setStateMachine(stickyStateMachine);
        auxiliaryKeyBar.setTerminalView(terminalView);
        auxiliaryKeyBar.setCommandEntryAction(this::showCommandEntryDialog);
        auxiliaryKeyBar.setNewSessionAction(this::requestNewTerminal, this::canOpenTerminal);
        rootLayout.addView(auxiliaryKeyBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 3. Multi-terminal right slide-out drawer layout container
        multiManager = MultiTerminalSessionManager.getInstance();
        drawerLayout = new WorkspaceDrawer(this);
        // Session 19 (T-E): the drawer scrim follows the terminal background's RGB so a
        // light theme no longer dims through a hard-coded black veil; the alpha stays
        // the same 0x88 the platform default used, so contrast does not change.
        int drawerScrim = (themeStore.resolve().getTerminalBackground() & 0x00FFFFFF) | 0x88000000;
        drawerLayout.setScrimColor(drawerScrim);
        drawerLayout.addView(rootLayout, new DrawerLayout.LayoutParams(
                DrawerLayout.LayoutParams.MATCH_PARENT, DrawerLayout.LayoutParams.MATCH_PARENT));

        drawerPanel = new TerminalDrawerPanel(this, instanceId, new TerminalDrawerPanel.DrawerCallback() {
            @Override
            public void onDesktopModeRequested() {
                launchDesktopFromTerminal();
            }

            @Override
            public void onDesktopSetupRequested(ExecutionSession expected) {
                if (instanceId == null || expected == null || ExecutionSessionRegistry.get(instanceId) != expected) {
                    drawerPanel.refresh();
                    return;
                }
                drawerLayout.closeDrawer(GravityCompat.END);
                startActivity(io.github.nyzeep.orchestella.flutterbridge.WorkstationRoute
                        .guestFeatures(TerminalActivity.this, instanceId));
            }

            @Override
            public void onSessionSelected(TerminalSessionInstance targetSession) {
                selectSession(targetSession);
            }

            @Override
            public void onNewSessionRequested() {
                requestNewTerminal();
            }

            @Override
            public void onSessionRenamed(TerminalSessionInstance targetSession, String newTitle) {
                if (workspace != null && workspace.resolve(targetSession) != null
                        && targetSession.getInstanceId().equals(instanceId)
                        && multiManager.renameSession(instanceId, targetSession.getSessionId(), newTitle)) {
                    TerminalSessionInstance currentActive = multiManager.getActiveSession(instanceId);
                    updateSessionChip(currentActive);
                    if (drawerPanel != null) {
                        drawerPanel.refresh();
                    }
                }
            }

            @Override
            public void onSessionClosed(TerminalSessionInstance targetSession) {
                if (workspace == null || !targetSession.getInstanceId().equals(instanceId)) return;
                boolean selected = targetSession == multiManager.getActiveSession(instanceId);
                if (!workspace.closeTab(targetSession)) return;
                TerminalSessionInstance active = multiManager.getActiveSession(instanceId);
                if (selected) switchToSessionUi(active);
                else updateSessionChip(active);
                refreshNewTerminalAction();
                drawerPanel.refresh();
            }

            @Override
            public void onCloseDrawerRequested() {
                setDrawerOpen(false);
            }
        });

        // G-04：桌面入口的运行判定与实例详情页/主列表同源（ExecutionSessionRegistry），
        // 经 provider 注入保持抽屉与 Activity 的会话状态解耦。
        drawerPanel.setInstanceRunningProvider(() ->
                instanceId != null && ExecutionSessionRegistry.get(instanceId) != null);

        drawerSettingsButton = new Button(this);
        drawerSettingsButton.setText(R.string.terminal_drawer_advanced_settings);
        OeLegacyViewStyle.action(drawerSettingsButton, ButtonSize.COMPACT);
        drawerSettingsButton.setOnClickListener(v -> {
            drawerLayout.closeDrawer(GravityCompat.END, false);
            startActivity(WorkstationRoute.advanced(this, instanceId));
        });
        drawerPowerButton = new Button(this);
        drawerPowerButton.setText(R.string.console_btn_power);
        OeLegacyViewStyle.action(drawerPowerButton, ButtonSize.COMPACT);
        drawerPowerButton.setOnClickListener(v -> showInstancePowerMenu());
        LinearLayout drawerTopActions = TerminalDrawerPanel.actionRow(this, drawerSettingsButton, drawerPowerButton);
        LinearLayout.LayoutParams topActionsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        topActionsLp.bottomMargin = dpToPx(4);
        drawerPanel.addView(drawerTopActions, 0, topActionsLp);

        drawerFilesButton = new Button(this);
        drawerFilesButton.setText(R.string.terminal_files);
        drawerFilesButton.setContentDescription(getString(R.string.terminal_files_description));
        OeLegacyViewStyle.action(drawerFilesButton, ButtonSize.COMPACT);
        drawerFilesButton.setOnClickListener(v -> {
            drawerLayout.closeDrawer(GravityCompat.END, false);
            WindowCompat.getInsetsController(getWindow(), drawerFilesButton).hide(WindowInsetsCompat.Type.ime());
            fileExchange.show(ownerHolder, attachedHolder);
        });
        drawerPanel.setFilesAction(drawerFilesButton);

        railPinButton = new Button(this);
        chromeModeButton = new Button(this);
        for (Button button : new Button[]{railPinButton, chromeModeButton}) {
            OeLegacyViewStyle.action(button, ButtonSize.COMPACT);
            button.setFocusableInTouchMode(false);
        }
        drawerPanel.addView(TerminalDrawerPanel.actionRow(this, railPinButton, chromeModeButton));
        railPinButton.setOnClickListener(v -> {
            railPinned = !railPinned;
            applyRailPinColors();
            railPinButton.setText(railPinned ? R.string.terminal_rail_unpin : R.string.terminal_rail_pin);
            ViewCompat.requestApplyInsets(rootLayout);
            setDrawerOpen(false);
        });
        chromeModeButton.setOnClickListener(v -> {
            compactWorkspace = !compactWorkspace;
            getSharedPreferences("terminal_workspace", MODE_PRIVATE).edit().putBoolean("compact", compactWorkspace).apply();
            layoutWorkspaceChrome();
            setDrawerOpen(false);
        });
        int drawerTopPadding = drawerPanel.getPaddingTop();
        int drawerBottomPadding = drawerPanel.getPaddingBottom();
        int drawerRightPadding = drawerPanel.getPaddingRight();
        ViewCompat.setOnApplyWindowInsetsListener(drawerPanel, (view, insets) -> {
            Insets safeArea = insets.getInsets(WindowInsetsCompat.Type.navigationBars()
                    | WindowInsetsCompat.Type.statusBars() | WindowInsetsCompat.Type.displayCutout()
                    | WindowInsetsCompat.Type.ime());
            view.setPadding(view.getPaddingLeft(), drawerTopPadding + safeArea.top,
                    drawerRightPadding + safeArea.right, drawerBottomPadding + safeArea.bottom);
            return insets;
        });
        refreshDrawerPower();
        drawerLayout.addDrawerListener(new DrawerLayout.SimpleDrawerListener() {
            @Override
            public void onDrawerClosed(View drawerView) {
                drawerOpening = false;
                drawerLayout.closing = false;
                drawerPanel.cancelPendingClose();
                if (compactWorkspace) drawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, GravityCompat.END);
            }

            private float previousOffset;
            private int state;
            @Override public void onDrawerStateChanged(int newState) { state = newState; }
            @Override public void onDrawerSlide(View drawerView, float offset) {
                if (compactWorkspace && state == DrawerLayout.STATE_SETTLING && offset != previousOffset) {
                    drawerLayout.closing = offset < previousOffset && offset > 0;
                }
                previousOffset = offset;
                if (offset == 0f) drawerPanel.cancelPendingClose();
            }

            @Override
            public void onDrawerOpened(View drawerView) {
                drawerOpening = true;
                drawerLayout.closing = false;
                refreshNewTerminalAction();
                refreshDrawerPower();
                refreshLiveRuntimeIdentity();
            }
        });

        DrawerLayout.LayoutParams drawerLp = new DrawerLayout.LayoutParams(
                DrawerLayout.LayoutParams.WRAP_CONTENT,
                DrawerLayout.LayoutParams.MATCH_PARENT,
                GravityCompat.END);
        drawerPanel.wrapControlsForShortWindows();
        drawerLayout.addView(drawerPanel, drawerLp);
        layoutWorkspaceChrome();

        setContentView(drawerLayout);

        // WindowInsets handling: Edge-to-Edge status bar padding on rootLayout, while IME and
        // navigation bar bottom insets dock auxiliaryKeyBar unless landscape+IME would crush
        // the terminal viewport below a usable minimum height.
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout, (v, insets) -> {
            Insets statusBarAndCutoutInsets = insets.getInsets(
                    WindowInsetsCompat.Type.statusBars() | WindowInsetsCompat.Type.displayCutout());
            Insets navBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars());
            Insets imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime());
            int leftInset = Math.max(statusBarAndCutoutInsets.left, navBars.left);
            int rightInset = Math.max(statusBarAndCutoutInsets.right, navBars.right);
            int targetBottomPadding = MobileAuxiliaryKeyBar.calculateTargetBottomPadding(
                    imeInsets.bottom, navBars.bottom);
            int displayHeight = getResources().getDisplayMetrics().heightPixels;
            int availableRootHeight = v.getHeight() > 0 ? v.getHeight() : displayHeight;
            boolean collapseAuxBar = shouldCollapseAuxiliaryBarForViewport(
                    availableRootHeight,
                    statusBarAndCutoutInsets.top,
                    imeInsets.bottom,
                    dpToPx(64),
                    dpToPx(96));
            boolean terminalActive = terminalView != null && terminalView.getVisibility() == View.VISIBLE;
            int safeHeight = availableRootHeight - statusBarAndCutoutInsets.top - targetBottomPadding;
            int measuredWidth = v.getWidth() > 0 ? v.getWidth() : getResources().getDisplayMetrics().widthPixels;
            if (compactWorkspace) updateDockForSafeViewport(terminalActive, safeHeight, measuredWidth-leftInset-rightInset);
            boolean showAuxBar = showWorkspaceRail(terminalActive, insets.isVisible(WindowInsetsCompat.Type.ime()),
                    railPinned, collapseAuxBar || (compactWorkspace && dockPlacement != DockPlacement.BOTTOM), compactWorkspace);
            int keyHeight = getResources().getDimensionPixelSize(R.dimen.oe_btn_h_secondary);
            auxiliaryKeyBar.setExpansionAvailable(showAuxBar && safeHeight >= 2 * keyHeight + dpToPx(96));
            auxiliaryKeyBar.setVisibility(showAuxBar ? View.VISIBLE : View.GONE);
            if (compactWorkspace && dockPlacement == DockPlacement.BOTTOM) {
                sizeSessionChip(measuredWidth - leftInset - rightInset, showAuxBar);
            }
            v.setPadding(leftInset, statusBarAndCutoutInsets.top, rightInset,
                    compactWorkspace || !showAuxBar ? targetBottomPadding : 0);
            if (showAuxBar) {
                auxiliaryKeyBar.setPadding(
                        auxiliaryKeyBar.getPaddingLeft(),
                        auxiliaryKeyBar.getPaddingTop(),
                        auxiliaryKeyBar.getPaddingRight(),
                        compactWorkspace ? 0 : targetBottomPadding);
            }
            if (terminalView != null) terminalView.scrollToBottomIfFollowing();
            return insets;
        });

        applyAppearance();

        if (directLaunchResolutionRequired) {
            startDirectLaunchResolution();
        } else {
            showInstancePickerIfNeeded();
            reconcileAndConnect();
            handleCommandExtra(getIntent());
        }
    }

    /**
     * Session-18 W-C.3: a direct launch with several stored instances asks
     * instead of guessing. Relaunching with an explicit instanceId keeps the
     * normal binding path untouched (single source of truth stays onCreate).
     */
    private void showInstancePickerIfNeeded() {
        if (pendingInstancePicker == null) return;
        java.util.List<InstanceLifecycle.Instance> candidates = pendingInstancePicker;
        pendingInstancePicker = null;
        String[] labels = new String[candidates.size()];
        for (int index = 0; index < candidates.size(); index++) {
            InstanceLifecycle.Instance candidate = candidates.get(index);
            labels[index] = candidate.hostname() + "  (" + candidate.id() + ")";
        }
        OeDialogs.choose(this, "选择要打开的实例", labels, which -> {
            Intent self = new Intent(this, TerminalActivity.class)
                    .putExtra("instanceId", candidates.get(which).id());
            startActivity(self);
            finish();
        });
    }

    /**
     * G-10：直启解析的后台化装配。store 读取绑定专用 executor（沿用既有
     * single-thread daemon executor 模式），结果经 UI Handler 回主线程 bind；
     * 终态分发与 pre-G-10 同步路径逐项对齐（单实例绑定 / 多实例选择器 /
     * 零实例与读失败回落占位卡），指令 extra 的 consume-once 语义延后到 bind 阶段。
     */
    private void startDirectLaunchResolution() {
        directLaunchCoordinator = new TerminalDirectLaunchCoordinator<>(
                () -> new InstanceLifecycle.FileStore(
                        getFilesDir().toPath().resolve("instances")).list(),
                InstanceLifecycle.Instance::id,
                directLaunchExecutor::execute,
                // Destroyed/finishing hosts drop the delivery instead of binding a dead activity.
                task -> { if (!isDestroyed() && !isFinishing()) ui.post(task); },
                new TerminalDirectLaunchCoordinator.Callbacks<InstanceLifecycle.Instance>() {
                    @Override
                    public void onResolving() {
                        showResolvingPlaceholder();
                    }

                    @Override
                    public void onSingleInstance(String resolvedId) {
                        instanceId = resolvedId;
                        session = ExecutionSessionRegistry.get(instanceId);
                        if (drawerPanel != null) drawerPanel.setInstanceId(instanceId);
                        resumeBindAfterResolution();
                    }

                    @Override
                    public void onPicker(java.util.List<InstanceLifecycle.Instance> candidates) {
                        pendingInstancePicker = candidates;
                        // Same pre-G-10 order: ask first, then reconcile renders behind the dialog.
                        showInstancePickerIfNeeded();
                        resumeBindAfterResolution();
                    }

                    @Override
                    public void onNoInstance() {
                        // instanceId stays null: the same missing-instance card as before.
                        resumeBindAfterResolution();
                    }

                    @Override
                    public void onStoreError() {
                        // Same fall-through as the pre-G-10 catch: no guess, placeholder card.
                        resumeBindAfterResolution();
                    }
                });
        directLaunchCoordinator.start();
    }

    /**
     * 解析终态后的统一 bind：先还原 pre-G-10 的 reconcile 前卡片状态（GONE，
     * 终态渲染由 reconcile 决定；其外层 catch 异常时回落终端追加，同旧路径），
     * 再走既有 reconcileAndConnect 与指令 extra 消费（consume-once 时序延后，
     * 与旧「onCreate 尾部消费」等价）。
     */
    private void resumeBindAfterResolution() {
        if (offlineCardView != null) offlineCardView.setVisibility(View.GONE);
        reconcileAndConnect();
        handleCommandExtra(getIntent());
    }

    /** G-10：直启后台解析期间的过渡占位卡（占位卡族同款；结果回来由 reconcile 覆盖渲染）。 */
    private void showResolvingPlaceholder() {
        showTerminalPlaceholder("正在解析实例", "正在读取本地实例列表…");
    }

    /**
     * W2-02: idempotent {@link android.view.WindowManager.LayoutParams#FLAG_KEEP_SCREEN_ON}
     * application; the preference change listener replays {@code applyAppearance()},
     * so both mount and removal run through this one static entry point.
     */
    static void applyTerminalKeepScreenOn(android.view.Window window, boolean enabled) {
        if (enabled) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void applyAppearance() {
        try {
            ThemeStore store = themeStore != null ? themeStore : new ThemeStore(this);
            AppTheme theme = store.resolve();
            TerminalChrome chrome = TerminalChrome.resolve(this, theme, store);
            int[] ansi = new int[theme.getAnsi().size()];
            for (int i = 0; i < ansi.length; i++) {
                ansi[i] = theme.getAnsi().get(i);
            }
            DraculaPalette.setPaletteOverride(
                    ansi, theme.getTerminalForeground(), theme.getTerminalBackground());
            rootLayout.setBackgroundColor(theme.getTerminalBackground());
            ThemeApplier.bind(this);
            // W2-02：屏幕常亮为幂等窗口 flag（重复 add/clear 不产生副作用），
            // 偏好变化经 appearanceListener 重放 applyAppearance，无需独立监听器。
            applyTerminalKeepScreenOn(getWindow(),
                    settingsManager != null && settingsManager.isTerminalKeepScreenOn());
            if (terminalView != null) {
                Integer promptAccent = store.terminalPromptAccent();
                terminalView.applyTheme(theme,
                        store.terminalFontSizeSp(),
                        store.terminalLetterSpacingEm(),
                        store.terminalLineSpacingPx(), chrome,
                        promptAccent != null ? promptAccent : theme.getAccent());
                terminalView.setCursorBlinkEnabled(settingsManager == null || settingsManager.isTerminalCursorBlinkEnabled());
                terminalView.setBellFeedbackEnabled(
                        settingsManager == null || settingsManager.isTerminalBellHapticEnabled(),
                        settingsManager == null || settingsManager.isTerminalBellFlashEnabled());
                // 产品会话使用 SettingsManager 的默认值和用户偏好。
                terminalView.setCanvasRenderingEnabled(settingsManager == null || settingsManager.isTerminalCanvasRendererEnabled());
                applyTerminalBackground(store, theme);
            }
            applyChromeColors(chrome);
            if (auxiliaryKeyBar != null) auxiliaryKeyBar.applyTheme(theme, chrome);
            if (drawerPanel != null) drawerPanel.applyTheme(theme, chrome);
        } catch (Exception e) {
            android.util.Log.w("TerminalActivity", "appearance apply failed", e);
        }
    }

    /** Repaints the session header, drawer handle and offline card with the active theme. */
    private void applyChromeColors(TerminalChrome chrome) {
        terminalChrome = chrome;
        Oe3ColorTokens colors = chrome.getColors();
        float pillRadius = getResources().getDimension(R.dimen.oe_btn_pill_radius);
        if (floatingSessionChip != null) {
            if (sessionRuntimeIdentity == null) {
                floatingSessionChip.setTextColor(colors.getOnSurface());
                floatingSessionChip.setBackground(chrome.surface(colors.getSurfaceRaised(), pillRadius, colors.getOnSurface()));
            } else {
                Oe3RuntimeIdentityView.bind(floatingSessionChip, sessionRuntimeIdentity,
                        floatingSessionChip.getText().toString(), chrome);
            }
        }
        if (offlineCardView != null) offlineCardView.setBackgroundColor(colors.getBackground());
        if (offlineCardSurface != null) {
            Integer preference = themeStore.cornerRadiusDpOrNull();
            float cardRadius = preference == null ? getResources().getDimension(R.dimen.oe_corner_card) : dpToPx(preference);
            int fill = SurfaceOpacity.INSTANCE.resolveSurfaceColor(
                    colors.getSurface(), colors.getBackground(), colors.getOnSurface(),
                    chrome.getOpacity(), false);
            offlineCardSurface.setBackground(chrome.surface(fill, cardRadius, colors.getOnSurface()));
        }
        if (tvOfflineTitle != null) tvOfflineTitle.setTextColor(colors.getOnSurface());
        if (tvOfflineMessage != null) tvOfflineMessage.setTextColor(colors.getOnSurfaceVariant());
        if (btnOfflineAction != null) {
            OeLegacyViewStyle.terminalAction(btnOfflineAction, chrome,
                    colors.getPrimary(), colors.getOnPrimary(), 0, ButtonSize.STANDARD);
        }
        if (btnOfflineBack != null) {
            OeLegacyViewStyle.terminalAction(btnOfflineBack, chrome,
                    colors.getSurfaceHigh(), colors.getOnSurface(), 0, ButtonSize.STANDARD);
        }
        if (drawerSettingsButton != null) {
            OeLegacyViewStyle.terminalAction(drawerSettingsButton, chrome,
                    colors.getSurfaceRaised(), colors.getOnSurface(), R.drawable.ic_sym_settings);
        }
        if (drawerPowerButton != null) {
            OeLegacyViewStyle.terminalAction(drawerPowerButton, chrome,
                    colors.getSurfaceRaised(), colors.getOnSurface(), R.drawable.ic_sym_power_settings_new);
        }
        if (drawerFilesButton != null) {
            OeLegacyViewStyle.terminalAction(drawerFilesButton, chrome,
                    colors.getSurfaceRaised(), colors.getOnSurface(), R.drawable.ic_sym_storage);
        }
        if (railPinButton != null) applyRailPinColors();
        if (chromeModeButton != null) {
            OeLegacyViewStyle.terminalAction(chromeModeButton, chrome,
                    colors.getSurface(), colors.getOnSurface(), R.drawable.ic_sym_tune);
        }
        if (sideSessionButton != null) {
            OeLegacyViewStyle.terminalAction(sideSessionButton, chrome,
                    colors.getSurfaceHigh(), colors.getOnSurface());
        }
    }

    private void applyRailPinColors() {
        Oe3ColorTokens colors = terminalChrome.getColors();
        railPinButton.setSelected(railPinned);
        OeLegacyViewStyle.terminalAction(railPinButton, terminalChrome,
                railPinned ? colors.getPrimary() : colors.getSurface(),
                railPinned ? colors.getOnPrimary() : colors.getOnSurface(), R.drawable.ic_sym_pin);
    }

    /** A terminal-specific pick wins, otherwise inherit the studio wallpaper without copying either preference. */
    static String terminalWallpaper(ThemeStore store) {
        return store.resolvedTerminalWallpaperUri();
    }

    private void applyTerminalBackground(ThemeStore store, AppTheme theme) {
        if (terminalView == null) return;
        int scrim = store.terminalScrimArgb(theme);
        terminalView.setTerminalScrimColor(scrim);
        String uri = terminalWallpaper(store);
        if (uri == null) {
            terminalBgUri = null;
            terminalBgGeneration++;
            terminalView.clearTerminalBackgroundImage(theme.getTerminalBackground());
            return;
        }
        if (uri.equals(terminalBgUri)) return; // One decode per selection; revoked access does not retry in a loop.
        terminalBgUri = uri;
        int generation = ++terminalBgGeneration;
        android.graphics.Point target = terminalBackgroundTargetSize();
        terminalBgExecutor.execute(() -> {
            android.graphics.Bitmap bitmap = decodeTerminalBackground(uri, target.x, target.y);
            if (ui != null) ui.post(() -> {
                if (generation != terminalBgGeneration || isDestroyed() || terminalView == null) return;
                if (bitmap != null) {
                    // The scrim may have changed while the same image was decoding.
                    terminalView.setTerminalBackgroundImage(bitmap, store.terminalScrimArgb(store.resolve()));
                } else {
                    // Keep the saved choice; fall back to the solid terminal color until it works again.
                    terminalView.clearTerminalBackgroundImage(store.resolve().getTerminalBackground());
                }
            });
        });
    }

    /** Downsample target: twice the terminal view size (screen estimate before first layout), capped at 2048px. */
    private android.graphics.Point terminalBackgroundTargetSize() {
        android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
        int width = terminalView != null && terminalView.getWidth() > 0
                ? terminalView.getWidth() * 2 : (int) (metrics.widthPixels * 1.5f);
        int height = terminalView != null && terminalView.getHeight() > 0
                ? terminalView.getHeight() * 2 : (int) (metrics.heightPixels * 1.5f);
        return new android.graphics.Point(Math.min(width, 2048), Math.min(height, 2048));
    }

    private android.graphics.Bitmap decodeTerminalBackground(String uriText, int targetWidth, int targetHeight) {
        try {
            android.net.Uri uri = android.net.Uri.parse(uriText);
            android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                android.graphics.BitmapFactory.decodeStream(in, null, bounds);
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while (bounds.outWidth / sample > targetWidth || bounds.outHeight / sample > targetHeight) sample *= 2;
            android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
            options.inSampleSize = sample;
            android.graphics.Bitmap decoded;
            try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                decoded = android.graphics.BitmapFactory.decodeStream(in, null, options);
            }
            if (decoded != null) {
                android.util.Log.i("TerminalBg", "decoded sampled=" + sample
                        + " src=" + bounds.outWidth + "x" + bounds.outHeight
                        + " dst=" + decoded.getWidth() + "x" + decoded.getHeight()
                        + " bytes=~" + decoded.getAllocationByteCount());
            }
            return decoded;
        } catch (SecurityException | java.io.FileNotFoundException e) {
            return null; // Revoked access falls back to the solid color without deleting the saved choice.
        } catch (Exception e) {
            return null;
        }
    }

    private BridgeConnector.Events eventsForBridge(ExecutionSession target,
            io.github.nyzeep.orchestella.runtime.contract.BridgeClient expectedClient) {
        final int foreground = foregroundGeneration;
        final int binding = bindingGeneration;
        final String selectedInstance = instanceId;
        return new BridgeConnector.Events() {
            @Override
            public void onReady() {
                if (ui != null) ui.post(() -> {
                    if (session != target || activeBridgeClient != expectedClient || target.bridgeClient() != expectedClient
                            || foreground != foregroundGeneration || binding != bindingGeneration
                            || !foregroundActive || isDestroyed()) return;
                    GuestFeatureSelections.startSelected(TerminalActivity.this, selectedInstance, expectedClient,
                            () -> session == target && activeBridgeClient == expectedClient
                                    && target.bridgeClient() == expectedClient && foregroundActive && !isDestroyed()
                                    && foreground == foregroundGeneration && binding == bindingGeneration);
                    bridgeStatus = "";
                    updateSessionChip(multiManager.getActiveSession(instanceId));
                    scheduleTerminalResize();
                });
            }

            @Override
            public void onPong() {
                // Keep protocol diagnostics outside the guest's screen/cursor state.
            }

            @Override
            public void onResize(int columns, int rows) {
                // A resize acknowledgement must not overwrite the guest's terminal grid.
            }

            @Override
            public void onNotification(String title, String message) {
                // AndroidNotificationAdapter owns this user-visible notification.
            }

            @Override
            public void onOpenUrl(String url) {
                // AndroidUrlOpenerAdapter owns this user-visible action.
            }
        };
    }

    @Override
    protected void onStart() {
        super.onStart();
        foregroundActive = true;
        foregroundGeneration++;
        ServerLeaseRegistry.getInstance().enterInteractiveUi(interactiveUiToken);
        if (themeStore != null) themeStore.addOnThemeChangeListener(appearanceListener);
        if (settingsManager != null) settingsManager.addOnSettingsChangeListener(appearanceListener);
        applyAppearance();
        reconcileAndConnect();
        recoverControlOnForeground();
    }

    static boolean showWorkspaceRail(boolean active, boolean ime, boolean pinned, boolean crowded, boolean compact) {
        return active && !crowded && (!compact || ime || pinned);
    }

    /** Reserve four modifiers/keys and More, or the five category targets.
     * A short session title avoids a clipped engine label on phone keyboards.
     * The full runtime identity stays in TalkBack, the drawer and the idle chip. */
    private void sizeSessionChip(int width, boolean withKeys) {
        int target = getResources().getDimensionPixelSize(R.dimen.oe_btn_h_secondary);
        int gap = getResources().getDimensionPixelSize(R.dimen.oe_space_xs);
        int rail = 5 * (target + gap) + 2 * gap;
        int limit = withKeys ? Math.max(dpToPx(48), Math.min(dpToPx(180), width - rail)) : dpToPx(180);
        boolean shortTitle = withKeys && limit < dpToPx(180);
        if (floatingSessionChip.getMaxWidth() == limit && shortSessionTitle == shortTitle) return;
        shortSessionTitle = shortTitle;
        floatingSessionChip.setMaxWidth(limit);
        updateSessionChip(multiManager == null || instanceId == null
                ? null : multiManager.getActiveSession(instanceId));
    }

    private void layoutWorkspaceChrome() {
        if (workspaceDock == null) {
            workspaceDock = new LinearLayout(this);
            workspaceDock.setOrientation(LinearLayout.HORIZONTAL);
            workspaceDock.setBaselineAligned(false);
            workspaceDock.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            sideSessionButton = new Button(this);
            OeLegacyViewStyle.action(sideSessionButton, ButtonSize.COMPACT);
            sideSessionButton.setText("≡");
            sideSessionButton.setFocusableInTouchMode(false);
            sideSessionButton.setOnClickListener(v -> setDrawerOpen(!drawerOpening));
            workspaceDock.addOnLayoutChangeListener((view,l,t,r,b,ol,ot,oright,ob) -> {
                if (r - l != oright - ol && r > l && compactWorkspace && dockPlacement == DockPlacement.BOTTOM) {
                    sizeSessionChip(r - l, auxiliaryKeyBar.getVisibility() == View.VISIBLE);
                }
            });
        }
        if (tinyWindowAction != View.NO_ID) {
            ViewCompat.removeAccessibilityAction(terminalView, tinyWindowAction);
            tinyWindowAction = View.NO_ID;
        }
        dockPlacement = null;
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        contentArea.setLayoutParams(new LinearLayout.LayoutParams(-1,0,1f));
        workspaceDock.setVisibility(View.VISIBLE);
        for (View view : new View[]{floatingSessionChip, auxiliaryKeyBar, sideSessionButton, workspaceDock}) {
            if (view.getParent() instanceof android.view.ViewGroup parent) parent.removeView(view);
        }
        contentArea.setTouchDelegate(null);
        auxiliaryKeyBar.setWorkspaceRailEnabled(compactWorkspace);
        auxiliaryKeyBar.setPadding(0, 0, 0, 0);
        shortSessionTitle = false;
        floatingSessionChip.setMaxWidth(dpToPx(180));
        floatingSessionChip.setMinHeight(compactWorkspace ? dpToPx(48) : 0);
        floatingSessionChip.setMinWidth(compactWorkspace ? dpToPx(48) : 0);
        if (compactWorkspace) {
            // Rightmost safe-area slot, outside the VT grid. Never covers the prompt or cursor.
            workspaceDock.addView(auxiliaryKeyBar, new LinearLayout.LayoutParams(0, -2, 1f));
            LinearLayout.LayoutParams chipDockLp = new LinearLayout.LayoutParams(-2, -2);
            chipDockLp.setMarginStart(dpToPx(2));
            chipDockLp.setMarginEnd(dpToPx(6));
            workspaceDock.addView(floatingSessionChip, chipDockLp);
            sideSessionButton.setVisibility(View.GONE);
            workspaceDock.addView(sideSessionButton, new LinearLayout.LayoutParams(dpToPx(48),dpToPx(48)));
            rootLayout.addView(workspaceDock, new LinearLayout.LayoutParams(-1, -2));
            floatingSessionChip.setAlpha(1f);
        } else {
            FrameLayout.LayoutParams chip = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
            chip.topMargin = dpToPx(8); chip.setMarginEnd(dpToPx(8));
            contentArea.addView(floatingSessionChip, chip);
            rootLayout.addView(auxiliaryKeyBar, new LinearLayout.LayoutParams(-1, -2));
        }
        railPinButton.setVisibility(compactWorkspace ? View.VISIBLE : View.GONE);
        railPinButton.setText(railPinned ? R.string.terminal_rail_unpin : R.string.terminal_rail_pin);
        chromeModeButton.setText(compactWorkspace ? R.string.terminal_workspace_classic : R.string.terminal_workspace_modern);
        drawerPanel.setWorkspaceChrome(compactWorkspace);
        drawerLayout.setDrawerLockMode(compactWorkspace && !drawerOpening ? DrawerLayout.LOCK_MODE_LOCKED_CLOSED
                : DrawerLayout.LOCK_MODE_UNLOCKED, GravityCompat.END);
        updateSessionChip(multiManager == null || instanceId == null ? null : multiManager.getActiveSession(instanceId));
        ViewCompat.requestApplyInsets(rootLayout);
    }

    /** Reflow only across geometry boundaries; the body keeps every safe pixel of height in
     * a compressed window. If even a side target cannot fit, the system Menu key, accessibility
     * action and dismissing the IME remain available. Do not invent a sub-48dp touch target. */
    private void updateDockForSafeViewport(boolean active, int safeHeight, int safeWidth) {
        DockPlacement next = safeHeight >= dpToPx(144) ? DockPlacement.BOTTOM
                : safeHeight >= dpToPx(48) && safeWidth >= dpToPx(96) ? DockPlacement.SIDE : DockPlacement.INPUT_ONLY;
        if (next != dockPlacement) {
            dockPlacement = next;
            boolean side = next == DockPlacement.SIDE;
            rootLayout.setOrientation(side ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            contentArea.setLayoutParams(side ? new LinearLayout.LayoutParams(0,-1,1f)
                    : new LinearLayout.LayoutParams(-1,0,1f));
            workspaceDock.setLayoutParams(side ? new LinearLayout.LayoutParams(dpToPx(48),-1)
                    : new LinearLayout.LayoutParams(-1,-2));
            workspaceDock.setGravity(side ? Gravity.TOP | Gravity.END : Gravity.END | Gravity.CENTER_VERTICAL);
        }
        workspaceDock.setVisibility(active && next != DockPlacement.INPUT_ONLY ? View.VISIBLE : View.GONE);
        sideSessionButton.setVisibility(active && next == DockPlacement.SIDE ? View.VISIBLE : View.GONE);
        floatingSessionChip.setVisibility(active && next == DockPlacement.BOTTOM ? View.VISIBLE : View.GONE);
        boolean needAction = active && next == DockPlacement.INPUT_ONLY;
        if (needAction && tinyWindowAction == View.NO_ID) {
            tinyWindowAction = ViewCompat.addAccessibilityAction(terminalView, getString(R.string.terminal_tiny_open),
                    (view,args) -> { openFromTinyWindow(); return true; });
        } else if (!needAction && tinyWindowAction != View.NO_ID) {
            ViewCompat.removeAccessibilityAction(terminalView,tinyWindowAction);
            tinyWindowAction = View.NO_ID;
        }
    }

    private void openFromTinyWindow() {
        // Only this explicit menu action dismisses IME. Resizing the window never dismisses it here.
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null && terminalView.getWindowToken() != null) imm.hideSoftInputFromWindow(terminalView.getWindowToken(),0);
        setDrawerOpen(true);
    }

    @Override public boolean onKeyUp(int keyCode, android.view.KeyEvent event) {
        if (keyCode == android.view.KeyEvent.KEYCODE_MENU && compactWorkspace
                && dockPlacement == DockPlacement.INPUT_ONLY && terminalView.getVisibility() == View.VISIBLE
                && !event.isCanceled() && event.hasNoModifiers()) {
            openFromTinyWindow();
            return true;
        }
        return super.onKeyUp(keyCode,event);
    }

    /** A named native click target: touch, keyboard and accessibility all enter performClick. */
    private final class SessionChip extends androidx.appcompat.widget.AppCompatTextView {
        SessionChip() { super(TerminalActivity.this); }
        @Override public boolean performClick() { return super.performClick(); }
        private float x, y;
        private boolean tracking;
        @Override public boolean onTouchEvent(android.view.MotionEvent e) {
            if (!compactWorkspace) return super.onTouchEvent(e);
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    x = e.getX(); y = e.getY(); tracking = true; setPressed(true); return true;
                case android.view.MotionEvent.ACTION_UP:
                    setPressed(false);
                    if (!tracking) return true;
                    tracking = false;
                    float dx = e.getX() - x, dy = e.getY() - y;
                    int slop = android.view.ViewConfiguration.get(TerminalActivity.this).getScaledTouchSlop();
                    if (Math.abs(dx) > 2 * slop && Math.abs(dx) > Math.abs(dy)) {
                        int direction = dx < 0 ? 1 : -1;
                        selectAdjacent(getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? -direction : direction);
                    } else if (Math.max(Math.abs(dx), Math.abs(dy)) <= slop) performClick();
                    return true;
                case android.view.MotionEvent.ACTION_POINTER_DOWN:
                case android.view.MotionEvent.ACTION_CANCEL:
                    tracking = false; setPressed(false); return true;
                default: return true;
            }
        }
    }

    /** During close the revealed workspace handles new touches immediately. A gesture already
     * owned by the drawer, or starting on the visible panel, still belongs to DrawerLayout. */
    static final class WorkspaceDrawer extends DrawerLayout {
        boolean closing;
        private boolean passThrough;
        WorkspaceDrawer(android.content.Context context) { super(context); }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            // This activity survives rotations. Size against the current window
            // before DrawerLayout calculates the END edge, including split view.
            if (getChildCount() == 2 && MeasureSpec.getMode(widthSpec) == MeasureSpec.EXACTLY) {
                int width = MeasureSpec.getSize(widthSpec);
                int cap = Math.round(300 * getResources().getDisplayMetrics().density);
                getChildAt(1).getLayoutParams().width = Math.min(cap, (int) (width * 0.82f));
            }
            super.onMeasure(widthSpec, heightSpec);
        }

        @Override public boolean dispatchTouchEvent(android.view.MotionEvent event) {
            int action = event.getActionMasked();
            if (action == android.view.MotionEvent.ACTION_DOWN) {
                passThrough = false;
                if (closing && getChildCount() == 2) {
                    View panel = getChildAt(1);
                    float x = event.getX(), y = event.getY();
                    passThrough = x < panel.getLeft() || x >= panel.getRight()
                            || y < panel.getTop() || y >= panel.getBottom();
                }
            }
            if (!passThrough) return super.dispatchTouchEvent(event);
            View workspace = getChildAt(0);
            android.view.MotionEvent local = android.view.MotionEvent.obtain(event);
            try {
                local.offsetLocation(-workspace.getLeft(), -workspace.getTop());
                return workspace.dispatchTouchEvent(local);
            } finally {
                local.recycle();
                if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) {
                    passThrough = false;
                }
            }
        }
    }

    private void setDrawerOpen(boolean open) {
        if (drawerLayout == null) return;
        drawerOpening = open;
        drawerLayout.closing = !open && compactWorkspace && drawerLayout.isDrawerVisible(GravityCompat.END);
        boolean animate = !io.github.nyzeep.orchestella.ui.oe3.motion.Oe3MotionSystem.INSTANCE.isReducedMotion(this);
        if (open) {
            drawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED, GravityCompat.END);
            refreshLiveRuntimeIdentity();
            refreshNewTerminalAction();
            drawerPanel.refresh();
            drawerLayout.openDrawer(GravityCompat.END, animate);
        } else {
            drawerPanel.cancelPendingClose();
            drawerLayout.closeDrawer(GravityCompat.END, animate);
        }
    }

    private TerminalSessionInstance adjacentSession(int delta) {
        if (!compactWorkspace || multiManager == null || instanceId == null) return null;
        var list = multiManager.listSessions(instanceId);
        int from = list.indexOf(multiManager.getActiveSession(instanceId));
        int to = from + delta;
        return from >= 0 && to >= 0 && to < list.size() ? list.get(to) : null;
    }

    private void selectAdjacent(int delta) {
        TerminalSessionInstance target = adjacentSession(delta);
        if (target != null) selectSession(target);
    }

    private void selectSession(TerminalSessionInstance target) {
        if (workspace == null || workspace.resolve(target) == null
                || !target.getInstanceId().equals(instanceId)
                || !multiManager.switchActiveSession(instanceId, target.getSessionId())) return;
        switchToSessionUi(target);
        setDrawerOpen(false);
    }

    private boolean canOpenTerminal() {
        return attachedHolder != null && !openingTerminal && workspace != null && workspace.canOpen();
    }

    private void refreshNewTerminalAction() {
        TerminalPtyHub current = attachedHolder == null || session == null ? null : session.secondaryTerminals();
        if (observedHub != current) {
            if (observedHub != null) observedHub.stopObservingAvailability(onHubChange);
            observedHub = current;
            if (current != null) current.observeAvailability(onHubChange);
        }
        if (drawerPanel != null) drawerPanel.setNewTerminalAvailable(canOpenTerminal(), openingTerminal);
        if (auxiliaryKeyBar != null) auxiliaryKeyBar.refreshNewSessionAction();
    }

    private void requestNewTerminal() {
        if (!canOpenTerminal() || !foregroundActive || terminalBgExecutor.isShutdown()) return;
        final TerminalWorkspace requested = workspace;
        final TerminalPtyHub hub = session.secondaryTerminals();
        final int generation = bindingGeneration;
        final int columns = terminalView.getTerminalColumns();
        final int rows = terminalView.getTerminalRows();
        openingTerminal = true;
        refreshNewTerminalAction();
        terminalBgExecutor.execute(() -> {
            ExecutionSession opened = null;
            try {
                if (hub != null) opened = hub.open(columns, rows);
            } catch (java.io.IOException unavailable) {
                // The original terminal and its pending input remain untouched.
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
            final ExecutionSession result = opened;
            boolean posted = ui.post(() -> {
                openingTerminal = false;
                if (isFinishing() || isDestroyed() || !foregroundActive
                        || generation != bindingGeneration || workspace != requested) {
                    if (result != null) result.close();
                    if (!isDestroyed()) refreshNewTerminalAction();
                    return;
                }
                TerminalSessionInstance next = requested.adopt(result);
                if (next != null) {
                    switchToSessionUi(next);
                    setDrawerOpen(false);
                }
                refreshNewTerminalAction();
                android.widget.Toast.makeText(this, next == null ? R.string.terminal_session_unavailable
                        : R.string.terminal_new_session_toast, android.widget.Toast.LENGTH_SHORT).show();
            });
            if (!posted && result != null) result.close();
        });
    }

    static boolean shouldCollapseAuxiliaryBarForViewport(
            int rootHeightPx,
            int topInsetPx,
            int imeBottomPx,
            int auxBarHeightPx,
            int minTerminalHeightPx) {
        if (imeBottomPx <= 0 || rootHeightPx <= 0) {
            return false;
        }
        int remainingWithAux = rootHeightPx - Math.max(0, topInsetPx) - imeBottomPx - Math.max(0, auxBarHeightPx);
        return remainingWithAux < Math.max(0, minTerminalHeightPx);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
                && newConfig.screenHeightDp > 0
                && newConfig.screenHeightDp < 480
                && terminalView != null) {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null && terminalView.getWindowToken() != null) {
                imm.hideSoftInputFromWindow(terminalView.getWindowToken(), 0);
            }
        }
        if (drawerLayout != null) ViewCompat.requestApplyInsets(drawerLayout);
        scheduleTerminalResize();
    }

    @Override
    protected void onResume() {
        super.onResume();
        terminalResumed = true;
        if (terminalView != null) terminalView.setEditorForeground(true);
        refreshLiveRuntimeIdentity();
        if (terminalView != null) terminalView.setBellForeground(attachedHolder != null);
        if (terminalView != null && terminalView.getVisibility() == View.VISIBLE) {
            terminalView.post(() -> {
                if (!terminalResumed || !terminalConnected || drawerOpening
                        || terminalView.getVisibility() != View.VISIBLE) return;
                terminalView.scrollToBottomIfFollowing();
                terminalView.requestTerminalFocus();
                // Getty may reset winsize after the early bridge handshake. Reassert
                // the current viewport on every foreground entry, even if it is unchanged.
                scheduleTerminalResize();
            });
        }
    }

    @Override
    protected void onPause() {
        terminalResumed = false;
        if (terminalView != null) terminalView.setEditorForeground(false);
        if (drawerPanel != null) drawerPanel.cancelPendingClose();
        if (terminalView != null) terminalView.setBellForeground(false);
        if (pasteConfirmation != null) pasteConfirmation.dismiss();
        super.onPause();
    }

    ModernTerminalView attachedTerminalView(PersistentTerminalSessionPool.SessionHolder holder) {
        return terminalResumed && terminalConnected && attachedHolder == holder ? terminalView : null;
    }

    @Override
    protected void onStop() {
        foregroundActive = false;
        ServerLeaseRegistry.getInstance().exitInteractiveUi(interactiveUiToken);
        if (themeStore != null) themeStore.removeOnThemeChangeListener(appearanceListener);
        if (ui != null) ui.removeCallbacks(appearanceTask);
        if (settingsManager != null) settingsManager.removeOnSettingsChangeListener(appearanceListener);
        detachTerminalListener();
        if (ui != null) ui.removeCallbacks(resizeTask);
        if (terminalView != null) terminalView.stopCursorBlink();
        super.onStop();
    }

    private void detachTerminalListener() {
        if (detachBridgeActions != null) {
            detachBridgeActions.run();
            detachBridgeActions = null;
        }
        if (pasteConfirmation != null) pasteConfirmation.dismiss();
        if (terminalView != null) terminalView.setBellForeground(false);
        bindingGeneration++;
        if (attachedHolder != null) {
            attachedHolder.detach(terminalOutputListener);
            attachedHolder.setSessionEndListener(null);
        }
        attachedHolder = null;
        terminalOutputListener = null;
        refreshNewTerminalAction();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null) {
            String newInstanceId = intent.getStringExtra("instanceId");
            if (newInstanceId != null && !newInstanceId.isEmpty() && !newInstanceId.equals(this.instanceId)) {
                commandDraft = null;
                fileExchange.changedInstance();
                // G-10 重入：显式 instanceId 使在途直启解析失效（generation 防护）。
                if (directLaunchCoordinator != null) directLaunchCoordinator.cancel();
                detachTerminalListener();
                terminalConnected = false;
                this.instanceId = newInstanceId;
                ownerHolder = null;
                workspace = null;
                bridgeToken = null;
                session = null;
                sessionRuntimeIdentity = null;
                floatingSessionChip.setVisibility(View.GONE);
                if (compactWorkspace && workspaceDock != null) workspaceDock.setVisibility(View.GONE);
                stickyStateMachine.reset();
                if (terminalView != null) {
                    terminalView.setTerminalInputEnabled(false);
                    terminalView.setSessionScreen(null);
                }
                if (drawerPanel != null) drawerPanel.setInstanceId(newInstanceId);
            }
            String newBridgeToken = intent.getStringExtra("bridgeToken");
            if (newBridgeToken != null && !newBridgeToken.isEmpty()) {
                this.bridgeToken = newBridgeToken;
            }
        }
        reconcileAndConnect();
        handleCommandExtra(intent);
    }

    /** An unbound picker or a restored tab cannot inherit another guest's pending draft. */
    static String takeCommandDraft(Intent intent, String selectedId) {
        String draft = intent.getStringExtra(EXTRA_COMMAND_DRAFT);
        intent.removeExtra(EXTRA_COMMAND_DRAFT);
        return selectedId != null && !selectedId.isBlank() && selectedId.equals(intent.getStringExtra("instanceId"))
                ? draft : null;
    }

    private void handleCommandExtra(Intent intent) {
        if (intent != null && intent.hasExtra("command")) {
            String cmd = intent.getStringExtra("command");
            // A lifecycle restart must never re-run a previously consumed command.
            intent.removeExtra("command");
            if (cmd != null && !cmd.isEmpty()) {
                final String commandInstance = instanceId;
                final var commandTarget = attachedHolder;
                final int commandGeneration = bindingGeneration;
                Runnable dispatch = () -> {
                    if (!java.util.Objects.equals(commandInstance, instanceId) || !terminalConnected
                            || commandGeneration != bindingGeneration || attachedHolder != commandTarget) return;
                    send(cmd);
                };
                if (terminalView != null) terminalView.postDelayed(dispatch, 300L);
                else dispatch.run();
            }
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(STATE_INSTANCE_ID, instanceId);
        outState.putBoolean(STATE_FILE_PENDING, fileExchange.pending());
    }

    @Override
    protected void onDestroy() {
        ServerLeaseRegistry.getInstance().exitInteractiveUi(interactiveUiToken);
        super.onDestroy();
        detachTerminalListener();
        terminalConnected = false;
        if (ui != null) ui.removeCallbacksAndMessages(null);
        terminalBgExecutor.shutdownNow();
        // G-10：直启解析 executor 与同族 executor 一并关闭；在途投递由 cancel 失效。
        directLaunchExecutor.shutdownNow();
        if (directLaunchCoordinator != null) directLaunchCoordinator.cancel();
        // The client belongs to the persistent session. Rotation must not interrupt an
        // in-flight request and thereby close that session's authenticated control stream.
        resizeExecutor.shutdown();
        powerExecutor.shutdown();
    }

    private void reconcileAndConnect() {
        if (directLaunchCoordinator != null && directLaunchCoordinator.isResolutionPending()) {
            // G-10：直启解析仍在后台进行时，onStart/onNewIntent 的提前 reconcile 会在
            // 结果回来前先画错卡；绑定由解析回调统一驱动。
            return;
        }
        refreshDrawerPower();
        if (instanceId == null || instanceId.isEmpty()) {
            showMissingPlaceholder("未提供实例 ID");
            return;
        }

        try {
            if (instanceStore == null) {
                instanceStore = new InstanceLifecycle.FileStore(getFilesDir().toPath().resolve("instances"));
                instanceController = new InstanceLifecycle.Controller(instanceStore, Clock.systemUTC());
            }

            if (sessionReconciler == null) {
                sessionReconciler = new InstanceSessionReconciler(
                        PersistentTerminalSessionPool.getInstance(),
                        instanceStore,
                        instanceController,
                        this::probeAndRecoverSession);
            }

            InstanceSessionReconciler.ReconcileResult result =
                    sessionReconciler.ensureSessionAliveOrRecover(instanceId);

            switch (result.status()) {
                case ATTACHED:
                    captureBridgeToken(result.instance());
                    PersistentTerminalSessionPool.SessionHolder holder = result.sessionHolder();
                    boolean consoleConnected = holder.isAlive();
                    updateRuntimeIdentity(result.instance(), holder, consoleConnected);
                    showTerminalSession(holder, consoleConnected);
                    break;
                case OFFLINE:
                    captureBridgeToken(result.instance());
                    showOfflinePlaceholder(result.instance(), false);
                    break;
                case CRASHED:
                    captureBridgeToken(result.instance());
                    showOfflinePlaceholder(result.instance(), true);
                    break;
                case STORE_ERROR:
                    showStoreErrorPlaceholder(result.message());
                    break;
                case NOT_FOUND:
                default:
                    showMissingPlaceholder(instanceId);
                    break;
            }
        } catch (Exception e) {
            // Humanized copy (Lane D): the raw throwable goes to logcat, the
            // user surface gets a short headline plus a stable fixed code.
            android.util.Log.w("TerminalActivity", "reconcile failed", e);
            append("[实例状态恢复失败：" + ErrorCopy.detailMessage(this, e) + "]\n");
        }
    }

    private void updateRuntimeIdentity(InstanceLifecycle.Instance instance,
            PersistentTerminalSessionPool.SessionHolder holder, boolean consoleConnected) {
        drawerPanel.setDistroId(instance != null && instance.distro() != null ? instance.distro().id() : null);
        ExecutionSession owner = holder != null && holder.hasOwner() ? holder.rawSession() : null;
        ExecutionStrategyPresentation.RuntimeIdentity identity = ExecutionStrategyPresentation.forInstance(instance, owner);
        String label = identity.getLabel();
        if (owner == null) {
            sessionRuntimeIdentity = null;
            if (identity.getStrategy() != null) {
                label = getString(R.string.terminal_drawer_saved_runtime, label);
            }
            drawerPanel.setRuntimeIdentitySubtitle(TextUtils.isEmpty(instanceId) ? null : label);
            return;
        }
        sessionRuntimeIdentity = identity;
        drawerPanel.setRuntimeIdentitySubtitle(consoleConnected
                ? identity.getLabelWithGraphics()
                : getString(R.string.terminal_drawer_disconnected_runtime, label,
                        getString(R.string.terminal_connection_disconnected)));
    }

    /**
     * Re-projects the drawer subtitle and floating runtime chip from the latest live session
     * (e.g. after async UML GPU probe settlement, fallback to llvmpipe, or session stop).
     */
    void refreshLiveRuntimeIdentity() {
        if (drawerPanel == null || TextUtils.isEmpty(instanceId)) {
            return;
        }
        InstanceLifecycle.Instance instance = null;
        if (instanceStore != null) {
            try {
                instance = instanceStore.load(instanceId);
            } catch (Exception ignored) {
                // Best-effort lookup; live session matrix still supplies the runtime identity.
            }
        }
        ExecutionSession liveSession = ExecutionSessionRegistry.get(instanceId);
        if (liveSession != null) {
            ExecutionStrategyPresentation.RuntimeIdentity identity =
                    ExecutionStrategyPresentation.forInstance(instance, liveSession);
            sessionRuntimeIdentity = identity;
            PersistentTerminalSessionPool.SessionHolder holder = attachedHolder;
            boolean connected = holder != null ? holder.isAlive() : terminalConnected;
            String netHint = liveSession.networkStatusHint();
            String connectedSubtitle = (netHint == null || netHint.isBlank())
                    ? identity.getLabelWithGraphics()
                    : identity.getLabelWithGraphics() + "\n" + netHint;
            drawerPanel.setRuntimeIdentitySubtitle(connected
                    ? connectedSubtitle
                    : getString(R.string.terminal_drawer_disconnected_runtime, identity.getLabel(),
                            getString(R.string.terminal_connection_disconnected)));
        } else {
            updateRuntimeIdentity(instance, null, false);
        }
        TerminalSessionInstance active = multiManager != null
                ? multiManager.getActiveSession(instanceId)
                : null;
        updateSessionChip(active);
    }

    private void showTerminalSession(PersistentTerminalSessionPool.SessionHolder owner, boolean consoleConnected) {
        if (offlineCardView != null) {
            offlineCardView.setVisibility(View.GONE);
        }
        if (terminalView != null) {
            terminalView.setVisibility(View.VISIBLE);
        }
        if (auxiliaryKeyBar != null) {
            if (!compactWorkspace) auxiliaryKeyBar.setVisibility(View.VISIBLE);
        }
        if (rootLayout != null) {
            ViewCompat.requestApplyInsets(rootLayout);
        }
        if (floatingSessionChip != null) {
            floatingSessionChip.setVisibility(!compactWorkspace || dockPlacement == null || dockPlacement == DockPlacement.BOTTOM
                    ? View.VISIBLE : View.GONE);
            if (compactWorkspace && workspaceDock != null) {
                // Rebinding a live instance must not wait one frame for another inset dispatch.
                workspaceDock.setVisibility(dockPlacement == DockPlacement.INPUT_ONLY ? View.GONE : View.VISIBLE);
                sideSessionButton.setVisibility(dockPlacement == DockPlacement.SIDE ? View.VISIBLE : View.GONE);
            }
        }

        TerminalWorkspace owned = owner.workspace();
        if (owned == null) return;
        workspace = owned;
        ownerHolder = owner;
        multiManager = workspace.tabs;
        final TerminalSessionInstance selected = multiManager.getActiveSession(instanceId);
        final PersistentTerminalSessionPool.SessionHolder holder = workspace.resolve(selected);
        if (holder == null) return;
        if (session != owner.rawSession()) bridgeStatus = "正在启动";
        session = owner.rawSession(); // Power, clipboard and Bridge always belong to the VM.
        terminalConnected = holder == owner ? consoleConnected : holder.isAlive();
        terminalView.setTerminalInputEnabled(terminalConnected);
        terminalView.startCursorBlink();
        if (drawerPanel != null) {
            drawerPanel.bindSessions(multiManager, tab -> {
                var bound = owned.resolve(tab);
                return bound != null && bound.isAlive();
            });
            drawerPanel.refresh();
        }
        if (attachedHolder == holder) {
            updateSessionChip(selected);
            refreshNewTerminalAction();
            scheduleTerminalResize();
            return;
        }
        detachTerminalListener();
        final int generation = bindingGeneration;
        final String boundInstanceId = instanceId;
        // One in-flight UI task per attachment. Posting per PTY chunk made the
        // main queue grow without bound under flood output (README: 4 fps on
        // flood_seq); coalescing keeps the first-post ordering guarantee — the
        // attach snapshot still precedes every live chunk — while collapsing N
        // chunks into one render pass.
        // W1-05 (T-14): the buffer above is bounded (PENDING_OUTPUT_BUDGET_CHARS);
        // the canonical screen model in the pool never drops bytes, only this
        // render/ring-buffer path keeps the newest tail under a stalled UI thread.
        final TerminalRingBuffer pendingOutput = new TerminalRingBuffer(PENDING_OUTPUT_BUDGET_CHARS);
        final boolean[] outputScheduled = {false};
        final long[] droppedOutputChars = {0};
        // One marker per flood episode: re-armed only after a clean tick, so a
        // sustained flood does not stamp the transcript every flush interval.
        final boolean[] truncationMarked = {false};
        terminalOutputListener = chunk -> {
            if (chunk == null || chunk.isEmpty()) return;
            synchronized (pendingOutput) {
                droppedOutputChars[0] += Math.max(0L,
                        (long) pendingOutput.length() + chunk.length() - PENDING_OUTPUT_BUDGET_CHARS);
                pendingOutput.append(chunk);
                if (outputScheduled[0]) return;
                outputScheduled[0] = true;
            }
            ui.post(() -> {
                long dropped;
                String batch;
                synchronized (pendingOutput) {
                    batch = pendingOutput.snapshot();
                    pendingOutput.clear();
                    dropped = droppedOutputChars[0];
                    droppedOutputChars[0] = 0;
                    outputScheduled[0] = false;
                }
                if (generation != bindingGeneration || attachedHolder != holder) return;
                // QEMU connects the private port asynchronously. Pick it up on
                // the first boot output and observe READY/EOF without a timer.
                if (observedHub == null && session != null && session.secondaryTerminals() != null) {
                    refreshNewTerminalAction();
                }
                // The listener is only a repaint trigger for session screens: the
                // pool's pump loop already parsed every chunk into the canonical
                // model, so nothing here may parse again (no feedBackgroundScreens,
                // no duplicate DSR replies, no secondary-pane freeze).
                if (batch.isEmpty() && dropped == 0) return;
                TerminalSessionInstance active = selected;
                if (owned.resolve(active) == holder) {
                    if (dropped > 0) {
                        if (!truncationMarked[0]) {
                            truncationMarked[0] = true;
                            // Only the replay transcript loses bytes here — the
                            // canonical screen model keeps everything — so the
                            // marker is phrased for the transcript view.
                            active.appendOutput("[高速输出：回看副本丢弃 " + dropped
                                    + " 字符，屏幕内容完整]\n");
                        }
                    } else {
                        truncationMarked[0] = false;
                    }
                    active.appendOutput(batch);
                }
                terminalView.requestSessionRender();
                if (holder == owner) {
                    GuestConsoleLogWriter.enqueue(new File(getFilesDir(), "logs"), boundInstanceId, batch);
                }
            });
        };
        attachedHolder = holder;
        updateSessionChip(selected);
        sessionDeathHandled.set(false);
        holder.setSessionEndListener(id -> ui.post(() -> {
            if (generation != bindingGeneration || attachedHolder != holder) return;
            if (holder != owner && owner.hasOwner()) {
                // Stay on the completed transcript. Never send keystrokes meant
                // for a just-exited child to the VM console by auto-switching.
                terminalConnected = false;
                terminalView.setTerminalInputEnabled(false);
                updateSessionChip(selected);
                refreshNewTerminalAction();
                if (drawerPanel != null) drawerPanel.refresh();
                return;
            }
            if (!holder.hasOwner() || sessionDeathHandled.compareAndSet(false, true)) reconcileAndConnect();
        }));
        String replay = holder.attach(terminalOutputListener);
        terminalView.setSessionScreen(holder.getScreenModel());
        selected.clear();
        selected.appendOutput(replay);
        refreshNewTerminalAction();
        if (terminalConnected) offerCommandDraftOnce();
        terminalView.setBellForeground(terminalResumed);
        startBridgeServingIfNecessary(session);
        scheduleTerminalResize();
        // After a fresh attach (snapshot replay included) land on the newest
        // output, but only when the user has not scrolled away on purpose.
        terminalView.post(() -> {
            if (terminalView != null) terminalView.scrollToBottomIfFollowing();
        });
    }

    private void showOfflinePlaceholder(InstanceLifecycle.Instance instance, boolean isCrashed) {
        detachTerminalListener();
        terminalConnected = false;
        session = null;
        updateRuntimeIdentity(instance, null, false);
        stickyStateMachine.reset();
        if (terminalView != null) terminalView.setTerminalInputEnabled(false);
        if (offlineCardView != null) {
            offlineCardView.setVisibility(View.VISIBLE);
        }
        if (auxiliaryKeyBar != null) {
            auxiliaryKeyBar.setVisibility(View.GONE);
        }
        if (terminalView != null) {
            terminalView.setVisibility(View.GONE);
        }
        if (floatingSessionChip != null) {
            floatingSessionChip.setVisibility(View.GONE);
            if (compactWorkspace && workspaceDock != null) workspaceDock.setVisibility(View.GONE);
        }

        btnOfflineAction.setVisibility(View.VISIBLE);
        if (isCrashed) {
            tvOfflineTitle.setText("实例异常退出");
            String detail = (instance != null && instance.crashDiagnostic() != null)
                    ? "退出码: " + instance.crashDiagnostic().exitCode() + "\n"
                    + (instance.crashDiagnostic().message() != null ? instance.crashDiagnostic().message() : "")
                    : "底层虚拟机或终端进程已异常退出。";
            tvOfflineMessage.setText(detail);
            btnOfflineAction.setText("重启实例");
        } else {
            String stateStr = instance != null ? instance.state().name() : "STOPPED";
            tvOfflineTitle.setText("实例处于离线状态 (" + stateStr + ")");
            tvOfflineMessage.setText("当前实例尚未启动，终端交互未连接。\n点击下方按钮即可一键启动并自动进入 Shell。");
            btnOfflineAction.setText("启动实例");
        }
        btnOfflineAction.setOnClickListener(v -> launchInstanceFromTerminal(instanceId));
        btnOfflineBack.setOnClickListener(v -> finish());
    }

    private void showMissingPlaceholder(String id) {
        // A direct launch with no instance id at all is an empty state, not a
        // lookup failure: offer the creation path instead of a confusing
        // "ID not found" line. Trigger condition + copy keys are pinned by the
        // TerminalEmptyStateRules JVM contract (2026-11-09 batch-3 ticket E).
        if (TerminalEmptyStateRules.isEmptyStateLaunch(id)) {
            showTerminalPlaceholder(getString(TerminalEmptyStateRules.EMPTY_STATE_TITLE_RES),
                    getString(TerminalEmptyStateRules.EMPTY_STATE_MESSAGE_RES));
        } else {
            showTerminalPlaceholder("实例不存在", "在本地数据库中未找到 ID 为 " + id + " 的实例。");
        }
    }

    /**
     * Metadata was found but could not be read. Showing the "instance does not
     * exist" copy here would invite the user to recreate a healthy instance and
     * destroy the very data we failed to decode.
     */
    private void showStoreErrorPlaceholder(String detail) {
        String message = (detail == null || detail.isEmpty())
                ? "实例元数据存在，但读取失败。请检查存储空间后重试。"
                : detail;
        showTerminalPlaceholder("实例状态读取失败", message);
    }

    private void showTerminalPlaceholder(String title, String message) {
        detachTerminalListener();
        terminalConnected = false;
        session = null;
        updateRuntimeIdentity(null, null, false);
        if (terminalView != null) terminalView.setTerminalInputEnabled(false);
        if (offlineCardView != null) {
            offlineCardView.setVisibility(View.VISIBLE);
        }
        if (auxiliaryKeyBar != null) {
            auxiliaryKeyBar.setVisibility(View.GONE);
        }
        if (terminalView != null) {
            terminalView.setVisibility(View.GONE);
        }
        if (floatingSessionChip != null) {
            floatingSessionChip.setVisibility(View.GONE);
            if (compactWorkspace && workspaceDock != null) workspaceDock.setVisibility(View.GONE);
        }
        tvOfflineTitle.setText(title);
        tvOfflineMessage.setText(message);
        btnOfflineAction.setVisibility(View.GONE);
        btnOfflineBack.setOnClickListener(v -> finish());
    }

    private View buildOfflineCardView() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setGravity(Gravity.CENTER);
        container.setPadding(dpToPx(24), dpToPx(24), dpToPx(24), dpToPx(24));

        LinearLayout card = new LinearLayout(this);
        offlineCardSurface = card;
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER);
        int cardPadding = getResources().getDimensionPixelSize(R.dimen.oe_space_xl);
        card.setPadding(cardPadding, cardPadding, cardPadding, cardPadding);

        tvOfflineTitle = new TextView(this);
        OeLegacyViewStyle.text(tvOfflineTitle, OeTypeRole.Section);
        tvOfflineTitle.setGravity(Gravity.CENTER);
        card.addView(tvOfflineTitle);

        tvOfflineMessage = new TextView(this);
        OeLegacyViewStyle.text(tvOfflineMessage, OeTypeRole.Meta);
        tvOfflineMessage.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        msgLp.setMargins(0, dpToPx(12), 0, dpToPx(24));
        card.addView(tvOfflineMessage, msgLp);

        btnOfflineAction = new Button(this);
        OeLegacyViewStyle.action(btnOfflineAction);
        btnOfflineAction.setPaddingRelative(cardPadding, btnOfflineAction.getPaddingTop(),
                cardPadding, btnOfflineAction.getPaddingBottom());
        card.addView(btnOfflineAction);

        btnOfflineBack = new Button(this);
        btnOfflineBack.setText("返回实例列表");
        OeLegacyViewStyle.action(btnOfflineBack);
        int backPadding = getResources().getDimensionPixelSize(R.dimen.oe_space_lg);
        btnOfflineBack.setPaddingRelative(backPadding, btnOfflineBack.getPaddingTop(),
                backPadding, btnOfflineBack.getPaddingBottom());
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        backLp.setMargins(0, dpToPx(12), 0, 0);
        card.addView(btnOfflineBack, backLp);

        container.addView(card, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return container;
    }

    private void launchInstanceFromTerminal(String targetId) {
        Intent intent = new Intent(this, MainActivity.class);
        intent.putExtra("action_launch_instance_id", targetId);
        intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        startActivity(intent);
        finish();
    }

    private void refreshDrawerPower() {
        drawerPowerButton.setVisibility(ExecutionSessionRegistry.get(instanceId) != null
                ? View.VISIBLE : View.GONE);
    }

    private void showInstancePowerMenu() {
        String targetId = instanceId;
        ExecutionSession owner = ExecutionSessionRegistry.get(targetId);
        if (owner == null) {
            refreshDrawerPower();
            return;
        }
        drawerLayout.closeDrawer(GravityCompat.END);
        WindowCompat.getInsetsController(getWindow(), drawerPowerButton).hide(WindowInsetsCompat.Type.ime());
        String forceLabel = getString(R.string.console_btn_force_stop);
        OeDialogs.choose(this, getString(R.string.console_btn_power),
                new String[] {getString(R.string.console_btn_stop), forceLabel}, choice -> {
                    if (choice == 0) {
                        requestInstancePowerAsync(targetId, owner, false);
                    } else if (choice == 1) {
                        OeDialogs.confirm(this, forceLabel, getString(R.string.terminal_power_force_message),
                                getString(R.string.terminal_power_force_confirm),
                                getString(android.R.string.cancel), true,
                                () -> requestInstancePowerAsync(targetId, owner, true));
                    }
                });
    }

    private void requestInstancePowerAsync(String targetId, ExecutionSession owner, boolean force) {
        if (!targetId.equals(instanceId) || isFinishing() || isDestroyed()) return;
        powerExecutor.execute(() -> {
            int message;
            try {
                requestInstancePower(targetId, owner, force);
                message = R.string.terminal_power_requested;
            } catch (ArchPowerGuard.Blocked blocked) {
                ui.post(() -> {
                    if (!isFinishing() && !isDestroyed() && targetId.equals(instanceId)) {
                        Toast.makeText(this, blocked.getMessage(), Toast.LENGTH_LONG).show();
                    }
                });
                return;
            } catch (IOException | RuntimeException failure) {
                android.util.Log.w("TerminalActivity", "instance stop request failed", failure);
                message = force ? R.string.terminal_power_force_unconfirmed : R.string.toast_operation_failed;
            }
            int messageRes = message;
            ui.post(() -> {
                if (!isFinishing() && !isDestroyed() && targetId.equals(instanceId)) {
                    Toast.makeText(this, messageRes, Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    // The instance page uses the same registry and exit supervisor. An accepted request
    // records intent for this owner. Only the exit watcher can confirm the stop.
    static void requestInstancePower(String targetId, ExecutionSession owner, boolean force) throws IOException {
        PersistentTerminalSessionPool.StopIntent intent = force
                ? PersistentTerminalSessionPool.StopIntent.FORCE
                : PersistentTerminalSessionPool.StopIntent.GRACEFUL;
        ExecutionSessionRegistry.requestStop(targetId, owner, intent, () -> {
            if (force) {
                owner.terminate();
                return;
            }
            BridgeClient client = owner.bridgeClient();
            if (client == null || !client.isReady()) {
                throw new IOException("Guest power control is not ready");
            }
            if (!client.power(BridgeControl.PowerAction.SHUTDOWN).accepted()) {
                throw new IOException("Guest rejected the shutdown request");
            }
        });
    }

    /**
     * G-04（双向入口）：Terminal→Desktop 方向的生产调用点。enabled 已由抽屉入口的
     * {@link DesktopEntryPolicy} 单源判定把关（与 instances sheet / GuestFeatures 同源）。
     * 凭据链：直启路径 intent 不带 bridgeToken 时，凭据已在 reconcile 阶段从实例存储
     * 补齐（见 {@link #captureBridgeToken}，不新增点击路径磁盘 IO）；仍缺失时不猜、诚实提示。
     */
    private void launchDesktopFromTerminal() {
        if (instanceId == null || instanceId.isEmpty()) return;
        if (drawerLayout != null) {
            drawerLayout.closeDrawer(GravityCompat.END);
        }
        if (bridgeToken == null || bridgeToken.trim().isEmpty()) {
            android.widget.Toast.makeText(this,
                    getString(R.string.desktop_entry_token_missing), android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        DualModeNavigation.navigateToDesktop(this, instanceId, bridgeToken);
    }

    /**
     * G-04：直启路径 intent 缺 bridgeToken 时，从 reconcile 已加载的实例补齐凭据。
     * 复用 reconcile 既有的一次 store 读取，点击路径零新增磁盘 IO（AGENT-BRIEF 主线程纪律）。
     */
    private void captureBridgeToken(InstanceLifecycle.Instance instance) {
        if (instance == null) return;
        if (bridgeToken == null || bridgeToken.trim().isEmpty()) {
            String stored = instance.bridgeToken();
            if (stored != null && !stored.trim().isEmpty()) {
                bridgeToken = stored;
            }
        }
    }

    static final String CONTROL_SOCKET_PREFIX = "droidlayer-control-";
    static final String TERMINAL_SOCKET_PREFIX = "droidlayer-terminal-";

    static String controlSocketName(String instanceId) {
        return CONTROL_SOCKET_PREFIX + instanceId;
    }

    static String terminalSocketName(String instanceId) {
        return TERMINAL_SOCKET_PREFIX + instanceId;
    }

    static boolean supportsSocketRecovery(InstanceLifecycle.Instance instance) {
        if (instance == null || instance.id() == null || instance.id().trim().isEmpty()) {
            return false;
        }
        io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract.StrategyDeclaration strategy =
                instance.executionIdentity().strategy();
        return strategy.isAbsent()
                || strategy.strategy()
                        == io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION;
    }

    private ExecutionSession probeAndRecoverSession(InstanceLifecycle.Instance instance) throws Exception {
        if (!supportsSocketRecovery(instance)) {
            throw new java.io.IOException("当前执行策略不支持 QEMU socket 探活恢复");
        }
        String socketSuffix = instance.id();
        String controlSocket = controlSocketName(socketSuffix);
        String terminalSocket = terminalSocketName(socketSuffix);

        // The probe's only job is the connect. try-with-resources closes on
        // failure too, or a refused/absent endpoint leaks one abstract-socket
        // fd per retry (and preserves the original exception as suppressed).
        try (android.net.LocalSocket termSock = new android.net.LocalSocket()) {
            termSock.connect(new android.net.LocalSocketAddress(
                    terminalSocket, android.net.LocalSocketAddress.Namespace.ABSTRACT));
        }

        try (android.net.LocalSocket ctrlSock = new android.net.LocalSocket()) {
            ctrlSock.connect(new android.net.LocalSocketAddress(
                    controlSocket, android.net.LocalSocketAddress.Namespace.ABSTRACT));
        }

        return new QemuInstanceLauncher.Session(controlSocket, terminalSocket, new QemuProcessLauncher.ProcessHandle() {
            @Override
            public int waitFor() {
                return 0;
            }

            @Override
            public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) {
                return true;
            }

            @Override
            public void destroy() {
            }

            @Override
            public void destroyForcibly() {
            }

            @Override
            public boolean isAlive() {
                return false;
            }
        }, instance.id());
    }

    private void recoverControlOnForeground() {
        if (!foregroundActive || !terminalConnected || session == null || resizeExecutor.isShutdown()) return;
        final ExecutionSession target = session;
        final int foreground = foregroundGeneration;
        final int binding = bindingGeneration;
        // Exactly one task per explicit onStart. Output/layout/IME never trigger recovery.
        resizeExecutor.execute(() -> {
            if (!foregroundActive || foreground != foregroundGeneration || target != session || binding != bindingGeneration) return;
            io.github.nyzeep.orchestella.runtime.contract.BridgeClient failed = target.bridgeClient();
            if (failed == null || !"failed".equals(failed.readinessState())) return;
            android.util.Log.i("OrchestellaBridge", "control_reconnect_begin");
            boolean recovered = target.recoverControlChannel();
            android.util.Log.i("OrchestellaBridge", "control_reconnect_result recovered=" + recovered);
            ui.post(() -> {
                if (!foregroundActive || foreground != foregroundGeneration || target != session || binding != bindingGeneration || isDestroyed()) return;
                bridgeStatus = recovered ? "正在连接" : "控制不可用";
                if (recovered) {
                    activeBridgeClient = null; // Retire old callbacks before publishing the new client.
                    startBridgeServingIfNecessary(target);
                }
                updateSessionChip(multiManager.getActiveSession(instanceId));
            });
        });
    }

    static boolean awaitCurrentControlReady(
            io.github.nyzeep.orchestella.runtime.contract.BridgeClient client,
            java.util.function.BooleanSupplier isCurrent, long timeoutMs)
            throws java.io.IOException, InterruptedException {
        long timeout = Math.max(1L, Math.min(timeoutMs,
                io.github.nyzeep.orchestella.runtime.contract.BridgeClient.DEFAULT_STARTUP_TIMEOUT_MS));
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeout);
        while (isCurrent.getAsBoolean() && System.nanoTime() < deadline) {
            if (client.isReady()) return isCurrent.getAsBoolean();
            if ("failed".equals(client.readinessState())) return false;
            long remaining = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0L) return false;
            if (client.awaitReady(Math.min(250L, remaining)) && isCurrent.getAsBoolean()) return true;
            Thread.sleep(10L);
        }
        return false;
    }

    private void startBridgeServingIfNecessary(ExecutionSession s) {
        if (s == null) return;
        if (!s.markBridgeServing()) {
            io.github.nyzeep.orchestella.runtime.contract.BridgeClient current = s.bridgeClient();
            if (s == session && foregroundActive && current != null) {
                if (ownerHolder != null && ownerHolder.rawSession() == s) {
                    detachBridgeActions = ownerHolder.bindTerminalActions(BridgeControl.Seams.of(
                            new AndroidNotificationAdapter(getApplicationContext()),
                            new AndroidUrlOpenerAdapter(getApplicationContext())));
                }
                activeBridgeClient = current;
                BridgeConnector.Events events = eventsForBridge(s, current);
                if (current.isReady()) {
                    events.onReady();
                } else {
                    final int foreground = foregroundGeneration;
                    final int binding = bindingGeneration;
                    new Thread(() -> {
                        try {
                            if (awaitCurrentControlReady(current,
                                    () -> session == s && activeBridgeClient == current
                                            && s.bridgeClient() == current && foregroundActive && !isDestroyed()
                                            && foreground == foregroundGeneration && binding == bindingGeneration,
                                    io.github.nyzeep.orchestella.runtime.contract.BridgeClient.DEFAULT_STARTUP_TIMEOUT_MS)) {
                                events.onReady();
                            }
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        } catch (java.io.IOException unavailable) {
                            // Without this log a failed ready wait is invisible: onReady is never
                            // called and the only symptom left is the startup timeout itself.
                            android.util.Log.w("TerminalActivity", "bridge ready wait failed: "
                                    + unavailable.getClass().getSimpleName());
                        }
                    }, "terminal-current-ready").start();
                }
            }
            return;
        }
        final String sessionBridgeToken = bridgeToken;
        terminalView.post(() -> {
            final int gridColumns = terminalView.getTerminalColumns();
            final int gridRows = terminalView.getTerminalRows();
            new Thread(() -> {
                final io.github.nyzeep.orchestella.runtime.contract.BridgeClient expectedClient = s.bridgeClient();
                activeBridgeClient = expectedClient;
                try {
                    AndroidNotificationAdapter notificationAdapter =
                            new AndroidNotificationAdapter(TerminalActivity.this);
                    AndroidUrlOpenerAdapter urlOpenerAdapter =
                            new AndroidUrlOpenerAdapter(TerminalActivity.this);
                    new BridgeConnector().serveSession(
                            s, sessionBridgeToken,
                            gridColumns, gridRows, eventsForBridge(s, expectedClient), notificationAdapter,
                            urlOpenerAdapter,
                            new io.github.nyzeep.orchestella.runtime.contract.BridgeControl.Clipboard() {
                                @Override
                                public boolean onClipboardPut(String text) {
                                    io.github.nyzeep.orchestella.runtime.contract.BridgeControl.Clipboard cb =
                                            s != null ? s.clipboardBridge() : null;
                                    return cb != null && cb.onClipboardPut(text);
                                }

                                @Override
                                public String onClipboardGet() {
                                    io.github.nyzeep.orchestella.runtime.contract.BridgeControl.Clipboard cb =
                                            s != null ? s.clipboardBridge() : null;
                                    return cb != null ? cb.onClipboardGet() : null;
                                }
                            });
                } catch (Exception e) {
                    android.util.Log.w("TerminalActivity", "Bridge control ended: " + e.getClass().getSimpleName());
                    ui.post(() -> {
                        if (session == s && activeBridgeClient == expectedClient && foregroundActive && !isDestroyed()) {
                            bridgeStatus = "控制不可用";
                            updateSessionChip(multiManager.getActiveSession(instanceId));
                        }
                    });
                }
            }, "bridge-serve").start();
        });
    }

    /**
     * Hands a drafted command to the user exactly once, after the shell is reachable.
     * Nothing is typed into the shell automatically: a boot-time write would race the
     * guest's own prompt and could swallow the line.
     */
    private void offerCommandDraftOnce() {
        if (commandDraftOffered || commandDraft == null || commandDraft.isEmpty()) return;
        commandDraftOffered = true;
        final String draft = commandDraft;
        final int draftGeneration = bindingGeneration;
        commandDraft = null;
        ui.postDelayed(() -> {
            if (isFinishing() || isDestroyed() || !terminalConnected || draftGeneration != bindingGeneration) return;
            showCommandEntryDialog(draft);
        }, 800);
    }

    private void showCommandEntryDialog() { showCommandEntryDialog(null); }

    /** The folder bridge belongs to a single tab. An old dialog cannot submit
     * a setting to a different guest or after the share has been disconnected. */
    void offerPhoneSetup(String draft, java.util.function.BooleanSupplier connected) {
        if (!terminalResumed || !terminalConnected || !connected.getAsBoolean()) return;
        final var holder = attachedHolder;
        final int generation = bindingGeneration;
        // The complete command is generated from a validated temporary path. A
        // read-only confirmation avoids an IME covering the actions or editing the alias.
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null && terminalView.getWindowToken() != null) {
            imm.hideSoftInputFromWindow(terminalView.getWindowToken(), 0);
        }
        OeDialogs.confirm(this, "设置手机目录", "请先确认当前 Shell 正在等待输入，且命令行为空。\n\n" + draft,
                "发送", "取消", false, true, () -> {
                    if (!terminalResumed || !terminalConnected || holder != attachedHolder
                            || generation != bindingGeneration || !connected.getAsBoolean()) return;
                    TerminalInputConnection connection = terminalView.getCurrentInputConnection();
                    if (connection != null && connection.pasteText(draft)) {
                        terminalView.sendTerminalKey(android.view.KeyEvent.KEYCODE_ENTER);
                    } else {
                        android.widget.Toast.makeText(this, "终端暂时无法接收，请重新打开共享菜单。",
                                android.widget.Toast.LENGTH_SHORT).show();
                    }
                    terminalView.requestTerminalFocus();
                }, null);
    }

    private void showCommandEntryDialog(String draft) {
        if (!terminalConnected) return;
        final var commandSession = attachedHolder;
        final int commandGeneration = bindingGeneration;
        // UI-15：命令输入框归到全项目唯一的 32dp 弹窗；输入仍走同一个
        // OeSliderView 之前的粘贴通道（pasteText + ENTER），语义未变。
        OeDialogs.input(
                this,
                "发送命令",
                "命令将发送到当前 Shell；输出由 Shell 返回。",
                draft == null ? "" : draft,
                "发送",
                "取消",
                true,
                true,
                text -> {
                    if (!terminalConnected || attachedHolder != commandSession
                            || bindingGeneration != commandGeneration || text.isEmpty()) return;
                    TerminalInputConnection connection = terminalView.getCurrentInputConnection();
                    if (connection != null && connection.pasteText(text))
                        terminalView.sendTerminalKey(android.view.KeyEvent.KEYCODE_ENTER);
                    terminalView.requestTerminalFocus();
                });
    }

    private void send(String line) {
        if (line != null) {
            String normalized = TerminalInputConnection.normalizeLineBreaks(line);
            String toSend = normalized.endsWith("\r") ? normalized : normalized + "\r";
            sendRaw(toSend.getBytes(StandardCharsets.UTF_8));
        }
    }

    private boolean sendRaw(byte[] bytes) {
        PersistentTerminalSessionPool.SessionHolder target = attachedHolder;
        if (!terminalConnected || target == null || bytes == null) return false;
        // Admission is immediate on the UI thread. The holder owns the only
        // queue, so stale keys cannot accumulate in an Activity executor.
        PersistentTerminalSessionPool.InputSubmission result = target.trySendBytes(bytes);
        if (result == PersistentTerminalSessionPool.InputSubmission.ACCEPTED) return true;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now >= nextInputNoticeAt) {
            nextInputNoticeAt = now + 2_000L;
            int message = result == PersistentTerminalSessionPool.InputSubmission.QUEUE_FULL
                    ? R.string.terminal_input_queue_full : R.string.terminal_input_unavailable;
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show();
        }
        if (result == PersistentTerminalSessionPool.InputSubmission.UNAVAILABLE && !target.isAlive()
                && sessionDeathHandled.compareAndSet(false, true)) {
            ui.post(() -> {
                if (attachedHolder == target) reconcileAndConnect();
            });
        }
        return false;
    }

    private void scheduleTerminalResize() {
        if (ui == null || terminalView == null) return;
        ui.removeCallbacks(resizeTask);
        ui.postDelayed(resizeTask, 150L);
    }

    private void sendTerminalResize() {
        if (!terminalConnected || attachedHolder == null || resizeExecutor.isShutdown()) return;
        final var recipient = attachedHolder;
        final ExecutionSession target = recipient.rawSession();
        final boolean primary = recipient == ownerHolder;
        final int columns = terminalView.getTerminalColumns();
        final int rows = terminalView.getTerminalRows();
        final int generation = bindingGeneration;
        resizeExecutor.execute(() -> {
            if (generation != bindingGeneration || recipient != attachedHolder) return;
            target.resizeTerminalHost(columns, rows);
            if (!primary) return;
            io.github.nyzeep.orchestella.runtime.contract.BridgeClient client = target.bridgeClient();
            if (client == null || !client.isReady()) {
                android.util.Log.i("OrchestellaBridge", "resize skipped state="
                        + (client == null ? "client-unavailable" : client.readinessState()));
                return;
            }
            ui.post(() -> {
                if (session == target && !bridgeStatus.isEmpty()) {
                    bridgeStatus = "";
                    updateSessionChip(multiManager.getActiveSession(instanceId));
                }
            });
            try {
                android.util.Log.i("OrchestellaBridge", "resize request columns=" + columns + " rows=" + rows);
                boolean accepted = client.resize(columns, rows).accepted();
                android.util.Log.i("OrchestellaBridge", "resize accepted=" + accepted);
            } catch (Exception failure) { android.util.Log.w("TerminalActivity", "Terminal resize unavailable"); }
        });
    }

    private void append(String text) {
        if (terminalView != null) {
            terminalView.appendOutput(text);
        }
    }

    private int dpToPx(int dp) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, dp, getResources().getDisplayMetrics());
    }

    /**
     * Rebind the visible reader, writer, screen and IME as one operation. All
     * other holders keep parsing their own streams while their tabs are hidden.
     */
    private void switchToSessionUi(TerminalSessionInstance targetSession) {
        if (terminalView == null || ownerHolder == null || workspace == null
                || workspace.resolve(targetSession) == null) return;
        if (pasteConfirmation != null) pasteConfirmation.dismiss();
        if (auxiliaryKeyBar != null) auxiliaryKeyBar.collapseTools();
        stickyStateMachine.reset();
        showTerminalSession(ownerHolder, ownerHolder.isAlive());
        if (terminalConnected) terminalView.requestTerminalFocus();
        final int generation = bindingGeneration;
        terminalView.post(() -> {
            if (generation == bindingGeneration) terminalView.scrollToBottom();
        });
    }

    /** Not an extra touch target: the whole chip remains a single named button. */
    private static final class SessionOrdinal extends android.graphics.drawable.Drawable {
        private final android.graphics.Paint paint;
        private final String label;
        SessionOrdinal(TextView chip, String label) {
            this.label = "  " + label;
            paint = new android.graphics.Paint(chip.getPaint());
            paint.setColor(chip.getCurrentTextColor());
            setBounds(0, 0, (int) Math.ceil(paint.measureText(this.label)),
                    (int) Math.ceil(paint.descent() - paint.ascent()));
        }
        @Override public void draw(android.graphics.Canvas canvas) {
            canvas.drawText(label, getBounds().left, getBounds().top - paint.ascent(), paint);
        }
        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(android.graphics.ColorFilter filter) { paint.setColorFilter(filter); }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    private void updateSessionChip(TerminalSessionInstance selected) {
        if (floatingSessionChip == null) {
            return;
        }
        int count = 1, position = -1;
        if (multiManager != null && instanceId != null) {
            var sessions = multiManager.listSessions(instanceId);
            count = sessions.size();
            position = selected == null ? -1 : sessions.indexOf(selected);
        }
        String title = selected != null ? selected.getTitle() : getString(R.string.terminal_chip_label, count);
        // Keep the custom name stable; ordinal is a trailing visual badge, not a second touch target.
        String ordinal = position < 0 || !compactWorkspace ? null :
                getString(R.string.terminal_workspace_number, position + 1, count);
        String status = terminalConnected ? bridgeStatus : getString(R.string.terminal_connection_disconnected);
        String action = status.isEmpty()
                ? getString(R.string.terminal_chip_content_desc, count)
                : getString(R.string.terminal_chip_content_desc_busy, status, count);
        if (sessionRuntimeIdentity == null) {
            floatingSessionChip.setText(title);
            floatingSessionChip.setContentDescription(action);
        } else {
            Oe3RuntimeIdentityView.bind(floatingSessionChip, sessionRuntimeIdentity,
                    shortSessionTitle ? title : getString(R.string.terminal_chip_runtime_label,
                            sessionRuntimeIdentity.getCompactLabel(), title), terminalChrome);
            floatingSessionChip.setContentDescription(getString(R.string.terminal_chip_runtime_content_desc,
                    sessionRuntimeIdentity.getLabel(), title, action));
        }
        if (compactWorkspace) {
            if (ordinal != null) floatingSessionChip.setContentDescription(
                    floatingSessionChip.getContentDescription() + "，" + ordinal);
        }
        SessionOrdinal badge = ordinal == null ? null : new SessionOrdinal(floatingSessionChip, ordinal);
        if (shortSessionTitle && badge != null && floatingSessionChip.getMaxWidth()
                - floatingSessionChip.getPaddingLeft() - floatingSessionChip.getPaddingRight()
                - badge.getBounds().width() < floatingSessionChip.getPaint().measureText(title)) {
            badge = null; // keep the name legible before the redundant ordinal
        }
        floatingSessionChip.setCompoundDrawablesRelative(null, null, badge, null);
        if (sideSessionButton != null) sideSessionButton.setContentDescription(
                getString(R.string.terminal_side_session, floatingSessionChip.getContentDescription()));
        floatingSessionChip.setAlpha(compactWorkspace ? 1f : 0.92f);
        if (ui != null) {
            ui.removeCallbacks(dimSessionChip);
            if (!compactWorkspace) ui.postDelayed(dimSessionChip, 3000L);
        }
    }
}
