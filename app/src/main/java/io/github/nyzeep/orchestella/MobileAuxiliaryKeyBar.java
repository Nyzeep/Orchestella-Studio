package io.github.nyzeep.orchestella;

import android.content.Context;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import androidx.core.graphics.ColorUtils;
import io.github.nyzeep.orchestella.StickyModifierStateMachine.Modifier;
import io.github.nyzeep.orchestella.StickyModifierStateMachine.State;
import io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle;
import io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle.ButtonSize;
import io.github.nyzeep.orchestella.ui.design.components.TerminalChrome;
import io.github.nyzeep.orchestella.ui.theme.AppTheme;
import io.github.nyzeep.orchestella.ui.theme.SurfaceOpacity;
import io.github.nyzeep.orchestella.ui.theme.ThemeApplier;
import io.github.nyzeep.orchestella.ui.theme.ThemeColors;
import io.github.nyzeep.orchestella.ui.theme.ThemeStore;
import java.util.ArrayList;
import java.util.List;

/**
 * Auxiliary keys docked above the soft keyboard. A short primary strip and a
 * fixed disclosure keep less common keys out of the main scrolling path.
 * Provides high-frequency developer keys (ESC, TAB, CTRL, ALT, |, -, /, ~, $, \, arrows)
 * and coordinates with {@link StickyModifierStateMachine}.
 */
public class MobileAuxiliaryKeyBar extends LinearLayout {

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private TerminalInputSink inputSink;
    private StickyModifierStateMachine stateMachine;
    private InteractiveTerminalEngine terminalEngine;
    private ModernTerminalView terminalView;
    private Runnable commandEntryAction;
    private Runnable newSessionAction;
    private java.util.function.BooleanSupplier newSessionAvailable;
    private Button newSession;
    private AppTheme theme;
    private TerminalChrome chrome;
    private int keySurface;
    private boolean workspaceRail;
    private boolean canExpand = true;
    private LinearLayout extraKeys;
    private Button disclosure;
    private final List<LinearLayout> extraPages = new ArrayList<>();

    /** Keeps the classic two-row layout available without replacing the input connection. */
    public void setWorkspaceRailEnabled(boolean enabled) {
        if (workspaceRail == enabled) return;
        workspaceRail = enabled;
        extraKeys = null;
        disclosure = null;
        newSession = null;
        extraPages.clear();
        removeAllViews();
        init(getContext());
        if (stateMachine != null) {
            updateModifierVisual(Modifier.CTRL, stateMachine.getState(Modifier.CTRL));
            updateModifierVisual(Modifier.ALT, stateMachine.getState(Modifier.ALT));
        }
    }
    public void setCommandEntryAction(Runnable action) { commandEntryAction = action; }
    public void setNewSessionAction(Runnable action, java.util.function.BooleanSupplier available) {
        newSessionAction = action;
        newSessionAvailable = available;
        refreshNewSessionAction();
    }

    public void refreshNewSessionAction() {
        if (newSession == null) return;
        newSession.setVisibility(newSessionAction == null ? GONE : VISIBLE);
        boolean available = newSessionAvailable != null && newSessionAvailable.getAsBoolean();
        newSession.setEnabled(available);
        newSession.setAlpha(available ? 1f : .56f);
        newSession.setContentDescription(getContext().getString(available
                ? R.string.terminal_session_create : R.string.terminal_session_unavailable));
    }
    private final StickyModifierStateMachine.Listener modifierListener = (modifier, state) -> {
        if (Looper.myLooper() == Looper.getMainLooper()) updateModifierVisual(modifier, state);
        else mainHandler.post(() -> updateModifierVisual(modifier, state));
    };

    public void setTerminalView(ModernTerminalView view) { terminalView = view; }

    private Button btnCtrl;
    private Button btnAlt;

    /**
     * Dynamically calculates target bottom padding for the auxiliary key bar.
     * When the soft keyboard (IME) is visible (imeBottom > 0), the bar docks exactly
     * on top of the keyboard. When hidden, it docks cleanly above the system navigation bar.
     */
    public static int calculateTargetBottomPadding(int imeBottom, int navBottom) {
        if (imeBottom > 0) {
            return imeBottom;
        }
        return Math.max(0, navBottom);
    }

