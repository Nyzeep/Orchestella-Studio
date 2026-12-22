package io.github.nyzeep.orchestella.terminal;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import io.github.nyzeep.orchestella.ExecutionSession;
import io.github.nyzeep.orchestella.DesktopEntryPolicy;
import io.github.nyzeep.orchestella.ExecutionSessionRegistry;
import io.github.nyzeep.orchestella.R;
import io.github.nyzeep.orchestella.ui.design.components.OeDialogs;
import io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle;
import io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle.ButtonSize;
import io.github.nyzeep.orchestella.ui.design.components.TerminalChrome;
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3ColorTokens;
import io.github.nyzeep.orchestella.ui.theme.AppTheme;
import io.github.nyzeep.orchestella.ui.theme.SurfaceOpacity;
import io.github.nyzeep.orchestella.ui.theme.ThemeApplier;
import io.github.nyzeep.orchestella.ui.theme.ThemeColors;
import io.github.nyzeep.orchestella.ui.theme.ThemeStore;
import java.util.ArrayList;
import java.util.List;

/**
 * Slide-out right drawer panel for managing multi-terminal sessions.
 *
 * <p>Includes:
 * <ul>
 *   <li>Top: "+ 新建终端" prominent action button, then the G-04 "桌面模式"
 *       entry (Terminal→Desktop; visibility/enabled/disabled-reason all decided
 *       by {@link io.github.nyzeep.orchestella.DesktopEntryPolicy});</li>
 *   <li>Center: RecyclerView of terminal sessions with live status lights,
 *       current active indicator, long-press rename dialog, and close "✕" button;</li>
 *   <li>Bottom: Total session count and quick collapse action button.</li>
 * </ul>
 */
public final class TerminalDrawerPanel extends LinearLayout {

    public interface DrawerCallback {
        void onSessionSelected(TerminalSessionInstance session);
        void onNewSessionRequested();
        void onSessionRenamed(TerminalSessionInstance session, String newTitle);
        void onSessionClosed(TerminalSessionInstance session);
        void onCloseDrawerRequested();
        /** G-04：桌面模式入口（Terminal→Desktop 方向），enabled 由 DesktopEntryPolicy 单源判定。 */
        void onDesktopModeRequested();
        default void onDesktopSetupRequested(ExecutionSession expected) {}
    }

    private String instanceId;
    private boolean workspaceChrome;
    private String distroId;
    private LinearLayout confirmation;
    private TextView closeMessage;
    private LinearLayout closeActions;
    private TerminalSessionInstance pendingClose;
    private RecyclerView sessionList;
    private MultiTerminalSessionManager sessionsManager = MultiTerminalSessionManager.getInstance();
    private java.util.function.Predicate<TerminalSessionInstance> connectedSession;

    public void bindSessions(MultiTerminalSessionManager manager,
            java.util.function.Predicate<TerminalSessionInstance> connected) {
        if (sessionsManager != manager) cancelPendingClose();
        sessionsManager = manager;
        connectedSession = connected;
    }

    public void setNewTerminalAvailable(boolean available, boolean opening) {
        btnNewTerminal.setEnabled(available);
        btnNewTerminal.setText(opening ? R.string.terminal_session_opening : R.string.terminal_drawer_new);
        btnNewTerminal.setContentDescription(getContext().getString(opening
                ? R.string.terminal_session_opening : available
                ? R.string.terminal_session_create : R.string.terminal_session_unavailable));
        btnNewTerminal.setTooltipText(getContext().getString(available
                ? R.string.terminal_drawer_hint : R.string.terminal_session_unavailable));
        btnNewTerminal.setAlpha(available ? 1f : .56f);
    }
    private LinearLayout workspaceRows;
    private final List<SessionViewHolder> workspaceHolders = new ArrayList<>();
    private int statusError;