    /**
     * Binds WindowInsets listener to this view to dynamically update bottom padding with IME.
     */
    public void bindWindowInsets() {
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(this, (v, insets) -> {
            androidx.core.graphics.Insets imeInsets = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime());
            androidx.core.graphics.Insets navInsets = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars());
            int targetBottomPadding = calculateTargetBottomPadding(imeInsets.bottom, navInsets.bottom);
            v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(), targetBottomPadding);
            return insets;
        });
    }

    public void setTerminalEngine(InteractiveTerminalEngine terminalEngine) {
        this.terminalEngine = terminalEngine;
    }

    public InteractiveTerminalEngine getTerminalEngine() {
        return terminalEngine;
    }

    public MobileAuxiliaryKeyBar(Context context) {
        super(context);
        init(context);
    }

    public MobileAuxiliaryKeyBar(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public MobileAuxiliaryKeyBar(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context);
    }

    public void setInputSink(TerminalInputSink inputSink) {
        this.inputSink = inputSink;
    }

    public void setStateMachine(StickyModifierStateMachine stateMachine) {
        if (this.stateMachine != null) this.stateMachine.removeListener(modifierListener);
        this.stateMachine = stateMachine;
        if (stateMachine != null) {
            stateMachine.addListener(modifierListener);
        }
        updateModifierVisual(Modifier.CTRL, stateMachine == null ? State.OFF : stateMachine.getState(Modifier.CTRL));
        updateModifierVisual(Modifier.ALT, stateMachine == null ? State.OFF : stateMachine.getState(Modifier.ALT));
    }

    public StickyModifierStateMachine getStateMachine() {
        return stateMachine;
    }

    private void init(Context context) {
        ThemeApplier.setRole(this, ThemeApplier.Role.PRESERVE);
        theme = new ThemeStore(context).resolve();
        setOrientation(VERTICAL);
        int gap = getResources().getDimensionPixelSize(R.dimen.oe_space_xs);
        int touchTarget = getResources().getDimensionPixelSize(R.dimen.oe_btn_h_secondary);
        if (workspaceRail) {
            LinearLayout primary = new LinearLayout(context);
            primary.setBaselineAligned(false);
            HorizontalScrollView scroll = new HorizontalScrollView(context);
            scroll.setFocusable(false);
            scroll.setHorizontalFadingEdgeEnabled(true);
            scroll.setFadingEdgeLength(gap * 3);
            LinearLayout keys = new LinearLayout(context);
            keys.setGravity(Gravity.CENTER_VERTICAL);
            keys.setBaselineAligned(false);
            int railKeyMargin = Math.round(3f * getResources().getDisplayMetrics().density);
            keys.setPaddingRelative(railKeyMargin, 0, railKeyMargin, 0);
            addRailKeyButton(keys, "ESC", railKeyMargin, v -> pressEsc());
            addRailKeyButton(keys, "TAB", railKeyMargin, v -> pressTab());
            btnCtrl = addRailKeyButton(keys, "CTRL", railKeyMargin, v -> pressCtrl());
            btnAlt = addRailKeyButton(keys, "ALT", railKeyMargin, v -> pressAlt());
            addRailKeyButton(keys, "←", railKeyMargin, v -> pressLeft()).setContentDescription(context.getString(R.string.terminal_rail_left));
            addRailKeyButton(keys, "↓", railKeyMargin, v -> pressDown()).setContentDescription(context.getString(R.string.terminal_rail_down));
            addRailKeyButton(keys, "↑", railKeyMargin, v -> pressUp()).setContentDescription(context.getString(R.string.terminal_rail_up));
            addRailKeyButton(keys, "→", railKeyMargin, v -> pressRight()).setContentDescription(context.getString(R.string.terminal_rail_right));
            addRailKeyButton(keys, "PASTE", railKeyMargin, v -> pressPaste());
            scroll.addView(keys, new HorizontalScrollView.LayoutParams(LayoutParams.WRAP_CONTENT, touchTarget));
            primary.addView(scroll, new LayoutParams(0, touchTarget, 1f));
            disclosure = addKeyButton(primary, context.getString(R.string.terminal_rail_expand),
                    v -> setExpanded(!isExpanded()));
            LayoutParams disclosureLp = (LayoutParams) disclosure.getLayoutParams();
            disclosureLp.setMarginStart(gap);
            disclosureLp.setMarginEnd(gap / 2);
            disclosure.setLayoutParams(disclosureLp);
            addView(primary, new LayoutParams(LayoutParams.MATCH_PARENT, touchTarget));

            // No popup or overlay: requesting a second row resizes the VT grid via
            // the same measured-height path as the IME, preserving scroll position.
            extraKeys = new LinearLayout(context);
            extraKeys.setOrientation(VERTICAL);
            addView(extraKeys, new LayoutParams(LayoutParams.MATCH_PARENT, touchTarget));
            LinearLayout categories = extraPage(null, touchTarget);
            newSession = addPrimaryKey(categories, context.getString(R.string.terminal_session_short), v -> {
                if (newSessionAction != null && newSessionAvailable != null
                        && newSessionAvailable.getAsBoolean()) newSessionAction.run();
            });
            refreshNewSessionAction();
            LinearLayout edit = extraPage(context.getString(R.string.terminal_rail_edit), touchTarget);
            LinearLayout move = extraPage(context.getString(R.string.terminal_rail_move), touchTarget);
            LinearLayout symbols = extraPage(context.getString(R.string.terminal_rail_symbols), touchTarget);
            LinearLayout functions = extraPage(context.getString(R.string.terminal_rail_functions), touchTarget);
            int[] titles = {R.string.terminal_rail_edit, R.string.terminal_rail_move,
                    R.string.terminal_rail_symbols, R.string.terminal_rail_functions};
            for (int index = 0; index < titles.length; index++) {
                int page = index + 1;
                addPrimaryKey(categories, context.getString(titles[index]), v -> showExtraPage(page));
            }
            addKeyButton(edit, "CLEAR", v -> pressClr());
            addKeyButton(move, context.getString(R.string.terminal_rail_previous), v -> navigateBlock(true));
            addKeyButton(move, context.getString(R.string.terminal_rail_next), v -> navigateBlock(false));
            addTools(edit, move, symbols, functions, false);
            setExpanded(false);
            applyTheme(theme);
            return;
        }
        LinearLayout rows = new LinearLayout(context);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(0, gap, 0, gap);

        // Fill the width when possible. Narrow windows can scroll the row at its natural width.
        HorizontalScrollView primaryScroll = new HorizontalScrollView(context);
        primaryScroll.setFillViewport(true);
        primaryScroll.setFocusable(false);
        LinearLayout primary = new LinearLayout(context);
        primary.setBaselineAligned(false);
        primary.setPaddingRelative(gap, 0, gap, 0);
        addPrimaryKey(primary, "ESC", v -> pressEsc());
        addPrimaryKey(primary, "TAB", v -> pressTab());
        btnCtrl = addPrimaryKey(primary, "CTRL", v -> pressCtrl());
        btnAlt = addPrimaryKey(primary, "ALT", v -> pressAlt());
        Button clear = addPrimaryKey(primary, "CLEAR", v -> pressClr());
        clear.setContentDescription("清屏，保留 Shell 历史并请求当前程序重绘");
        primaryScroll.addView(primary, new HorizontalScrollView.LayoutParams(LayoutParams.WRAP_CONTENT, touchTarget));
        rows.addView(primaryScroll, new LayoutParams(LayoutParams.MATCH_PARENT, touchTarget));

        LinearLayout lower = new LinearLayout(context);
        lower.setBaselineAligned(false);
        // Reserve one full tool target plus its spacing before allowing arrows to take the width.
        HorizontalScrollView navigation = new HorizontalScrollView(context) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.AT_MOST) {
                    int available = MeasureSpec.getSize(widthMeasureSpec);
                    int reservedForTools = touchTarget + 3 * gap;
                    int maxWidth = Math.max(touchTarget + gap, available - reservedForTools);
                    widthMeasureSpec = MeasureSpec.makeMeasureSpec(Math.min(maxWidth, available), MeasureSpec.AT_MOST);
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            }
        };
        navigation.setFocusable(false);
        LinearLayout arrows = new LinearLayout(context);
        arrows.setBaselineAligned(false);
        addKeyButton(arrows, "←", v -> pressLeft()).setContentDescription("光标向左");
        addKeyButton(arrows, "↓", v -> pressDown()).setContentDescription("光标向下");
        addKeyButton(arrows, "↑", v -> pressUp()).setContentDescription("光标向上");
        addKeyButton(arrows, "→", v -> pressRight()).setContentDescription("光标向右");
        navigation.addView(arrows, new HorizontalScrollView.LayoutParams(LayoutParams.WRAP_CONTENT, touchTarget));
        lower.addView(navigation, new LayoutParams(LayoutParams.WRAP_CONTENT, touchTarget));

        HorizontalScrollView secondary = new HorizontalScrollView(context);
        secondary.setFocusable(false);
        secondary.setHorizontalScrollBarEnabled(true);
        LinearLayout row = new LinearLayout(context);
        row.setBaselineAligned(false);
        row.setPaddingRelative(gap, 0, gap, 0);

        addTools(row, row, row, row, true);
        secondary.addView(row, new HorizontalScrollView.LayoutParams(LayoutParams.WRAP_CONTENT, touchTarget));
        lower.addView(secondary, new LayoutParams(0, touchTarget, 1f));
        LayoutParams lowerParams = new LayoutParams(LayoutParams.MATCH_PARENT, touchTarget);
        lowerParams.topMargin = gap;
        rows.addView(lower, lowerParams);
        addView(rows, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        applyTheme(theme);
    }

    /**
     * Repaints the bar and every key cap from the active theme tokens. Called at
     * build time and again whenever the app theme changes, so the bar no longer
     * stays on a hardcoded Dracula palette.
     */
    public void applyTheme(AppTheme theme) {
        if (theme == null) return;
        applyTheme(theme, TerminalChrome.resolve(getContext(), theme));
    }

    void applyTheme(AppTheme theme, TerminalChrome chrome) {
        this.theme = theme;
        this.chrome = chrome;
        int surface = SurfaceOpacity.INSTANCE.applyOpacity(chrome.getColors().getSurface(), chrome.getOpacity());
        setBackgroundColor(surface);
        // Keep the bar stable behind translucent keys, including during IME changes.
        keySurface = ColorUtils.compositeColors(surface,
                ColorUtils.compositeColors(surface, theme.getTerminalBackground()));
        for (Button key : collectKeys()) {
            styleKeyCap(key);
        }
    }

    private void styleKeyCap(Button key) {
        int primary = chrome.getColors().getPrimary();
        boolean modifier = key == btnCtrl || key == btnAlt;
        int fill = key.isSelected() ? primary : modifier
                ? ThemeColors.INSTANCE.blend(keySurface, primary, 0.14f) : keySurface;
        int ink = key.isSelected() ? ThemeColors.INSTANCE.onColor(primary)
                : modifier ? primary : chrome.getColors().getOnSurface();
        OeLegacyViewStyle.terminalAction(key, chrome, fill, ink);
    }

    private List<Button> collectKeys() {
        List<Button> keys = new ArrayList<>();
        collectKeys(this, keys);
        return keys;
    }

    private static void collectKeys(ViewGroup group, List<Button> out) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child instanceof Button) out.add((Button) child);
            else if (child instanceof ViewGroup) collectKeys((ViewGroup) child, out);
        }
    }

    private void navigateBlock(boolean previous) {
        boolean moved = terminalView != null && (previous
                ? terminalView.scrollToPreviousCommand() : terminalView.scrollToNextCommand());
        if (!moved) announceForAccessibility(getContext().getString(R.string.terminal_rail_no_block));
    }

    private LinearLayout extraPage(String title, int height) {
        LinearLayout page = new LinearLayout(getContext());
        page.setBaselineAligned(false);
        extraPages.add(page);
        extraKeys.addView(page, new LayoutParams(LayoutParams.MATCH_PARENT, height));
        if (title != null) {
            Button back = addKeyButton(page, "‹ " + title, v -> showExtraPage(0));
            back.setContentDescription(getContext().getString(R.string.terminal_rail_section, title));
        }
        HorizontalScrollView scroll = new HorizontalScrollView(getContext());
        scroll.setFocusable(false);
        scroll.setFillViewport(true);
        LinearLayout keys = new LinearLayout(getContext());
        keys.setBaselineAligned(false);
        scroll.addView(keys, new HorizontalScrollView.LayoutParams(LayoutParams.WRAP_CONTENT, height));
        page.addView(scroll, new LayoutParams(0, height, 1f));
        return keys;
    }

    private void showExtraPage(int index) {
        for (int i = 0; i < extraPages.size(); i++) {
            extraPages.get(i).setVisibility(i == index ? VISIBLE : GONE);
        }
    }

    boolean isExpanded() { return extraKeys != null && extraKeys.getVisibility() == VISIBLE; }

    void setExpansionAvailable(boolean available) {
        canExpand = available;
        if (!available && isExpanded()) setExpanded(false);
    }

    void collapseTools() {
        if (isExpanded()) setExpanded(false);
    }

    private void setExpanded(boolean expanded) {
        if (expanded) refreshNewSessionAction();
        if (expanded && !canExpand) {
            android.widget.Toast.makeText(getContext(), R.string.terminal_rail_no_space,
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        showExtraPage(0);
        extraKeys.setVisibility(expanded ? VISIBLE : GONE);
        disclosure.setText(expanded ? R.string.terminal_rail_collapse : R.string.terminal_rail_expand);
        disclosure.setContentDescription(getContext().getString(expanded
                ? R.string.terminal_rail_collapse_desc : R.string.terminal_rail_expand_desc));
        disclosure.setSelected(expanded);
        if (chrome != null) styleKeyCap(disclosure);
    }

    private void addTools(LinearLayout row, LinearLayout move, LinearLayout symbols,
            LinearLayout functions, boolean includePaste) {
        addKeyButton(row, "命令", v -> { if (commandEntryAction != null) commandEntryAction.run(); });
        // ^C (Interrupt/Break)
        addKeyButton(row, "^C", v -> pressCtrlC());

        // ^Z (Suspend/Background)
        addKeyButton(row, "^Z", v -> pressCtrlZ());

        // ^D (EOF/Logout)
        addKeyButton(row, "^D", v -> pressCtrlD());

        // ^A / ^E (tmux / Line start & end)
        addKeyButton(row, "^A", v -> pressCtrlA());
        addKeyButton(row, "^E", v -> pressCtrlE());

        addKeyButton(row, "^L", v -> sendControl('\u000c'));
        addKeyButton(row, "COPY", v -> { if (terminalView != null) terminalView.copySelection(); });
        if (includePaste) addKeyButton(row, "PASTE", v -> pressPaste());

        // HOME / END (Line boundary cursor jumps)
        addKeyButton(move, "HOME", v -> pressHome());
        addKeyButton(move, "END", v -> pressEnd());

        // Symbols: `, |, ~, $, /, \, -, &, _, =, :, ;
        addKeyButton(symbols, "`", v -> pressSymbol("`"));
        addKeyButton(symbols, "|", v -> pressSymbol("|"));
        addKeyButton(symbols, "~", v -> pressSymbol("~"));
        addKeyButton(symbols, "$", v -> pressSymbol("$"));
        addKeyButton(symbols, "/", v -> pressSymbol("/"));
        addKeyButton(symbols, "\\", v -> pressSymbol("\\"));
        addKeyButton(symbols, "-", v -> pressSymbol("-"));
        addKeyButton(symbols, "_", v -> pressSymbol("_"));
        addKeyButton(symbols, "&", v -> pressSymbol("&"));
        addKeyButton(symbols, "=", v -> pressSymbol("="));
        addKeyButton(symbols, ":", v -> pressSymbol(":"));
        addKeyButton(symbols, ";", v -> pressSymbol(";"));

        addKeyButton(move, "PGUP", v -> sendKey(android.view.KeyEvent.KEYCODE_PAGE_UP));
        addKeyButton(move, "PGDN", v -> sendKey(android.view.KeyEvent.KEYCODE_PAGE_DOWN));
        for (int index = 0; index < 12; index++) {
            final int key = android.view.KeyEvent.KEYCODE_F1 + index;
            addKeyButton(functions, "F" + (index + 1), v -> sendKey(key));
        }
    }

    private boolean sendKey(int keyCode) {
        if (terminalView != null) return terminalView.sendTerminalKey(keyCode);
        return inputSink != null && new TerminalInputConnection(inputSink, stateMachine)
                .sendKey(android.view.KeyEvent.ACTION_DOWN, keyCode);
    }

    private void sendControl(char value) {
        if (terminalView != null) terminalView.sendTerminalText(String.valueOf(value));
        else if (inputSink != null) new TerminalInputConnection(inputSink, stateMachine).commitText(String.valueOf(value), 1);
    }

    public void pressEsc() { sendKey(android.view.KeyEvent.KEYCODE_ESCAPE); }

    public void pressTab() { sendKey(android.view.KeyEvent.KEYCODE_TAB); }

    public void pressCtrl() {
        if (stateMachine != null) {
            stateMachine.onModifierClicked(Modifier.CTRL);
        }
    }

    public void pressAlt() {
        if (stateMachine != null) {
            stateMachine.onModifierClicked(Modifier.ALT);
        }
    }

    public void pressCtrlC() { sendControl('\u0003'); }
    public void pressCtrlZ() { sendControl('\u001a'); }
    public void pressCtrlD() { sendControl('\u0004'); }
    public void pressCtrlA() { sendControl('\u0001'); }
    public void pressCtrlE() { sendControl('\u0005'); }
    public void pressClr() {
        if (terminalView != null) terminalView.clearVisibleScreen();
        else sendControl('\u000c');
    }

    public void pressPaste() {
        if (terminalView != null) terminalView.pasteFromClipboard();
    }

    public void pressHome() { sendKey(android.view.KeyEvent.KEYCODE_MOVE_HOME); }
    public void pressEnd() { sendKey(android.view.KeyEvent.KEYCODE_MOVE_END); }
    public void pressUp() { sendKey(android.view.KeyEvent.KEYCODE_DPAD_UP); }
    public void pressDown() { sendKey(android.view.KeyEvent.KEYCODE_DPAD_DOWN); }
    public void pressLeft() { sendKey(android.view.KeyEvent.KEYCODE_DPAD_LEFT); }
    public void pressRight() { sendKey(android.view.KeyEvent.KEYCODE_DPAD_RIGHT); }

    public void pressSymbol(String symbol) {
        if (terminalView != null) terminalView.sendTerminalText(symbol);
        else if (inputSink != null) new TerminalInputConnection(inputSink, stateMachine).commitText(symbol, 1);
    }

    private Button addPrimaryKey(LinearLayout row, String label, OnClickListener listener) {
        Button button = addKeyButton(row, label, listener);
        ((LayoutParams) button.getLayoutParams()).weight = 1f;
        return button;
    }

    private Button addRailKeyButton(LinearLayout container, String label, int horizontalMargin,
            OnClickListener listener) {
        Button btn = addKeyButton(container, label, listener);
        LayoutParams lp = (LayoutParams) btn.getLayoutParams();
        lp.setMargins(horizontalMargin, 0, horizontalMargin, 0);
        btn.setLayoutParams(lp);
        return btn;
    }

    private Button addKeyButton(LinearLayout container, String label, OnClickListener listener) {
        Context context = getContext();
        Button btn = new Button(context);
        OeLegacyViewStyle.action(btn, ButtonSize.TERMINAL);
        btn.setText(label);
        btn.setTypeface(OeLegacyViewStyle.monoTypeface(context, Typeface.BOLD));
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        btn.setSingleLine(true);
        btn.setGravity(Gravity.CENTER);
        btn.setFocusable(false);
        btn.setFocusableInTouchMode(false);
        btn.setContentDescription(label);

        int padding = getResources().getDimensionPixelSize(R.dimen.oe_space_xs);
        btn.setPaddingRelative(padding, btn.getPaddingTop(), padding, btn.getPaddingBottom());
        int touchTarget = getResources().getDimensionPixelSize(R.dimen.oe_btn_h_secondary);
        LayoutParams lp = new LayoutParams(LayoutParams.WRAP_CONTENT, touchTarget);
        int margin = padding / 2;
        lp.setMargins(margin, 0, margin, 0);

        btn.setOnClickListener(v -> {
            if (workspaceRail) v.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
            listener.onClick(v);
        });
        container.addView(btn, lp);
        return btn;
    }

    private void updateModifierVisual(Modifier modifier, State state) {
        Button targetBtn = (modifier == Modifier.CTRL) ? btnCtrl : btnAlt;
        if (targetBtn == null) {
            return;
        }

        boolean selected = state != State.OFF;
        boolean changed = targetBtn.isSelected() != selected;
        targetBtn.setSelected(selected);
        targetBtn.setContentDescription(modifier.name() + (state == State.LATCHED ? "，下一键生效"
                : state == State.LOCKED ? "，已锁定" : "，未启用"));
        if (changed) styleKeyCap(targetBtn);
    }
}