    /** Keep insets on the panel itself; only its safe inner height is scrollable. */
    public void wrapControlsForShortWindows() {
        LinearLayout body = new LinearLayout(getContext());
        body.setOrientation(VERTICAL);
        while (getChildCount() != 0) {
            View child = getChildAt(0);
            removeViewAt(0);
            body.addView(child);
        }
        android.widget.ScrollView scroller = new android.widget.ScrollView(getContext());
        scroller.setFillViewport(true);
        scroller.addView(body, new android.widget.ScrollView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        addView(scroller, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
    }

    public void setWorkspaceChrome(boolean enabled) {
        workspaceChrome = enabled;
        cancelPendingClose();
        // The host drawer scrolls as one document on compressed IME / large text layouts.
        sessionList.setNestedScrollingEnabled(false);
        sessionList.setVisibility(enabled ? GONE : VISIBLE);
        workspaceRows.setVisibility(enabled ? VISIBLE : GONE);
        refresh();
        sessionList.setLayoutParams(new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        applyTheme(theme);
    }

    public void setDistroId(@Nullable String id) {
        distroId = id;
        refreshDesktopEntry();
    }

    public void cancelPendingClose() {
        pendingClose = null;
        if (confirmation != null) confirmation.setVisibility(GONE);
    }

    /** Inline confirm/cancel: never requests focus or opens an input-window dialog. */
    void requestViewClose(TerminalSessionInstance target) {
        if (!target.getInstanceId().equals(instanceId)) return;
        pendingClose = target;
        closeMessage.setText(getContext().getString(R.string.terminal_workspace_close, target.getTitle()));
        confirmation.setVisibility(VISIBLE);
        // The inline bar lives above the list. Wait for its first real layout, then bring it
        // into the short safe viewport without requesting focus (which would disrupt the IME).
        androidx.core.view.OneShotPreDrawListener.add(confirmation, () -> {
            if (pendingClose != target || !confirmation.isShown()) return;
            android.graphics.Rect visible = new android.graphics.Rect();
            View content = getChildAt(0);
            int available = content instanceof android.widget.ScrollView ? content.getHeight() : getHeight();
            View reveal = confirmation.getHeight() <= available ? confirmation : closeActions;
            reveal.getDrawingRect(visible);
            reveal.requestRectangleOnScreen(visible, true);
        });
    }

    private void confirmViewClose() {
        TerminalSessionInstance target = pendingClose;
        cancelPendingClose();
        if (target != null && target.getInstanceId().equals(instanceId)
                && sessionsManager.listSessions(instanceId).contains(target)
                && callback != null) callback.onSessionClosed(target);
    }

    private void addCloseConfirmation(Context context) {
        confirmation = new LinearLayout(context);
        confirmation.setOrientation(VERTICAL);
        closeMessage = new TextView(context);
        closeMessage.setMaxLines(2);
        closeMessage.setEllipsize(TextUtils.TruncateAt.END);
        closeMessage.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        confirmation.addView(closeMessage);
        LinearLayout actions = new LinearLayout(context);
        closeActions = actions;
        for (int label : new int[]{R.string.terminal_workspace_cancel, R.string.terminal_workspace_confirm}) {
            Button action = new Button(context);
            OeLegacyViewStyle.action(action, ButtonSize.COMPACT);
            action.setText(label);
            action.setFocusableInTouchMode(false);
            action.setOnClickListener(v -> {
                if (label == R.string.terminal_workspace_confirm) confirmViewClose(); else cancelPendingClose();
            });
            actions.addView(action, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        }
        confirmation.addView(actions);
        confirmation.setVisibility(GONE);
        addView(confirmation);
    }


    public void setInstanceId(String id) {
        cancelPendingClose();
        instanceId = id;
        setRuntimeIdentitySubtitle(null);
        refresh();
    }
    private final DrawerCallback callback;
    private final SessionListAdapter adapter;
    private final TextView tvSessionCount;
    private final TextView tvHeader;
    private final TextView tvHeaderSubtitle;
    private final Button btnNewTerminal;
    private final ActionRow sessionActions;
    private final Button btnDesktopMode;
    private ExecutionSession desktopSetupOwner;
    private final TextView tvDesktopReason;
    private final Button btnCollapse;
    private AppTheme theme;
    private TerminalChrome chrome;
    /** G-04：实例运行判定由 TerminalActivity 注入（ExecutionSessionRegistry，与实例详情页入口同源）。 */
    private java.util.function.BooleanSupplier instanceRunningProvider;

    /** G-04：注入实例运行判定；不注入时入口按未运行处理（诚实禁用态）。 */
    public void setInstanceRunningProvider(java.util.function.BooleanSupplier provider) {
        this.instanceRunningProvider = provider;
        refreshDesktopEntry();
    }

    /** Equal touch targets and face insets. Stack when a translated label, the
     * opening state or large type cannot fit in half the current safe width. */
    private static final class ActionRow extends LinearLayout {
        private final int gap;

        ActionRow(Context context) {
            super(context);
            setBaselineAligned(false);
            gap = context.getResources().getDimensionPixelSize(R.dimen.oe_space_sm);
        }

        void addButton(Button button, int index) {
            button.setSingleLine(false);
            button.setEllipsize(null);
            button.setGravity(Gravity.CENTER);
            addView(button, index, new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int visible = 0;
            float longest = 0;
            for (int i = 0; i < getChildCount(); i++) {
                Button button = (Button) getChildAt(i);
                if (button.getVisibility() == GONE) continue;
                visible++;
                longest = Math.max(longest, button.getPaint().measureText(button.getText().toString())
                        + button.getCompoundPaddingLeft() + button.getCompoundPaddingRight());
            }
            // Leave room for script fallback and system nonlinear font scaling.
            boolean stack = visible > 1 && (getResources().getConfiguration().fontScale >= 1.5f
                    || longest * visible + gap > MeasureSpec.getSize(widthSpec));
            setOrientation(stack ? VERTICAL : HORIZONTAL);
            boolean first = true;
            for (int i = 0; i < getChildCount(); i++) {
                View button = getChildAt(i);
                if (button.getVisibility() == GONE) continue;
                LayoutParams lp = (LayoutParams) button.getLayoutParams();
                lp.width = stack ? LayoutParams.MATCH_PARENT : 0;
                lp.height = stack ? LayoutParams.WRAP_CONTENT : LayoutParams.MATCH_PARENT;
                lp.weight = stack ? 0f : 1f;
                lp.setMarginStart(first || stack ? 0 : gap);
                lp.topMargin = first || !stack ? 0 : gap;
                lp.resolveLayoutDirection(getLayoutDirection());
                first = false;
            }
            super.onMeasure(widthSpec, heightSpec);
        }
    }

    public static LinearLayout actionRow(Context context, Button first, Button second) {
        ActionRow row = new ActionRow(context);
        row.addButton(first, 0);
        row.addButton(second, 1);
        return row;
    }

    public void setFilesAction(Button files) {
        sessionActions.addButton(files, 0);
    }

    public TerminalDrawerPanel(Context context, String instanceId, DrawerCallback callback) {
        super(context);
        ThemeApplier.setRole(this, ThemeApplier.Role.PRESERVE);
        this.instanceId = instanceId;
        this.callback = callback;
        theme = new ThemeStore(context).resolve();
        setOrientation(VERTICAL);

        int pad = dpToPx(12);
        setPadding(pad, pad, pad, pad);

        sessionActions = new ActionRow(context);
        tvHeader = new TextView(context);
        tvHeader.setText(context.getString(io.github.nyzeep.orchestella.R.string.terminal_drawer_title));
        tvHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        tvHeader.setTypeface(OeLegacyViewStyle.monoTypeface(context, Typeface.BOLD));
        tvHeader.setTextColor(theme.getText());

        btnNewTerminal = new Button(context);
        OeLegacyViewStyle.action(btnNewTerminal, ButtonSize.COMPACT);
        btnNewTerminal.setText(context.getString(io.github.nyzeep.orchestella.R.string.terminal_drawer_new));
        btnNewTerminal.setTooltipText(context.getString(R.string.terminal_drawer_hint));
        setNewTerminalAvailable(false, false);

        btnNewTerminal.setOnClickListener(v -> {
            if (this.callback != null) {
                this.callback.onNewSessionRequested();
            }
        });
        sessionActions.addButton(btnNewTerminal, 0);
        addView(sessionActions, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        tvHeader.setPaddingRelative(0, dpToPx(8), 0, dpToPx(2));
        addView(tvHeader, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        // Reuse the subtitle row so the runtime identity takes no extra drawer height.
        tvHeaderSubtitle = new TextView(context);
        tvHeaderSubtitle.setText(context.getString(R.string.terminal_drawer_hint));
        tvHeaderSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tvHeaderSubtitle.setTextColor(theme.getTextDim());
        tvHeaderSubtitle.setMaxLines(2);
        tvHeaderSubtitle.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        hintLp.setMargins(0, 0, 0, dpToPx(4));
        addView(tvHeaderSubtitle, hintLp);

        // Center: Sessions RecyclerView (primary interactive region in the drawer)
        addCloseConfirmation(context);
        RecyclerView recyclerView = new RecyclerView(context);
        sessionList = recyclerView;
        recyclerView.setLayoutManager(new LinearLayoutManager(context));
        adapter = new SessionListAdapter();
        recyclerView.setAdapter(adapter);
        LinearLayout.LayoutParams recyclerLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, 0, 1.0f);
        addView(recyclerView, recyclerLp);
        // There are at most 16 views per instance. In the one-scroll-container chrome,
        // attach these bounded rows directly: nesting a virtualized list in ScrollView can
        // strand the tail rows outside the measured range in 200% font/IME windows.
        workspaceRows = new LinearLayout(context);
        workspaceRows.setOrientation(VERTICAL);
        workspaceRows.setVisibility(GONE);
        addView(workspaceRows, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        // G-04：桌面模式入口（Terminal→Desktop）。可见性/enabled/禁用原因全部走
        // DesktopEntryPolicy 单一来源（与 instances sheet、GuestFeatures 同源）；
        // 通道未就绪或实例未运行时呈现诚实禁用态 + 统一原因文案。
        btnDesktopMode = new Button(context);
        OeLegacyViewStyle.action(btnDesktopMode, ButtonSize.COMPACT);
        btnDesktopMode.setText(context.getString(io.github.nyzeep.orchestella.R.string.terminal_drawer_desktop));
        btnDesktopMode.setContentDescription(context.getString(
                io.github.nyzeep.orchestella.R.string.terminal_drawer_desktop_content_desc));
        btnDesktopMode.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);

        btnDesktopMode.setOnClickListener(v -> {
            if (this.callback != null && btnDesktopMode.isEnabled()) {
                if (desktopSetupOwner == null) this.callback.onDesktopModeRequested();
                else this.callback.onDesktopSetupRequested(desktopSetupOwner);
            }
        });
        LinearLayout.LayoutParams desktopBtnLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        desktopBtnLp.setMargins(0, dpToPx(4), 0, 0);
        addView(btnDesktopMode, desktopBtnLp);

        tvDesktopReason = new TextView(context);
        tvDesktopReason.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tvDesktopReason.setTextColor(theme.getTextDim());
        LinearLayout.LayoutParams reasonLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        reasonLp.setMargins(0, dpToPx(2), 0, dpToPx(4));
        addView(tvDesktopReason, reasonLp);

        // Bottom section: session count and collapse button
        LinearLayout bottomBar = new LinearLayout(context);
        bottomBar.setOrientation(HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER_VERTICAL);
        bottomBar.setPadding(0, dpToPx(6), 0, dpToPx(4));

        tvSessionCount = new TextView(context);
        tvSessionCount.setText("共 0 个会话");
        tvSessionCount.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tvSessionCount.setTextColor(theme.getTextDim());
        LinearLayout.LayoutParams countLp = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.0f);
        bottomBar.addView(tvSessionCount, countLp);

        btnCollapse = new Button(context);
        OeLegacyViewStyle.action(btnCollapse, ButtonSize.COMPACT);
        btnCollapse.setText("收起 ❯");
        btnCollapse.setContentDescription(context.getString(R.string.terminal_drawer_collapse_content_desc));
        btnCollapse.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);

        btnCollapse.setOnClickListener(v -> {
            if (this.callback != null) {
                this.callback.onCloseDrawerRequested();
            }
        });
        bottomBar.addView(btnCollapse, new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

        addView(bottomBar, new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        applyTheme(theme);
        refresh();
    }

    public void setRuntimeIdentitySubtitle(@Nullable String subtitle) {
        tvHeaderSubtitle.setText(subtitle != null ? subtitle : getContext().getString(R.string.terminal_drawer_hint));
    }

    public void refresh() {
        refreshDesktopEntry();
        if (instanceId == null) {
            return;
        }
        List<TerminalSessionInstance> sessions =
                sessionsManager.listSessions(instanceId);
        adapter.setSessions(sessions);
        tvSessionCount.setText(String.format(java.util.Locale.getDefault(), "共 %d 个会话", sessions.size()));
    }

    /**
     * G-04：桌面模式入口条件渲染。判定本体在 {@link io.github.nyzeep.orchestella.DesktopEntryPolicy}
     * （纯 JVM，可测）；未绑定实例时隐藏入口，禁用时展示原因并使用按钮的禁用态配色。
     */
    private void refreshDesktopEntry() {
        boolean hasBoundInstance = instanceId != null;
        boolean running = instanceRunningProvider != null && instanceRunningProvider.getAsBoolean();
        ExecutionSession session = instanceId != null ? ExecutionSessionRegistry.get(instanceId) : null;
        var capabilities = session == null ? null : session.capabilityMatrix();
        boolean supportsRfb = capabilities != null && capabilities.supportsRfbDisplay();
        DesktopEntryPolicy.EntryState state = DesktopEntryPolicy.effectiveDrawerEntry(
                hasBoundInstance, running, supportsRfb);
        // A closed display can still explain why it is closed. This route only
        // opens the instance-bound feature page, never DesktopActivity.
        boolean inspect = !state.enabled && capabilities != null && DesktopEntryPolicy.offersWaylandDiagnostics(
                running, capabilities.executionStrategy());
        desktopSetupOwner = inspect ? session : null;
        btnDesktopMode.setText(inspect ? R.string.terminal_drawer_wayland_setup : R.string.terminal_drawer_desktop);
        btnDesktopMode.setContentDescription(getContext().getString(inspect
                ? R.string.terminal_drawer_wayland_setup_desc : R.string.terminal_drawer_desktop_content_desc));
        int visibility = state.visible ? View.VISIBLE : View.GONE;
        btnDesktopMode.setVisibility(visibility);
        btnDesktopMode.setEnabled(state.enabled || inspect);
        if (state.reasonRes != null && !inspect) {
            tvDesktopReason.setText(getContext().getString(state.reasonRes));
            tvDesktopReason.setVisibility(visibility);
        } else {
            tvDesktopReason.setVisibility(View.GONE);
        }
    }

    /**
     * Repaints the whole panel (chrome plus every bound session row) from the
     * active theme tokens. Called at build time and again on theme change.
     */
    public void applyTheme(AppTheme theme) {
        if (theme == null) return;
        applyTheme(theme, TerminalChrome.resolve(getContext(), theme));
    }

    public void applyTheme(AppTheme theme, TerminalChrome chrome) {
        this.theme = theme;
        this.chrome = chrome;
        Oe3ColorTokens colors = chrome.getColors();
        statusError = colors.getError();
        if (workspaceChrome) {
            // One bounded, opaque L0 panel. No sampling of terminal text or IME frames.
            setBackground(createPillBackground(colors.getSurface(), colors.getDivider()));
        } else setBackgroundColor(effectiveSurface());
        if (closeMessage != null) closeMessage.setTextColor(colors.getOnSurface());
        tvHeader.setTextColor(colors.getOnSurface());
        tvHeaderSubtitle.setTextColor(colors.getOnSurfaceVariant());
        tvDesktopReason.setTextColor(colors.getOnSurfaceVariant());
        tvSessionCount.setTextColor(colors.getOnSurfaceVariant());
        int surface = colors.getSurface();
        int primary = colors.getPrimary();
        OeLegacyViewStyle.terminalAction(btnNewTerminal, chrome, primary,
                ThemeColors.INSTANCE.onColor(primary), R.drawable.ic_sym_terminal);
        OeLegacyViewStyle.terminalAction(btnDesktopMode, chrome,
                ThemeColors.INSTANCE.blend(surface, primary, .14f), primary, R.drawable.ic_sym_desktop_windows);
        OeLegacyViewStyle.terminalAction(btnCollapse, chrome, surface, colors.getOnSurface());
        if (closeActions != null) {
            OeLegacyViewStyle.terminalAction((Button) closeActions.getChildAt(0), chrome, surface, colors.getOnSurface());
            OeLegacyViewStyle.terminalAction((Button) closeActions.getChildAt(1), chrome,
                    statusError, ThemeColors.INSTANCE.onColor(statusError));
        }
        adapter.notifyDataSetChanged();
        if (workspaceChrome) bindWorkspaceRows(adapter.items);
    }

    private void bindWorkspaceRows(List<TerminalSessionInstance> sessions) {
        while (workspaceHolders.size() > sessions.size()) {
            SessionViewHolder tail = workspaceHolders.remove(workspaceHolders.size()-1);
            workspaceRows.removeView(tail.itemView);
        }
        for (int i=0; i<sessions.size(); i++) {
            if (i == workspaceHolders.size()) {
                SessionViewHolder holder = new SessionViewHolder(getContext());
                workspaceHolders.add(holder);
                workspaceRows.addView(holder.itemView);
            }
            workspaceHolders.get(i).bind(sessions.get(i));
        }
    }

    /** Keeps the audit's alpha-capsule pattern: token RGB under a fixed alpha. */
    private static int alphaDerive(int token, int alphaBits) {
        return (token & 0x00FFFFFF) | alphaBits;
    }

    /** Surface token composited to the user's chosen UI surface opacity (W-C.2). */
    private int effectiveSurface() {
        return SurfaceOpacity.INSTANCE.applyOpacity(chrome.getColors().getSurface(), chrome.getOpacity());
    }

    private final class SessionListAdapter extends RecyclerView.Adapter<SessionViewHolder> {
        private final List<TerminalSessionInstance> items = new ArrayList<>();

        public void setSessions(List<TerminalSessionInstance> sessions) {
            items.clear();
            if (sessions != null) {
                items.addAll(sessions);
            }
            notifyDataSetChanged();
            if (workspaceChrome) bindWorkspaceRows(items);
        }

        @NonNull
        @Override
        public SessionViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new SessionViewHolder(parent.getContext());
        }

        @Override
        public void onBindViewHolder(@NonNull SessionViewHolder holder, int position) {
            holder.bind(items.get(position));
        }

        @Override
        public int getItemCount() {
            return items.size();
        }
    }

    private final class SessionViewHolder extends RecyclerView.ViewHolder {
        private final TextView tvStatusDot;
        private final TextView tvTitle;
        private final TextView tvCommandState;
        private final TextView tvActiveBadge;
        private final Button btnClose;

        public SessionViewHolder(Context context) {
            super(new LinearLayout(context));
            LinearLayout row = (LinearLayout) itemView;
            row.setOrientation(HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            // The close target sets the row height and supplies its vertical space.
            row.setPadding(dpToPx(10), 0, dpToPx(10), 0);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            rowLp.setMargins(0, dpToPx(2), 0, dpToPx(2));
            row.setLayoutParams(rowLp);

            // Status indicator dot
            tvStatusDot = new TextView(context);
            tvStatusDot.setText("● ");
            tvStatusDot.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            row.addView(tvStatusDot);

            // Title
            tvTitle = new TextView(context);
            tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            tvTitle.setTypeface(OeLegacyViewStyle.monoTypeface(context, Typeface.BOLD));
            LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.0f);
            LinearLayout labels = new LinearLayout(context);
            labels.setOrientation(VERTICAL);
            labels.addView(tvTitle);
            tvCommandState = new TextView(context);
            tvCommandState.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            labels.addView(tvCommandState);
            row.addView(labels, titleLp);

            // Active badge
            tvActiveBadge = new TextView(context);
            tvActiveBadge.setText("当前");
            tvActiveBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            tvActiveBadge.setTypeface(OeLegacyViewStyle.monoTypeface(context, Typeface.BOLD));
            tvActiveBadge.setPadding(dpToPx(6), dpToPx(2), dpToPx(6), dpToPx(2));
            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            badgeLp.setMargins(dpToPx(6), 0, dpToPx(8), 0);
            row.addView(tvActiveBadge, badgeLp);

            // Close button
            btnClose = new Button(context);
            OeLegacyViewStyle.action(btnClose, ButtonSize.COMPACT);
            btnClose.setText("✕");
            btnClose.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            btnClose.setTypeface(OeLegacyViewStyle.monoTypeface(context, Typeface.BOLD));
            int touchTarget = context.getResources().getDimensionPixelSize(R.dimen.oe_btn_h_secondary);
            row.addView(btnClose, new LinearLayout.LayoutParams(touchTarget, touchTarget));
        }

        public void bind(TerminalSessionInstance session) {
            tvTitle.setText(session.getTitle());
            TerminalSessionInstance selected = sessionsManager.getActiveSession(instanceId);
            boolean isActive = selected != null && selected.getSessionId().equals(session.getSessionId());
            boolean connected = connectedSession != null ? connectedSession.test(session)
                    : io.github.nyzeep.orchestella.PersistentTerminalSessionPool.getInstance().hasActiveSession(instanceId);
            boolean primary = connectedSession != null && session == sessionsManager.getPrimarySession(instanceId);
            btnClose.setVisibility(primary ? GONE : VISIBLE);
            btnClose.setEnabled(!primary);
            tvCommandState.setVisibility(workspaceChrome ? VISIBLE : GONE);
            if (workspaceChrome) {
                var status = connected ? session.getScreenModel().reportedShellStatus() : null;
                Integer exit = status == null ? null : status.exitCode();
                int label = status == null ? R.string.terminal_workspace_offline
                        : status.executing() ? R.string.terminal_workspace_running
                        : exit == null ? R.string.terminal_workspace_connected
                        : exit == 0 ? R.string.terminal_workspace_ok : R.string.terminal_workspace_error;
                tvCommandState.setText(label == R.string.terminal_workspace_error
                        ? getContext().getString(label, exit) : getContext().getString(label));
                int semanticInk = exit == null ? chrome.getColors().getOnSurfaceVariant()
                        : exit == 0 ? chrome.getColors().getPrimary() : statusError;
                tvCommandState.setTextColor(ThemeColors.INSTANCE.readable(semanticInk, chrome.getColors().getSurface(), 4.5));
                android.graphics.drawable.Drawable icon = distroId == null ? null :
                        androidx.core.content.ContextCompat.getDrawable(getContext(),
                        io.github.nyzeep.orchestella.DistroIconHelper.getIconRes(distroId));
                if (icon != null) icon.setBounds(0, 0, dpToPx(18), dpToPx(18));
                tvStatusDot.setText(icon == null ? "● " : "");
                tvStatusDot.setCompoundDrawablesRelative(icon, null, null, null);
                tvStatusDot.setCompoundDrawablePadding(dpToPx(4));
            } else {
                tvStatusDot.setText("● ");
                tvStatusDot.setCompoundDrawablesRelative(null, null, null, null);
            }
            Oe3ColorTokens colors = chrome.getColors();
            tvStatusDot.setTextColor(connected ? colors.getAccent() : colors.getOnSurfaceVariant());
            tvStatusDot.setContentDescription(connected ? "Shell 已连接" : "Shell 已离线");
            itemView.setContentDescription("切换到会话 " + session.getTitle() +
                    (workspaceChrome ? "，" + tvCommandState.getText() : ""));
            btnClose.setContentDescription(itemView.getContext().getString(R.string.terminal_drawer_close_title)
                    + " " + session.getTitle());

            int rowFill = colors.getSurface();
            if (isActive) {
                tvActiveBadge.setVisibility(View.VISIBLE);
                // Session 19 (T-B.2): drawer rows are surfaces too — the row fill
                // goes through the same opacity token as the panel behind it.
                rowFill = ThemeColors.INSTANCE.blend(rowFill, colors.getPrimary(), 0.20f);
                int ink = ThemeColors.INSTANCE.readable(colors.getPrimary(), rowFill, 4.5);
                itemView.setBackground(chrome.surface(
                        SurfaceOpacity.INSTANCE.applyOpacity(rowFill, chrome.getOpacity()), chrome.getRadiusPx(), ink));
                tvTitle.setTextColor(ink);
                // A recycled holder may have been created with a different accent.
                tvActiveBadge.setTextColor(ink);
                tvActiveBadge.setBackground(createPillBackground(
                        alphaDerive(colors.getPrimary(), 0x33000000), colors.getPrimary()));
            } else {
                tvActiveBadge.setVisibility(View.GONE);
                itemView.setBackground(createPillBackground(effectiveSurface(), android.graphics.Color.TRANSPARENT));
                tvTitle.setTextColor(colors.getOnSurface());
            }
            OeLegacyViewStyle.terminalAction(btnClose, chrome, rowFill, statusError);

            itemView.setOnClickListener(v -> {
                if (callback != null) {
                    callback.onSessionSelected(session);
                }
            });

            itemView.setOnLongClickListener(v -> {
                showRenameDialog(session);
                return true;
            });

            btnClose.setOnClickListener(v -> {
                if (workspaceChrome) requestViewClose(session);
                else showCloseConfirmDialog(session);
            });
        }

        private void showRenameDialog(TerminalSessionInstance session) {
            Context ctx = itemView.getContext();
            OeDialogs.input(
                    ctx,
                    ctx.getString(io.github.nyzeep.orchestella.R.string.terminal_drawer_rename_title),
                    null,
                    session.getTitle(),
                    "确定",
                    "取消",
                    false,
                    false,
                    raw -> {
                        String newTitle = raw.trim();
                        if (!newTitle.isEmpty() && callback != null) {
                            callback.onSessionRenamed(session, newTitle);
                        }
                    });
        }

        private void showCloseConfirmDialog(TerminalSessionInstance session) {
            Context ctx = itemView.getContext();
            OeDialogs.confirm(
                    ctx,
                    ctx.getString(io.github.nyzeep.orchestella.R.string.terminal_drawer_close_title),
                    ctx.getString(R.string.terminal_workspace_close, session.getTitle()),
                    "关闭",
                    "取消",
                    true,
                    () -> {
                        if (callback != null) {
                            callback.onSessionClosed(session);
                        }
                    });
        }
    }

    private int dpToPx(int dp) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, dp, getResources().getDisplayMetrics());
    }

    private GradientDrawable createPillBackground(int fillColor, int strokeColor) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setColor(fillColor);
        gd.setCornerRadius(chrome.getRadiusPx());
        gd.setStroke(2, strokeColor);
        return gd;
    }
}
