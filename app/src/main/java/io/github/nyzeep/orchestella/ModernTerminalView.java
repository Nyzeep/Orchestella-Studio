package io.github.nyzeep.orchestella;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Layout;
import android.text.Selection;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.text.style.UnderlineSpan;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.ActionMode;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import io.github.nyzeep.orchestella.terminal.TerminalCanvasAccessibilityHelper;
import io.github.nyzeep.orchestella.terminal.TerminalCanvasRenderer;
import io.github.nyzeep.orchestella.terminal.TerminalBellFeedback;
import io.github.nyzeep.orchestella.terminal.TerminalPasteGuard;
import io.github.nyzeep.orchestella.terminal.TerminalScreenModel;
import io.github.nyzeep.orchestella.terminal.TerminalScreenModel.Snapshot.CommandBlockSpan;
import io.github.nyzeep.orchestella.terminal.TerminalScrollState;
import io.github.nyzeep.orchestella.terminal.TerminalSelectionGeometry;
import io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle;
import io.github.nyzeep.orchestella.ui.design.components.TerminalChrome;

/** Selectable, bounded VT screen with a single input path for IME, hardware and extra keys. */
public class ModernTerminalView extends ScrollView {
    private static final long FLUSH_INTERVAL_MS = 32L;
    private static final int SELECTION_HANDLE_RADIUS_DP = 4;
    private static final int SELECTION_HANDLE_GAP_DP = 1;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private TerminalScreenModel screen = new TerminalScreenModel(80, 24);
    private boolean sessionScreen;
    private boolean sessionRenderPending;
    private boolean synchronizedOutputTimeoutScheduled;
    private final Runnable synchronizedOutputTimeout = () -> {
        synchronizedOutputTimeoutScheduled = false;
        renderScreen(false);
    };
    private final java.util.concurrent.ConcurrentLinkedQueue<String> pendingChunks =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.concurrent.atomic.AtomicBoolean flushScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private final Runnable flushTask = this::flushPendingOutput;
    private TranscriptView transcriptView;
    // Cursor blink repaints at 2 Hz for the whole session; a full-view invalidate here forces
    // the TextView stack to redraw thousands of transcript lines twice a second. Track the
    // on-screen cursor bar instead and invalidate only its damage rect (old ∪ new position).
    private final Rect lastCursorRect = new Rect();
    private final Rect cursorScratchRect = new Rect();
    private TerminalInputSink inputSink;
    private StickyModifierStateMachine stickyStateMachine;
    private TerminalInputConnection currentInputConnection;
    // A rail/hardware event can construct a local connection before Android
    // asks for a new editor. Only onCreateInputConnection publishes one to IME.
    private TerminalInputConnection publishedEditor;
    private boolean editorForeground = true;
    private boolean showKeyboardRequested;
    private final Runnable reconcileEditorTask = this::reconcileEditor;
    private boolean inputEnabled = true;
    private boolean pasteConfirmationVisible;
    private long pasteTargetGeneration;
    private final TerminalCompositionOverlay compositionOverlay = new TerminalCompositionOverlay();
    private final TerminalBellFeedback bellFeedback = new TerminalBellFeedback(this);
    private boolean bellForeground;
    private final TerminalScrollState scrollState = new TerminalScrollState();
    private TerminalScrollState alternateScrollState;
    private boolean selecting;
    private boolean viewportRestorePending;
    private HistoryPosition pendingHistoryPosition;
    private HistoryPosition pendingAlternatePosition;
    private boolean restoringViewport;
    private boolean userScrollAnimation;
    private boolean ignoreTouchUntilDown;
    private long lastDisplayEpoch;
    private android.view.ActionMode selectionActionMode;
    private final Runnable restoreViewportTask = this::restoreViewport;
    private final Runnable resumeAfterSelectionTask = this::resumeAfterSelection;
    private final Runnable focusAfterTapTask = this::requestTerminalFocus;
    private final Runnable finishUserScrollTask = () -> {
        userScrollAnimation = false;
        renderScreen();
    };
    private boolean cursorEnabled = true;
    private boolean cursorVisible = true;
    private boolean cursorBlinkEnabled = true;
    private boolean cursorBlinkRunning;
    private boolean presentedCursorVisible = true;
    private boolean presentedCursorStyleBlink = true;
    private boolean presentedAlternateScreen;
    private TerminalScreenModel.CursorShape presentedCursorShape = TerminalScreenModel.CursorShape.DEFAULT;
    private boolean suppressResponses;
    private int cursorOffset;
    private long lastEvictedHistoryRows;
    private float touchDownX;
    private float touchDownY;
    private long touchDownTime;
    private SizeListener sizeListener;
    // Keep the established PTY grid across renderer changes at the same viewport and font size.
    private boolean canvasGridSizing;
    // Terminal-only background image (below the transcript, above the solid color).
    private boolean hasBackgroundImage;
    private int scrimColor;
    // W2-02: runtime-switchable visible-row Canvas renderer. The selectable TextView
    // is kept as a fallback but only the active child is attached to the ScrollView.
    private final TerminalCanvasRenderer canvasRenderer =
            new TerminalCanvasRenderer();
    private TerminalCanvasView canvasView;
    private TerminalCanvasAccessibilityHelper canvasAccessibility;
    private boolean canvasRenderingEnabled;
    private TerminalScreenModel.Snapshot presentedSnapshot;
    private TerminalCanvasRenderer.LineModel canvasModel;
    private TerminalScreenModel.Snapshot canvasSnapshot;
    private int commandNavigationRow = -1;
    private java.util.List<TerminalScreenModel.Snapshot.CommandRange> lastCommandRanges = java.util.List.of();
    private int canvasSelectionStart;
    private int canvasSelectionEnd;
    private boolean canvasSelectionActive;
    private final CanvasSelectionGestures canvasGestures = new CanvasSelectionGestures();
    // W2-02: first-draw presentation probe closing the W1-05 chain (input submit →
    // write completed → pump appended → presented). Null in production by default;
    // armed once per content render and a single field check inside onDraw, so an
    // absent probe costs nothing.
    private java.util.function.LongConsumer presentProbe;
    private java.util.function.BooleanSupplier tracePresentation;
    private ModelPresentProbe modelPresentProbe;
    private boolean presentPending;
    private long presentedModelVersion;
    /** Optional paste gate (multi-line paste confirmation hook); false defers the paste. */
    private java.util.function.Predicate<String> pasteInterceptor;

    public interface SizeListener { void onTerminalSizeChanged(int columns, int rows); }

    interface ModelPresentProbe {
        void onPresented(TerminalScreenModel model, long nanos, long snapshotVersion,
                         TerminalScreenModel.Snapshot snapshot, int firstOffset, int endOffset);
    }

    private record HistoryPosition(int row, int offsetInRow) {}

    public ModernTerminalView(Context context) { super(context); init(context); }
    public ModernTerminalView(Context context, AttributeSet attrs) { super(context, attrs); init(context); }
    public ModernTerminalView(Context context, AttributeSet attrs, int style) { super(context, attrs, style); init(context); }

    public void setInputSink(TerminalInputSink sink) {
        if (inputSink == sink) return;
        pasteTargetGeneration++;
        inputSink = sink;
        resetInputConnection();
        restartFocusedInput();
    }

    public void setStickyStateMachine(StickyModifierStateMachine stateMachine) {
        if (stickyStateMachine == stateMachine) return;
        stickyStateMachine = stateMachine;
        resetInputConnection();
        restartFocusedInput();
    }

    public void setSizeListener(SizeListener listener) {
        sizeListener = listener;
        if (listener != null) listener.onTerminalSizeChanged(screen.columns(), screen.rows());
    }

    public void setSessionScreen(TerminalScreenModel model) {
        pasteTargetGeneration++;
        bellFeedback.setActiveScreen(null);
        canvasGestures.cancel();
        resetInputConnection();
        if (selectionActionMode != null) selectionActionMode.finish();
        if (model != null && sessionScreen && screen == model) {
            updateTerminalSize();
            renderScreen();
            restartFocusedInput();
            updateBellScreen();
            return;
        }
        sessionScreen = model != null;
        screen = model != null ? model : new TerminalScreenModel(screen.columns(), screen.rows());
        if (canvasSelectionActive) clearCanvasSelection();
        clearPresentedScreen();
        scrollState.follow();
        pendingHistoryPosition = null;
        lastDisplayEpoch = screen.displayEpoch();
        lastEvictedHistoryRows = 0;
        pendingChunks.clear();
        sessionRenderPending = false;
        cancelSynchronizedOutputTimeout();
        mainHandler.removeCallbacks(flushTask);
        flushScheduled.set(false);
        if (!sessionScreen) screen.setResponseSink(response -> {
            if (!suppressResponses && inputEnabled && inputSink != null) inputSink.sendText(response);
        });
        updateTerminalSize();
        renderScreen();
        restartFocusedInput();
        updateBellScreen();
    }

    public int getTerminalColumns() { return screen.columns(); }
    public int getTerminalRows() { return screen.rows(); }
    public TerminalInputConnection getCurrentInputConnection() { return ensureInputConnection(); }
    long pasteTargetGeneration() { return pasteTargetGeneration; }

    private boolean canWriteTerminalInput() {
        return editorForeground && inputEnabled && !pasteConfirmationVisible && inputSink != null;
    }

    private TerminalInputConnection ensureInputConnection() {
        if (!canWriteTerminalInput()) return null;
        if (currentInputConnection == null || currentInputConnection.isClosed()) {
            TerminalInputConnection connection = new TerminalInputConnection(inputSink, stickyStateMachine);
            if (currentInputConnection != null) connection.continueKeyPressesFrom(currentInputConnection);
            connection.setTerminalModes(screen::isApplicationCursorKeys, screen::isBracketedPaste);
            connection.setContextMenuHandler(this::performTerminalContextAction);
            connection.setBulkCommitHandler(this::interceptBulkImeCommit);
            connection.setInputWrittenListener(canvasGestures::resetTapSequence);
            connection.setHostCompositionCancelledListener(() -> {
                if (currentInputConnection != connection) return;
                connection.retireForImeRestart();
                // Preserve hardware key state across the IME restart. All text
                // and callbacks from this retired binding are discarded.
                restartFocusedInput();
            });
            connection.setComposingListener((text, cursor) -> {
                if (connection == currentInputConnection) {
                    boolean show = !selecting && isFocused() && (!isAttachedToWindow() || hasWindowFocus());
                    if (compositionOverlay.update(show ? text : "", show ? cursor : 0)) {
                        if (show) canvasGestures.resetTapSequence();
                        invalidateActiveView();
                    }
                }
            });
            currentInputConnection = connection;
        }
        return currentInputConnection;
    }

    private void resetInputConnection() {
        removeCallbacks(reconcileEditorTask);
        publishedEditor = null;
        if (currentInputConnection != null) currentInputConnection.closeConnection();
        currentInputConnection = null;
        if (compositionOverlay.update("", 0)) invalidateActiveView();
    }

    private void restartFocusedInput() {
        if (!onCheckIsTextEditor() || !isFocused() || !isAttachedToWindow() || inputSink == null) return;
        // ViewRoot/IMM establish the served view *after* dispatching focus.
        // Collapse resume + window focus + session attach into one pass.
        removeCallbacks(reconcileEditorTask);
        post(reconcileEditorTask);
    }

    private void reconcileEditor() {
        if (!isAttachedToWindow() || !isFocused() || !hasWindowFocus() || !isShown()
                || !onCheckIsTextEditor() || inputSink == null) return;
        InputMethodManager imm = getContext().getSystemService(InputMethodManager.class);
        if (imm == null) return;
        if (publishedEditor == null || publishedEditor != currentInputConnection || publishedEditor.isClosed()) {
            imm.restartInput(this);
        }
        if (showKeyboardRequested) {
            showKeyboardRequested = false;
            imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT);
        }
    }

    void setEditorForeground(boolean foreground) {
        if (editorForeground == foreground) return;
        editorForeground = foreground;
        if (foreground) restartFocusedInput();
        else releaseEditor();
    }

    private void releaseEditor() {
        removeCallbacks(focusAfterTapTask);
        showKeyboardRequested = false;
        resetInputConnection();
    }

    public void setTerminalInputEnabled(boolean enabled) {
        boolean changed = inputEnabled != enabled;
        if (changed) pasteTargetGeneration++;
        inputEnabled = enabled;
        setCursorEnabled(enabled);
        if (!enabled) {
            releaseEditor();
            InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(getWindowToken(), 0);
        } else if (changed) {
            restartFocusedInput();
        }
        updateBellScreen();
    }

    void setBellFeedbackEnabled(boolean haptic, boolean flash) { bellFeedback.setEnabled(haptic, flash); }

    void setBellForeground(boolean foreground) {
        bellForeground = foreground;
        updateBellScreen();
    }

    private void updateBellScreen() {
        bellFeedback.setActiveScreen(bellForeground && inputEnabled && sessionScreen
                && isAttachedToWindow() && hasWindowFocus() ? screen : null);
    }

    // ── W2-02: Canvas renderer runtime switch, presentation probe, paste hook ──

    /**
     * Toggles between the visible-row Canvas child and the selectable TextView
     * fallback. Both children present the same session model.
     */
    public void setCanvasRenderingEnabled(boolean enabled) {
        if (canvasRenderingEnabled == enabled) return;
        boolean restoreFocus = hasFocus();
        TerminalScrollState activeScroll = activeScrollState();
        if (activeScroll.isTouching()) {
            cancelRendererTouch();
            activeScroll.endTouch(getScrollY(), maximumScrollY(), activeLineHeight());
        }
        mainHandler.removeCallbacks(finishUserScrollTask);
        userScrollAnimation = false;
        if (!presentedAlternateScreen) {
            rememberHistoryPosition();
        } else if (pendingAlternatePosition == null) {
            pendingAlternatePosition = positionAtScrollY(getScrollY());
        }
        viewportRestorePending = true;
        if (getHeight() > 0) {
            // Clamp overscroll and finish the stationary fling while it still belongs to the old child.
            super.scrollTo(0, getScrollY());
            super.fling(0);
            super.computeScroll();
        }
        removeCallbacks(focusAfterTapTask);
        // Discard preedit and reject callbacks from the old IME binding without committing text.
        if (currentInputConnection != null) currentInputConnection.retireForImeRestart();
        canvasRenderingEnabled = enabled;
        if (canvasView == null) return;
        commandNavigationRow = -1;
        scheduleCursorBlink();
        if (enabled) {
            closeTranscriptSelection();
            removeView(transcriptView);
            if (canvasView.getParent() == null) {
                addView(canvasView, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
            }
        } else {
            clearCanvasSelection();
            removeView(canvasView);
            canvasAccessibility.retireVirtualRows();
            canvasModel = null;
            canvasRenderer.clearLinePlans();
            canvasSnapshot = null;
            lastCommandRanges = java.util.List.of();
            // Android's pending classification is tied to a particular TextView and its Editor.
            transcriptView = createTranscriptView(getContext());
            addView(transcriptView, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        }
        removeCallbacks(resumeAfterSelectionTask);
        if (!renderScreen() && presentedSnapshot != null) applyPresentedSnapshot();
        if (restoreFocus && onCheckIsTextEditor() && requestFocus()) restartFocusedInput();
    }

    boolean isCanvasRenderingEnabled() { return canvasRenderingEnabled; }

    /** Presentation probe fired once per content render's first draw (elapsedRealtimeNanos). */
    public void setPresentProbe(java.util.function.LongConsumer probe) {
        presentProbe = probe;
    }

    void setModelPresentProbe(java.util.function.BooleanSupplier enabled, ModelPresentProbe probe) {
        tracePresentation = enabled;
        modelPresentProbe = probe;
    }

    /** Multi-line paste confirmation hook; returning false defers the current paste. */
    public void setPasteInterceptor(java.util.function.Predicate<String> interceptor) {
        pasteInterceptor = interceptor;
    }

    private void maybeFirePresentProbe() {
        if (presentPending && presentProbe != null) {
            presentPending = false;
            presentProbe.accept(android.os.SystemClock.elapsedRealtimeNanos());
        }
    }

    private boolean traceViewport() {
        return tracePresentation != null && presentedSnapshot != null && tracePresentation.getAsBoolean();
    }

    private void reportViewport(int firstOffset, int endOffset) {
        if (endOffset <= firstOffset) return;
        modelPresentProbe.onPresented(screen, android.os.SystemClock.elapsedRealtimeNanos(),
                presentedModelVersion, presentedSnapshot, firstOffset, endOffset);
    }

    private View activeContentView() {
        return canvasRenderingEnabled ? canvasView : transcriptView;
    }

    private int activeLineHeight() {
        return canvasRenderingEnabled ? canvasRenderer.rowHeightPx()
                : Math.max(2, transcriptView.getLineHeight());
    }

    private void invalidateActiveView() {
        (canvasRenderingEnabled ? canvasView : transcriptView).invalidate();
    }

    /** Test/inspection access to the active Canvas projection (package-private). */
    TerminalCanvasRenderer.LineModel getCanvasModel() {
        return canvasModel;
    }

    /** The Canvas child once attached (package-private); null before the first enable. */
    View canvasChild() { return canvasView; }

    /** Whether a canvas selection is being drawn (package-private for tests). */
    boolean isCanvasSelectionActive() { return canvasSelectionActive; }

    /** Exclusive end of the canvas selection (package-private for tests). */
    int canvasSelectionEnd() { return canvasSelectionEnd; }

    /** Test/inspection access to the Canvas renderer metrics and draw probe. */
    TerminalCanvasRenderer getCanvasRenderer() {
        return canvasRenderer;
    }

    /** Theme-independent selection wash: foreground blended over the background. */
    private int canvasSelectionColor() {
        return androidx.core.graphics.ColorUtils.blendARGB(
                DraculaPalette.themedBackground(), DraculaPalette.themedForeground(), 0.35f);
    }

    @Override public boolean onCheckIsTextEditor() {
        return editorForeground && inputEnabled && !pasteConfirmationVisible && !selecting;
    }

    @Override public InputConnection onCreateInputConnection(EditorInfo attributes) {
        if (attributes != null) {
            attributes.inputType = android.text.InputType.TYPE_CLASS_TEXT;
            attributes.initialSelStart = 0;
            attributes.initialSelEnd = 0;
            attributes.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_ACTION_GO;
        }
        if (!onCheckIsTextEditor()) return null;
        if (currentInputConnection != null) currentInputConnection.retireForImeRestart();
        publishedEditor = ensureInputConnection();
        return publishedEditor;
    }

    public void requestTerminalFocus() {
        if (!onCheckIsTextEditor()) return;
        if (!requestFocus()) return;
        showKeyboardRequested = true;
        restartFocusedInput();
    }

    @Override protected void onFocusChanged(boolean focused, int direction, Rect previouslyFocusedRect) {
        super.onFocusChanged(focused, direction, previouslyFocusedRect);
        if (focused) restartFocusedInput();
        else releaseEditor();
    }

    @Override public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (hasWindowFocus) restartFocusedInput();
        else releaseEditor();
        updateBellScreen();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (pasteConfirmationVisible) return false;
        boolean clipboardShortcut = TerminalInputConnection.isClipboardShortcut(event);
        TerminalInputConnection connection = ensureInputConnection();
        if (connection != null && (!selecting || clipboardShortcut) && connection.dispatchViewKey(event)) {
            if (!clipboardShortcut && event.getAction() == KeyEvent.ACTION_DOWN) {
                canvasGestures.resetTapSequence();
                scrollToBottom();
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    public boolean sendTerminalKey(int keyCode) {
        TerminalInputConnection connection = ensureInputConnection();
        if (connection == null) return false;
        boolean sent = connection.sendKey(KeyEvent.ACTION_DOWN, keyCode);
        if (sent) scrollToBottom();
        return sent;
    }

    public boolean sendTerminalText(CharSequence text) {
        TerminalInputConnection connection = ensureInputConnection();
        if (connection == null) return false;
        boolean sent = connection.commitTerminalText(text);
        if (sent) scrollToBottom();
        return sent;
    }

    public boolean pasteFromClipboard() {
        ClipboardManager clipboard = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null || ensureInputConnection() == null || !clipboard.hasPrimaryClip()) return false;
        ClipData clip = clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return false;
        CharSequence text = clip.getItemAt(0).coerceToText(getContext());
        if (text == null) return false;
        return requestPaste(text.toString());
    }

    private boolean interceptBulkImeCommit(String text) {
        if (pasteInterceptor == null || !TerminalPasteGuard.requiresConfirmation(text)) return false;
        requestPaste(text);
        return true;
    }

    private boolean requestPaste(String text) {
        if (text.isEmpty()) return false;
        if (canvasSelectionActive) clearCanvasSelection();
        else if (selectionActionMode != null) selectionActionMode.finish();
        if (pasteInterceptor != null && !pasteInterceptor.test(text)) return true;
        return pasteConfirmedText(text);
    }

    public boolean isBracketedPasteEnabled() { return screen.isBracketedPaste(); }

    void setPasteConfirmationVisible(boolean visible) {
        pasteConfirmationVisible = visible;
        if (visible) {
            canvasGestures.cancel();
            releaseEditor();
        } else restartFocusedInput();
    }

    /** Sends approved clipboard content through terminal framing and escape filtering. */
    public boolean pasteConfirmedText(String text) {
        TerminalInputConnection connection = ensureInputConnection();
        if (connection == null) return false;
        boolean sent = connection.pasteText(text);
        if (sent) scrollToBottom();
        return sent;
    }

    public boolean copySelection() {
        CharSequence selected;
        if (canvasRenderingEnabled) {
            if (!canvasSelectionActive || canvasSelectionStart == canvasSelectionEnd) return false;
            if (canvasModel == null) return false;
            // Pure cell text: the command rail is a paint-only decoration, so nothing
            // extra can leak into the clipboard.
            selected = canvasModel.text.substring(canvasSelectionStart, canvasSelectionEnd);
        } else {
            int start = transcriptView.getSelectionStart();
            int end = transcriptView.getSelectionEnd();
            if (start < 0 || end < 0 || start == end) return false;
            selected = transcriptView.getText()
                    .subSequence(Math.min(start, end), Math.max(start, end));
        }
        return copyTerminalText(selected);
    }

    private boolean copyTerminalText(CharSequence text) {
        ClipboardManager clipboard = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) return false;
        clipboard.setPrimaryClip(ClipData.newPlainText("终端", text));
        // T2 (2026-11-08): user-perceivable feedback on the success path only —
        // the failure paths above stay silent on purpose.
        Toast.makeText(getContext(), R.string.terminal_copy_done, Toast.LENGTH_SHORT).show();
        return true;
    }

    private boolean performTerminalContextAction(int id) {
        if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) return pasteFromClipboard();
        if (id == android.R.id.copy) return copySelection();
        if (id == android.R.id.selectAll) {
            if (canvasRenderingEnabled) {
                selectAllTerminalText();
                return true;
            }
            return transcriptView.onTextContextMenuItem(id);
        }
        return false;
    }

    private void init(Context context) {
        setBackgroundColor(DraculaPalette.themedBackground());
        setFillViewport(true);
        setFocusable(true);
        setFocusableInTouchMode(true);
        // The parent owns the IME connection; the selectable transcript may still take focus for selection.
        setDescendantFocusability(FOCUS_BEFORE_DESCENDANTS);
        transcriptView = createTranscriptView(context);
        addView(transcriptView, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        // The Canvas child is attached only when the runtime switch flips.
        canvasView = new TerminalCanvasView(context);
        int canvasPadding = dpToPx(context, 10);
        canvasView.setPadding(canvasPadding, canvasPadding, canvasPadding, canvasPadding);
        canvasRenderer.setOrigin(canvasPadding, canvasPadding);
        canvasRenderer.setRailGeometry(dpToPx(context, 6), dpToPx(context, 2));
        canvasRenderer.setSelectionHandleGeometry(dpToPx(context, SELECTION_HANDLE_RADIUS_DP),
                dpToPx(context, 2), dpToPx(context, 4), dpToPx(context, SELECTION_HANDLE_GAP_DP));
        canvasRenderer.configure(OeLegacyViewStyle.monoTypeface(context),
                TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, context.getResources().getDisplayMetrics()),
                0f, 0f, canvasSelectionColor(), DraculaPalette.themedForeground(), DraculaPalette.GLOW_PURPLE);
        canvasView.setOnTouchListener(canvasGestures);
        screen.setResponseSink(response -> {
            if (!suppressResponses && inputEnabled && inputSink != null) inputSink.sendText(response);
        });
    }

    private TranscriptView createTranscriptView(Context context) {
        TranscriptView transcript = new TranscriptView(context);
        TranscriptView previous = transcriptView;
        if (previous == null) {
            // applyTheme() supplies the ThemeStore size after initial construction.
            transcript.setTypeface(OeLegacyViewStyle.monoTypeface(context));
            transcript.setTextColor(DraculaPalette.themedForeground());
            transcript.setBackgroundColor(DraculaPalette.themedBackground());
        } else {
            transcript.setTypeface(previous.getTypeface());
            transcript.setTextColor(previous.getTextColors());
            transcript.setTextSize(TypedValue.COMPLEX_UNIT_PX, previous.getTextSize());
            transcript.setLetterSpacing(previous.getLetterSpacing());
            transcript.setLineSpacing(previous.getLineSpacingExtra(), previous.getLineSpacingMultiplier());
            android.graphics.drawable.Drawable background = previous.getBackground();
            previous.setBackground(null);
            transcript.setBackground(background);
        }
        transcript.setIncludeFontPadding(false);
        // The VT model owns wrapping. Android must not add a second, glyph-dependent wrap.
        transcript.setHorizontallyScrolling(true);
        transcript.setTextIsSelectable(true);
        int padding = dpToPx(context, 10);
        transcript.setPadding(padding, padding, padding, padding);
        transcript.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                touchDownX = event.getX(); touchDownY = event.getY(); touchDownTime = event.getEventTime();
            } else if (event.getActionMasked() == MotionEvent.ACTION_UP && !selecting
                    && event.getEventTime() - touchDownTime < ViewConfiguration.getLongPressTimeout()
                    && Math.hypot(event.getX() - touchDownX, event.getY() - touchDownY)
                    < ViewConfiguration.get(context).getScaledTouchSlop()) {
                post(focusAfterTapTask);
            }
            return false;
        });
        transcript.setCustomSelectionActionModeCallback(new ActionMode.Callback() {
            @Override public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                // Android may deliver a text-classification result after the renderer changed.
                if (transcript != transcriptView || canvasRenderingEnabled || !transcript.isAttachedToWindow()) {
                    return false;
                }
                selecting = true;
                resetInputConnection();
                selectionActionMode = mode;
                activeScrollState().selectionChanged(true, getScrollY());
                transcript.invalidate();
                addPasteMenuItem(menu);
                return true;
            }
            @Override public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                return selectionActionMode == mode && addPasteMenuItem(menu);
            }
            @Override public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                return selectionActionMode == mode && item.getItemId() == android.R.id.paste && pasteFromClipboard();
            }
            @Override public void onDestroyActionMode(ActionMode mode) {
                if (selectionActionMode != mode) return;
                selecting = false;
                selectionActionMode = null;
                activeScrollState().selectionChanged(false, getScrollY());
                post(resumeAfterSelectionTask);
            }
        });
        return transcript;
    }

    private void closeTranscriptSelection() {
        transcriptView.cancelPendingInputEvents();
        // Release ownership before finish(), including when onDestroyActionMode is deferred.
        ActionMode mode = selectionActionMode;
        selectionActionMode = null;
        if (selecting) {
            selecting = false;
            activeScrollState().selectionChanged(false, getScrollY());
        }
        if (mode != null) mode.finish();
        if (transcriptView.getText() instanceof Spannable) {
            Selection.removeSelection((Spannable) transcriptView.getText());
        }
    }

    private void resumeAfterSelection() {
        if (selecting) return;
        renderScreen();
        if (onCheckIsTextEditor() && (canvasRenderingEnabled || requestFocus())) restartFocusedInput();
    }

    private void cancelRendererTouch() {
        ignoreTouchUntilDown = true;
        long now = SystemClock.uptimeMillis();
        MotionEvent cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0);
        try {
            // Let ScrollView and its outgoing child release their touch state before the swap.
            super.dispatchTouchEvent(cancel);
        } finally {
            cancel.recycle();
        }
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        // The parent can still deliver the tail of the canceled physical gesture.
        if (ignoreTouchUntilDown && action != MotionEvent.ACTION_DOWN) return true;
        TerminalScrollState activeScroll = activeScrollState();
        if (action == MotionEvent.ACTION_DOWN) {
            ignoreTouchUntilDown = false;
            mainHandler.removeCallbacks(finishUserScrollTask);
            mainHandler.removeCallbacks(restoreViewportTask);
            userScrollAnimation = false;
            viewportRestorePending = false;
            if (presentedAlternateScreen) pendingAlternatePosition = null;
            else pendingHistoryPosition = null;
            activeScroll.beginTouch(getScrollY());
        }
        boolean handled = super.dispatchTouchEvent(event);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            activeScroll.endTouch(getScrollY(), maximumScrollY(), activeLineHeight());
            userScrollAnimation = true;
            mainHandler.postDelayed(finishUserScrollTask, 100L);
        }
        return handled;
    }

    @Override protected void onScrollChanged(int x, int y, int oldX, int oldY) {
        super.onScrollChanged(x, y, oldX, oldY);
        if (canvasRenderingEnabled) {
            commandNavigationRow = -1;
            canvasView.invalidate();
            canvasAccessibility.invalidateRoot();
            refreshCanvasSelectionActionMode();
        } else if (traceViewport()) {
            transcriptView.invalidate();
        }
        TerminalScrollState activeScroll = activeScrollState();
        if (!restoringViewport && !viewportRestorePending && (activeScroll.isTouching() || userScrollAnimation)) {
            activeScroll.userScrolled(y, maximumScrollY(), activeLineHeight());
            if (userScrollAnimation) {
                mainHandler.removeCallbacks(finishUserScrollTask);
                mainHandler.postDelayed(finishUserScrollTask, 100L);
            }
        }
    }

    @Override public void requestChildFocus(View child, View focused) {
        // TextView focus does not decide which terminal rows the user is reading.
        int previousY = getScrollY();
        boolean oldRestoring = restoringViewport;
        restoringViewport = true;
        super.requestChildFocus(child, focused);
        scrollTo(0, previousY);
        restoringViewport = oldRestoring;
    }

    @Override public boolean requestChildRectangleOnScreen(View child, android.graphics.Rect rectangle, boolean immediate) {
        // Selecting output uses touch scrolling; setText/cursor focus must not jump to row zero.
        return false;
    }

    private int viewportHeightPx() {
        return Math.max(0, getHeight() - getPaddingTop() - getPaddingBottom());
    }

    private int maximumScrollY() {
        return Math.max(0, activeContentView().getHeight() - viewportHeightPx());
    }

    private int activeRowsTop() {
        return canvasRenderingEnabled ? canvasRenderer.originYPx() : transcriptView.getPaddingTop();
    }

    private TerminalScrollState activeScrollState() {
        return alternateScrollState == null ? scrollState : alternateScrollState;
    }

    private void rememberHistoryPosition() {
        if (presentedAlternateScreen || scrollState.isFollowing() || pendingHistoryPosition != null) return;
        int anchorY = viewportRestorePending ? scrollState.targetY(Integer.MAX_VALUE, false) : -1;
        pendingHistoryPosition = positionAtScrollY(anchorY < 0 ? getScrollY() : anchorY);
    }

    private HistoryPosition positionAtScrollY(int scrollY) {
        int contentY = scrollY - activeRowsTop();
        Layout layout = canvasRenderingEnabled ? null : transcriptView.getLayout();
        int row = layout == null ? Math.max(0, contentY / activeLineHeight()) : layout.getLineForVertical(contentY);
        int rowTop = layout == null ? row * activeLineHeight() : layout.getLineTop(row);
        return new HistoryPosition(row, contentY - rowTop);
    }

    private int scrollYFor(HistoryPosition position) {
        Layout layout = canvasRenderingEnabled ? null : transcriptView.getLayout();
        int row = position.row();
        int rowHeight = activeLineHeight();
        int rowTop = row * rowHeight;
        if (layout != null) {
            row = Math.min(row, layout.getLineCount() - 1);
            rowTop = layout.getLineTop(row);
            rowHeight = layout.getLineBottom(row) - rowTop;
        }
        return activeRowsTop() + rowTop + Math.min(position.offsetInRow(), rowHeight - 1);
    }

    private void restoreViewport() {
        if (activeContentView().isLayoutRequested() || userScrollAnimation || selecting
                || activeScrollState().isTouching()) return;
        viewportRestorePending = false;
        int maxScrollY = maximumScrollY();
        int target;
        if (presentedAlternateScreen) {
            // A taller renderer can show an overflowed TUI by panning without resizing the PTY.
            target = pendingAlternatePosition == null ? getScrollY() : scrollYFor(pendingAlternatePosition);
            pendingAlternatePosition = null;
        } else {
            target = scrollState.targetY(maxScrollY, false);
            if (target < 0) return;
            if (pendingHistoryPosition != null) {
                if (!scrollState.isFollowing()) {
                    target = Math.max(0, Math.min(maxScrollY, scrollYFor(pendingHistoryPosition)));
                    scrollState.captureAnchor(target);
                }
                pendingHistoryPosition = null;
            }
        }
        restoringViewport = true;
        scrollTo(0, Math.max(0, Math.min(maxScrollY, target)));
        restoringViewport = false;
    }

    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (canvasRenderingEnabled && canvasModel != null && canvasView != null
                && MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            int measuredViewport = Math.max(0, MeasureSpec.getSize(heightMeasureSpec)
                    - getPaddingTop() - getPaddingBottom());
            canvasView.setContentHeightForMeasure(
                    canvasContentHeightPx(canvasModel.lineCount, measuredViewport));
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        boolean oldRestoring = restoringViewport;
        restoringViewport = true;
        super.onLayout(changed, left, top, right, bottom);
        restoringViewport = oldRestoring;
        // Restore after TextView has its new measured height, not before a queued traversal.
        restoreViewport();
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        canvasGridSizing = canvasRenderingEnabled;
        updateTerminalSize();
        if (canvasRenderingEnabled && canvasModel != null && canvasView != null) {
            canvasView.setContentHeight(canvasContentHeightPx(canvasModel.lineCount));
        }
        if (canvasRenderingEnabled) canvasAccessibility.invalidateRoot();
    }

    private void updateTerminalSize() {
        if (transcriptView == null || getWidth() <= 0 || getHeight() <= 0) return;
        float cellWidth;
        int lineHeight;
        if (canvasGridSizing) {
            cellWidth = canvasRenderer.cellStepPx();
            lineHeight = canvasRenderer.rowHeightPx();
        } else {
            // Differencing cancels edge spacing and counts the inter-cell tracking once.
            TextPaint paint = transcriptView.getPaint();
            cellWidth = Layout.getDesiredWidth("MM", paint) - Layout.getDesiredWidth("M", paint);
            lineHeight = transcriptView.getLineHeight();
        }
        int width = getWidth() - getPaddingLeft() - getPaddingRight()
                - transcriptView.getPaddingLeft() - transcriptView.getPaddingRight();
        int height = getHeight() - getPaddingTop() - getPaddingBottom()
                - transcriptView.getPaddingTop() - transcriptView.getPaddingBottom();
        int columns = Math.max(2, Math.min(512, (int) (width / Math.max(1f, cellWidth))));
        int rows = Math.max(2, Math.min(256, height / Math.max(1, lineHeight)));
        if (columns != screen.columns() || rows != screen.rows()) {
            screen.resize(columns, rows);
            renderScreen();
            if (sizeListener != null) sizeListener.onTerminalSizeChanged(columns, rows);
        }
        if (scrollState.isFollowing() && !selecting) scrollToBottom();
    }

    /** Thread-safe output ingestion; parsing and rendering always run on the UI thread. */
    public void appendOutput(String text) {
        if (text == null || text.isEmpty()) return;
        pendingChunks.offer(text);
        if (flushScheduled.compareAndSet(false, true)) mainHandler.postDelayed(flushTask, FLUSH_INTERVAL_MS);
    }

    /** UI-thread repaint request for a screen already advanced by its PTY pump. */
    void requestSessionRender() {
        sessionRenderPending = true;
        if (flushScheduled.compareAndSet(false, true)) mainHandler.postDelayed(flushTask, FLUSH_INTERVAL_MS);
    }

    /**
     * Writes text that this view itself owns into the session model and repaints.
     *
     * This is the preview's entry point: Theme Studio hands the view a model that no
     * PTY pump feeds, so the text must land in the model rather than ride the
     * {@link #appendOutput(String)} render-tick path (which deliberately does not append
     * while {@code sessionScreen} is true — the pool already owns that model).
     * A no-op outside session mode, so it can never double-write a live shell.
     */
    public void appendSessionOutput(String text) {
        if (text == null || text.isEmpty()) return;
        Runnable append = () -> {
            if (!sessionScreen) return;
            screen.append(text);
            renderScreen(false);
        };
        if (Looper.myLooper() == Looper.getMainLooper()) append.run();
        else mainHandler.post(append);
    }

    private void flushPendingOutput() {
        flushScheduled.set(false);
        String chunk;
        boolean changed = sessionRenderPending;
        sessionRenderPending = false;
        while ((chunk = pendingChunks.poll()) != null) {
            // Session screens share a model that their owner already writes to:
            // PersistentTerminalSessionPool.pumpLoop() appends every PTY chunk to the
            // same TerminalScreenModel handed to setSessionScreen(), and TerminalActivity
            // forwards the chunk here only to request a repaint. Appending again would
            // duplicate the live shell output, so session mode stays a render tick.
            // Owned screens (sessionScreen == false) still ingest the text here.
            if (!sessionScreen) screen.append(chunk);
            changed = true;
        }
        if (changed) renderScreen(false);
        if (!pendingChunks.isEmpty() && flushScheduled.compareAndSet(false, true))
            mainHandler.postDelayed(flushTask, FLUSH_INTERVAL_MS);
    }

    private void cancelSynchronizedOutputTimeout() {
        if (!synchronizedOutputTimeoutScheduled) return;
        mainHandler.removeCallbacks(synchronizedOutputTimeout);
        synchronizedOutputTimeoutScheduled = false;
    }

    private boolean renderScreen() {
        return renderScreen(true);
    }

    private boolean renderScreen(boolean forceProjection) {
        // While a gesture/selection owns the viewport, only the persistent model changes.
        if (selecting || activeScrollState().isTouching() || userScrollAnimation) return false;
        TerminalScreenModel.Presentation presentation = screen.takePresentation();
        long delay = presentation.retryAfterMillis();
        if (delay == 0) {
            cancelSynchronizedOutputTimeout();
        } else if (!synchronizedOutputTimeoutScheduled) {
            // Incoming output keeps its own flush timer. An idle guest needs
            // only one wake-up at the protocol deadline to release the frame.
            synchronizedOutputTimeoutScheduled = true;
            mainHandler.postDelayed(synchronizedOutputTimeout, delay);
        }
        TerminalScreenModel.DisplayFrame frame = presentation.frame();
        if (frame == null) return false;
        TerminalScreenModel.Snapshot snapshot = frame.snapshot();
        long epoch = frame.epoch();
        TerminalScreenModel.CursorShape cursorShape = frame.cursorShape();
        boolean screenCursorVisible = frame.cursorVisible();
        boolean cursorStyleBlinkChanged = presentedCursorStyleBlink != frame.cursorStyleBlink();
        boolean alternateScreen = frame.alternateScreen();
        // The deadline can present before the pump's render notification reaches the UI.
        if (snapshot == presentedSnapshot && epoch == lastDisplayEpoch
                && presentedCursorShape == cursorShape && presentedCursorVisible == screenCursorVisible
                && presentedAlternateScreen == alternateScreen && !cursorStyleBlinkChanged) {
            if (forceProjection) applyPresentedSnapshot();
            return true;
        }
        if (alternateScreen != presentedAlternateScreen) {
            if (alternateScreen) {
                rememberHistoryPosition();
                alternateScrollState = new TerminalScrollState();
                pendingAlternatePosition = new HistoryPosition(0, -activeRowsTop());
            } else {
                alternateScrollState = null;
                pendingAlternatePosition = null;
            }
        }
        if (!presentedAlternateScreen && !viewportRestorePending) scrollState.captureAnchor(getScrollY());
        if (epoch != lastDisplayEpoch || alternateScreen != presentedAlternateScreen) {
            canvasGestures.resetTapSequence();
            canvasAccessibility.retireVirtualRows();
        }
        if (epoch != lastDisplayEpoch) {
            scrollState.displayCleared();
            pendingHistoryPosition = null;
            lastDisplayEpoch = epoch;
            lastEvictedHistoryRows = snapshot.evictedHistoryRows;
        }
        cursorOffset = snapshot.cursorOffset;
        if (!alternateScreen) {
            long trimmedRows = Math.max(0, snapshot.evictedHistoryRows - lastEvictedHistoryRows);
            scrollState.rowsEvicted(trimmedRows, activeLineHeight());
            if (trimmedRows > 0 && pendingHistoryPosition != null) {
                HistoryPosition position = pendingHistoryPosition;
                pendingHistoryPosition = trimmedRows > position.row() ? new HistoryPosition(0, -activeRowsTop())
                        : new HistoryPosition((int) (position.row() - trimmedRows), position.offsetInRow());
            }
            lastEvictedHistoryRows = snapshot.evictedHistoryRows;
        }
        presentedSnapshot = snapshot;
        presentedModelVersion = frame.snapshotVersion();
        presentedCursorVisible = screenCursorVisible;
        presentedCursorShape = cursorShape;
        presentedCursorStyleBlink = frame.cursorStyleBlink();
        presentedAlternateScreen = alternateScreen;
        if (cursorStyleBlinkChanged) scheduleCursorBlink();
        // DECSCUSR belongs to the accepted snapshot, including when Canvas is detached.
        canvasRenderer.setCursorStyle(cursorShape);
        cursorVisible = true;
        presentPending = true;
        applyPresentedSnapshot();
        return true;
    }

    /**
     * Rounds bottom slack up by less than one row when the transcript overflows the
     * viewport so follow-bottom ({@code scrollY == maxScrollY}) lands cleanly on a
     * row boundary instead of slicing the topmost visible line in half.
     */
    private int canvasContentHeightPx(int lineCount) {
        return canvasContentHeightPx(lineCount, viewportHeightPx());
    }

    private int canvasContentHeightPx(int lineCount, int viewport) {
        int baseHeight = canvasRenderer.contentHeightPx(lineCount);
        if (presentedAlternateScreen) return baseHeight;
        int rowHeight = canvasRenderer.rowHeightPx();
        if (viewport <= 0 || rowHeight <= 1 || baseHeight <= viewport) return baseHeight;
        int topClipOffset = baseHeight - viewport - canvasRenderer.originYPx();
        if (topClipOffset <= 0) return baseHeight;
        int rem = topClipOffset % rowHeight;
        return rem == 0 ? baseHeight : baseHeight + (rowHeight - rem);
    }

    private void applyPresentedSnapshot() {
        TerminalScreenModel.Snapshot snapshot = presentedSnapshot;
        viewportRestorePending = true;
        if (canvasRenderingEnabled && canvasView != null) {
            if (snapshot != canvasSnapshot) {
                canvasModel = TerminalCanvasRenderer.LineModel.from(snapshot);
                canvasSnapshot = snapshot;
                commandNavigationRow = -1;
                lastCommandRanges = snapshot.commandLineRanges();
                canvasAccessibility.invalidateRoot();
            }
            canvasView.setContentHeight(canvasContentHeightPx(canvasModel.lineCount));
            canvasView.invalidate();
        } else {
            SpannableStringBuilder display = new SpannableStringBuilder();
            for (TerminalSpan span : snapshot.spans) appendStyled(display, span);
            transcriptView.setText(display, TextView.BufferType.SPANNABLE);
        }
        // The layout was rebuilt, so the previously tracked cursor damage rect is meaningless;
        // the rebuilt view already invalidated itself for this frame.
        lastCursorRect.setEmpty();
        mainHandler.removeCallbacks(restoreViewportTask);
        mainHandler.post(restoreViewportTask);
    }

    private void clearPresentedScreen() {
        cursorOffset = 0;
        presentedSnapshot = null;
        presentedCursorVisible = false;
        presentedAlternateScreen = false;
        alternateScrollState = null;
        pendingAlternatePosition = null;
        presentPending = false;
        transcriptView.setText("", TextView.BufferType.SPANNABLE);
        canvasModel = null;
        canvasRenderer.clearLinePlans();
        canvasSnapshot = null;
        commandNavigationRow = -1;
        lastCommandRanges = java.util.List.of();
        canvasView.setContentHeight(0);
        canvasAccessibility.retireVirtualRows();
        canvasAccessibility.invalidateRoot();
        invalidateActiveView();
    }

    private static void appendStyled(SpannableStringBuilder display, TerminalSpan span) {
        int start = display.length();
        display.append(span.getText());
        int end = display.length();
        if (start == end) return;
        display.setSpan(new ForegroundColorSpan(span.getEffectiveForegroundColor()), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        Integer background = span.getEffectiveBackgroundColor();
        if (background != null) display.setSpan(new BackgroundColorSpan(background), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        int font = (span.isBold() ? Typeface.BOLD : 0) | (span.isItalic() ? Typeface.ITALIC : 0);
        if (font != 0) display.setSpan(new StyleSpan(font), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (span.isUnderline()) display.setSpan(new UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    /** Replace replay and queued output together, without replying to historical terminal queries. UI thread only. */
    public void replaceTranscript(String transcript) {
        if (sessionScreen) { renderScreen(); return; }
        pendingChunks.clear();
        mainHandler.removeCallbacks(flushTask);
        flushScheduled.set(false);
        screen.reset();
        suppressResponses = true;
        try { screen.append(transcript); } finally { suppressResponses = false; }
        scrollState.follow();
        renderScreen();
    }

    public void clear() {
        if (Looper.myLooper() == Looper.getMainLooper()) replaceTranscript("");
        else mainHandler.post(() -> replaceTranscript(""));
    }

    public void scrollToBottom() {
        // Hardware keys, pasted text and toolbar input also use this path.
        if (presentedAlternateScreen || screen.isAlternateScreen()) return;
        commandNavigationRow = -1;
        scrollState.follow();
        pendingHistoryPosition = null;
        mainHandler.removeCallbacks(restoreViewportTask);
        mainHandler.post(restoreViewportTask);
    }

    public void scrollToBottomIfFollowing() { if (scrollState.isFollowing() && !selecting) scrollToBottom(); }

    /** Jumps the Canvas viewport to the preceding OSC 133 prompt. */
    public boolean scrollToPreviousCommand() { return scrollToCommand(true); }

    /** Jumps the Canvas viewport to the following OSC 133 prompt. */
    public boolean scrollToNextCommand() { return scrollToCommand(false); }

    private int adjacentCommandLine(boolean previous) {
        if (!canvasRenderingEnabled || canvasSnapshot == null || canvasModel == null
                || canvasSnapshot.commandBlockSpans().isEmpty() || presentedAlternateScreen
                || screen.isAlternateScreen()) return -1;
        int row = commandNavigationRow >= 0 ? commandNavigationRow : canvasRowAt(getScrollY());
        return previous ? canvasSnapshot.previousPromptLine(row) : canvasSnapshot.nextPromptLine(row);
    }

    private boolean scrollToCommand(boolean previous) {
        int row = adjacentCommandLine(previous);
        if (row < 0) return false;
        canvasGestures.cancel();
        if (canvasSelectionActive) clearCanvasSelection();
        mainHandler.removeCallbacks(restoreViewportTask);
        mainHandler.removeCallbacks(finishUserScrollTask);
        viewportRestorePending = false;
        userScrollAnimation = false;
        int target = canvasRenderer.originYPx() + row * canvasRenderer.rowHeightPx();
        scrollTo(0, target);
        // Rows near the bottom may be visible even though they cannot reach the top.
        commandNavigationRow = row;
        scrollState.userScrolled(getScrollY(), maximumScrollY(), 0);
        return true;
    }

    /** Explicit UI display clear; guest Ctrl+L performs the real prompt/program redraw. */
    public void clearVisibleScreen() {
        if (pasteConfirmationVisible) return;
        resetInputConnection();
        if (selectionActionMode != null) selectionActionMode.finish();
        if (screen.clearVisibleHistory()) {
            scrollState.displayCleared();
            renderScreen();
        }
        restartFocusedInput();
        if (inputEnabled && inputSink != null) {
            // CLEAR is an explicit control action, not text input or a sticky Alt chord.
            inputSink.sendBytes(new byte[]{0x0c});
            if (stickyStateMachine != null) stickyStateMachine.consumeLatched();
        }
        scrollToBottom();
    }
    public TextView getTranscriptView() { return transcriptView; }
    public AnsiEscapeParser getParser() { return screen.getStyleParser(); }

    private final Runnable cursorBlinkTask = new Runnable() {
        @Override public void run() {
            if (!shouldBlinkCursor()) return;
            cursorVisible = !cursorVisible;
            invalidateCursorDamage();
            mainHandler.postDelayed(this, 500L);
        }
    };

    /**
     * Repaints only the cursor bar region: the union of the previously drawn bar (to erase it)
     * and the current bar position. Falls back to a full invalidate whenever the geometry
     * cannot be computed yet, which is rare (layout not created or terminal not cursor-visible).
     */
    private void invalidateCursorDamage() {
        if (canvasRenderingEnabled) {
            boolean hasCurrent = computeCanvasCursorRect(cursorScratchRect);
            if (hasCurrent) lastCursorRect.union(cursorScratchRect);
            if (!lastCursorRect.isEmpty()) canvasView.invalidate(lastCursorRect);
            if (hasCurrent) lastCursorRect.set(cursorScratchRect);
            else lastCursorRect.setEmpty();
            return;
        }
        boolean hasCurrent = computeCursorRect(cursorScratchRect);
        if (!hasCurrent && lastCursorRect.isEmpty()) {
            transcriptView.invalidate();
            return;
        }
        if (hasCurrent) {
            if (!lastCursorRect.isEmpty()) cursorScratchRect.union(lastCursorRect);
            transcriptView.invalidate(cursorScratchRect);
            lastCursorRect.set(cursorScratchRect);
        } else {
            transcriptView.invalidate(lastCursorRect);
            lastCursorRect.setEmpty();
        }
    }

    /** The same Canvas bounds are damaged when the blink hides or shows the cursor. */
    private boolean computeCanvasCursorRect(Rect out) {
        if (canvasModel == null || !cursorEnabled || !presentedCursorVisible || selecting) return false;
        return canvasRenderer.cursorRect(canvasModel, cursorOffset, out);
    }

    /** Computes the cursor bar bounds in transcript-view coordinates; false when there is nothing to draw. */
    private boolean computeCursorRect(Rect out) {
        Layout layout = transcriptView.getLayout();
        if (layout == null || !cursorEnabled || !cursorVisible || !presentedCursorVisible || selecting) return false;
        int offset = Math.max(0, Math.min(cursorOffset, transcriptView.getText().length()));
        int line = layout.getLineForOffset(offset);
        float barWidth = Math.max(2f, transcriptView.getTextSize() / 10f);
        int x = (int) (transcriptView.getTotalPaddingLeft() + layout.getPrimaryHorizontal(offset));
        int top = transcriptView.getTotalPaddingTop() + layout.getLineTop(line);
        int bottom = transcriptView.getTotalPaddingTop() + layout.getLineBottom(line);
        out.set(x - 2, top, (int) (x + barWidth) + 2, bottom);
        return true;
    }

    public void setCursorEnabled(boolean enabled) {
        cursorEnabled = enabled;
        if (enabled) startCursorBlink(); else stopCursorBlink();
    }
    public boolean isCursorEnabled() { return cursorEnabled; }
    public void setCursorBlinkEnabled(boolean enabled) { cursorBlinkEnabled = enabled; startCursorBlink(); }
    public void startCursorBlink() {
        cursorBlinkRunning = true;
        cursorVisible = true;
        invalidateActiveView();
        scheduleCursorBlink();
    }
    public void stopCursorBlink() {
        cursorBlinkRunning = false;
        mainHandler.removeCallbacks(cursorBlinkTask);
        cursorVisible = false;
        invalidateActiveView();
    }

    private boolean shouldBlinkCursor() {
        return cursorBlinkRunning && cursorEnabled && cursorBlinkEnabled && isAttachedToWindow()
                && (!canvasRenderingEnabled || presentedCursorStyleBlink);
    }

    private void scheduleCursorBlink() {
        mainHandler.removeCallbacks(cursorBlinkTask);
        if (shouldBlinkCursor()) mainHandler.postDelayed(cursorBlinkTask, 500L);
    }
    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        startCursorBlink();
        updateBellScreen();
        restartFocusedInput();
    }
    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility != VISIBLE) {
            canvasRenderer.clearLinePlans();
        }
    }

    @Override protected void onDetachedFromWindow() {
        pasteTargetGeneration++;
        bellFeedback.setActiveScreen(null);
        cursorBlinkRunning = false;
        mainHandler.removeCallbacks(flushTask);
        flushScheduled.set(false);
        cancelSynchronizedOutputTimeout();
        mainHandler.removeCallbacks(cursorBlinkTask);
        mainHandler.removeCallbacks(restoreViewportTask);
        mainHandler.removeCallbacks(finishUserScrollTask);
        removeCallbacks(focusAfterTapTask);
        canvasGestures.cancel();
        if (canvasSelectionActive) clearCanvasSelection();
        removeCallbacks(resumeAfterSelectionTask);
        canvasRenderer.clearLinePlans();
        releaseEditor();
        super.onDetachedFromWindow();
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        int x = getScrollX();
        int y = getScrollY();
        bellFeedback.draw(canvas, x, y, x + getWidth(), y + getHeight(),
                DraculaPalette.themedForeground());
    }

    public void applyTheme(io.github.nyzeep.orchestella.ui.theme.AppTheme theme,
            int fontSizeSp, float letterSpacingEm, float lineSpacingExtraPx) {
        applyTheme(theme, fontSizeSp, letterSpacingEm, lineSpacingExtraPx, TerminalChrome.resolve(getContext(), theme));
    }

    void applyTheme(io.github.nyzeep.orchestella.ui.theme.AppTheme theme,
            int fontSizeSp, float letterSpacingEm, float lineSpacingExtraPx, TerminalChrome chrome) {
        applyTheme(theme, fontSizeSp, letterSpacingEm, lineSpacingExtraPx, chrome, theme.getAccent());
    }

    void applyTheme(io.github.nyzeep.orchestella.ui.theme.AppTheme theme,
            int fontSizeSp, float letterSpacingEm, float lineSpacingExtraPx, TerminalChrome chrome,
            int commandRailAccent) {
        float previousTextSize = transcriptView.getTextSize();
        boolean spacingChanged = transcriptView.getLetterSpacing() != letterSpacingEm
                || transcriptView.getLineSpacingExtra() != lineSpacingExtraPx;
        // A picked image survives theme switches; only the scrim color follows the theme.
        if (hasBackgroundImage) {
            applyScrimColor();
        } else {
            setBackgroundColor(theme.getTerminalBackground());
        }
        transcriptView.setBackgroundColor(hasBackgroundImage ? android.graphics.Color.TRANSPARENT
                : theme.getTerminalBackground());
        transcriptView.setTextColor(theme.getTerminalForeground());
        transcriptView.setHighlightColor(chrome.getSelectionColor());
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            // Preserve the platform handle shapes and their RTL-aware hit regions.
            android.graphics.drawable.Drawable left = transcriptView.getTextSelectHandleLeft();
            android.graphics.drawable.Drawable right = transcriptView.getTextSelectHandleRight();
            if (left != null) left.mutate().setTint(chrome.getHandleColor());
            if (right != null) right.mutate().setTint(chrome.getHandleColor());
        }
        transcriptView.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSizeSp);
        transcriptView.setLetterSpacing(letterSpacingEm);
        transcriptView.setLineSpacing(lineSpacingExtraPx, 1f);
        // Ensure the shared DraculaPalette default foreground/background matches
        // the incoming theme even when applyTheme is called outside TerminalActivity.
        int[] ansi = new int[theme.getAnsi().size()];
        for (int i = 0; i < ansi.length; i++) {
            ansi[i] = theme.getAnsi().get(i);
        }
        DraculaPalette.setPaletteOverride(
                ansi, theme.getTerminalForeground(), theme.getTerminalBackground());
        // W2-02: keep the Canvas grid in lockstep with the TextView metrics — same
        // typeface, size, single letterSpacing term and row spacing.
        canvasRenderer.configure(OeLegacyViewStyle.monoTypeface(getContext()),
                TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSizeSp, getResources().getDisplayMetrics()),
                letterSpacingEm, lineSpacingExtraPx,
                chrome.getSelectionColor(), theme.getTerminalForeground(), commandRailAccent);
        canvasRenderer.setSelectionHandleStyle(chrome.getHandleColor(), chrome.isGlass()
                ? chrome.surface(chrome.getHandleColor(), dpToPx(getContext(), SELECTION_HANDLE_RADIUS_DP),
                        theme.getTerminalBackground()) : null);
        if (spacingChanged || transcriptView.getTextSize() != previousTextSize) {
            canvasGridSizing = canvasRenderingEnabled;
        }
        updateTerminalSize();
        renderScreen();
        invalidateActiveView();
    }

    /** Layers the decoded image under a scrim of the given color; the transcript turns transparent. */
    public void setTerminalBackgroundImage(android.graphics.Bitmap bitmap, int scrimArgb) {
        hasBackgroundImage = true;
        scrimColor = scrimArgb;
        android.graphics.drawable.Drawable image =
                new CoverCropDrawable(getResources(), bitmap);
        setBackground(new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{
                image, new android.graphics.drawable.ColorDrawable(scrimArgb)}));
        transcriptView.setBackgroundColor(android.graphics.Color.TRANSPARENT);
    }

    /** Keeps the scrim color for the next image; falls back to the solid terminal color now. */
    public void clearTerminalBackgroundImage(int fallbackColor) {
        hasBackgroundImage = false;
        setBackground(null);
        setBackgroundColor(fallbackColor);
        transcriptView.setBackgroundColor(fallbackColor);
    }

    /** Updates only the overlay color; the bitmap stays untouched. */
    public void setTerminalScrimColor(int scrimArgb) {
        scrimColor = scrimArgb;
        if (hasBackgroundImage) applyScrimColor();
    }

    private void applyScrimColor() {
        if (getBackground() instanceof android.graphics.drawable.LayerDrawable) {
            android.graphics.drawable.Drawable scrim =
                    ((android.graphics.drawable.LayerDrawable) getBackground()).getDrawable(1);
            if (scrim instanceof android.graphics.drawable.ColorDrawable) {
                ((android.graphics.drawable.ColorDrawable) scrim).setColor(scrimColor);
            }
        }
    }

    /** W2-02: visible-row Canvas child; the selectable TextView above stays as the fallback. */
    private final class TerminalCanvasView extends android.view.View {
        private int contentHeight;
        private final TextPaint composingStyle = new TextPaint();

        TerminalCanvasView(Context context) {
            super(context);
            setBackgroundColor(android.graphics.Color.TRANSPARENT);
            setClickable(true);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
            canvasAccessibility = new TerminalCanvasAccessibilityHelper(
                    this,
                    () -> canvasModel,
                    () -> canvasRenderer,
                    ModernTerminalView.this::getScrollY,
                    ModernTerminalView.this::viewportHeightPx,
                    ModernTerminalView.this::hasCanvasSelectionText,
                    ModernTerminalView.this::copySelection,
                    () -> canvasSnapshot,
                    ModernTerminalView.this::isCanvasRowSelected,
                    ModernTerminalView.this::selectCanvasRow,
                    ModernTerminalView.this::copyCommandOutputAtRow);
            androidx.core.view.ViewCompat.setAccessibilityDelegate(this, canvasAccessibility);
        }

        void setContentHeight(int height) {
            if (contentHeight == height) return;
            contentHeight = height;
            requestLayout();
        }

        void setContentHeightForMeasure(int height) {
            contentHeight = height;
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            // ScrollView measures its child with UNSPECIFIED height on the scrolling axis.
            setMeasuredDimension(resolveSize(getSuggestedMinimumWidth(), widthMeasureSpec),
                    resolveSize(contentHeight, heightMeasureSpec));
        }

        @Override public boolean performClick() {
            // Touch claiming needs a clickable view; accessibility click stays a no-op
            // here (focus and selection live on the host/OnTouchListener path).
            return super.performClick();
        }

        @Override public boolean dispatchHoverEvent(MotionEvent event) {
            return canvasAccessibility.dispatchHoverEvent(event) || super.dispatchHoverEvent(event);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            TerminalCanvasRenderer.LineModel model = canvasModel;
            if (model == null) return;
            // A hardware display list can record the entire child. Intersect it with
            // the ScrollView's viewport explicitly, and redraw that list on scroll.
            int viewportTop = ModernTerminalView.this.getScrollY();
            int viewportHeight = viewportHeightPx();
            int saveCount = canvas.save();
            canvas.clipRect(0, viewportTop, getWidth(), viewportTop + viewportHeight);
            canvasRenderer.draw(canvas, model, cursorOffset,
                    cursorEnabled && cursorVisible && presentedCursorVisible && !selecting,
                    canvasSelectionActive,
                    canvasSelectionStart, canvasSelectionEnd, lastCommandRanges);
            if (!compositionOverlay.isEmpty() && !selecting) {
                int offset = Math.max(0, Math.min(cursorOffset, model.text.length()));
                int row = model.lineOfOffset(offset);
                int column = TerminalSelectionGeometry.columnAtOffset(
                        model.text, model.lineStart(row), model.lineEnd(row), offset);
                float x = canvasRenderer.originXPx() + column * canvasRenderer.cellStepPx();
                int rowHeight = canvasRenderer.rowHeightPx();
                float top = canvasRenderer.originYPx() + row * rowHeight;
                composingStyle.set(transcriptView.getPaint());
                composingStyle.setTextSize(canvasRenderer.textSizePx());
                compositionOverlay.draw(canvas, composingStyle, x, top, top - canvasRenderer.ascentPx(), rowHeight,
                        getPaddingLeft(), getWidth() - getPaddingRight(), viewportTop, viewportTop + viewportHeight,
                        transcriptView.getCurrentTextColor(), DraculaPalette.themedBackground());
            }
            canvas.restoreToCount(saveCount);
            maybeFirePresentProbe();
            if (traceViewport()) {
                int rowHeight = canvasRenderer.rowHeightPx();
                int origin = canvasRenderer.originYPx();
                int first = Math.max(0, (viewportTop - origin + rowHeight - 1) / rowHeight);
                int end = Math.min(model.lineCount, (viewportTop + viewportHeight - origin) / rowHeight);
                if (first < end) reportViewport(model.lineStart(first), model.lineEnd(end - 1));
            }
        }
    }

    /** A canvas drag keeps one offset fixed, even after the moving handle crosses it. */
    private final class CanvasSelectionGestures implements View.OnTouchListener {
        private static final long MIN_TAP_INTERVAL_MS = 40L;
        private static final int HANDLE_TARGET_DP = 48;
        private static final int EDGE_SCROLL_ZONE_DP = 36;
        private static final int MAX_EDGE_SCROLL_DP_PER_FRAME = 18;

        private final PointF startHandle = new PointF();
        private final PointF endHandle = new PointF();
        private final Runnable longPressTask = this::longPress;
        private final Runnable edgeScrollTask = this::scrollAtEdge;
        private int pointerId = -1;
        private float downX;
        private float downViewportY;
        private long downTime;
        private boolean moved;
        private boolean longPressed;
        private boolean dragging;
        private boolean draggingHandle;
        private int fixedOffset;
        private float handleBiasX;
        private float handleBiasY;
        private float dragX;
        private float dragViewportY;
        private int tapCount;
        private float lastTapX;
        private float lastTapY;
        private int lastTapScrollY;
        private long lastTapTime;

        @Override public boolean onTouch(View view, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    down(event);
                    // The ScrollView may still intercept an ordinary scroll.
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_CANCEL:
                    cancel();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (pointerId == event.getPointerId(0)) move(event);
                    return true;
                case MotionEvent.ACTION_UP:
                    if (pointerId == event.getPointerId(0)) up(event);
                    return true;
                default:
                    return false;
            }
        }

        private void down(MotionEvent event) {
            finishPointer();
            if (pasteConfirmationVisible) return;
            pointerId = event.getPointerId(0);
            downX = event.getX();
            downViewportY = event.getY() - getScrollY();
            downTime = event.getEventTime();
            boolean continuingTap = canSelectByTap(event) && continuesTapSequence(event);
            if (!continuingTap) resetTapSequence();
            if (hasCanvasSelectionText()) {
                grabHandle(downX, event.getY());
            } else if (canvasSelectionActive) {
                // A held press can leave an insertion point before the first drag.
                if (canvasOffsetAt(downX, event.getY()) == canvasSelectionStart) {
                    beginDrag(canvasSelectionStart);
                }
            } else if (!pasteConfirmationVisible) {
                mainHandler.postDelayed(longPressTask, ViewConfiguration.getLongPressTimeout());
            }
        }

        private boolean continuesTapSequence(MotionEvent event) {
            if (tapCount == 0 || lastTapScrollY != getScrollY()) return false;
            long gap = event.getDownTime() - lastTapTime;
            return gap >= MIN_TAP_INTERVAL_MS && gap <= ViewConfiguration.getDoubleTapTimeout()
                    && canvasRowAt(lastTapY) == canvasRowAt(event.getY())
                    && Math.hypot(event.getX() - lastTapX, event.getY() - lastTapY) <= touchSlop();
        }

        private boolean canSelectByTap(MotionEvent event) {
            return canvasModel != null && !presentedAlternateScreen && !screen.isAlternateScreen()
                    && !pasteConfirmationVisible
                    && event.getToolType(0) != MotionEvent.TOOL_TYPE_MOUSE
                    && !event.isFromSource(InputDevice.SOURCE_MOUSE)
                    && event.getY() >= canvasRenderer.originYPx()
                    && event.getY() < canvasRenderer.originYPx()
                            + canvasModel.lineCount * canvasRenderer.rowHeightPx();
        }

        private int touchSlop() { return ViewConfiguration.get(getContext()).getScaledTouchSlop(); }

        private void move(MotionEvent event) {
            float x = event.getX();
            float y = event.getY() - getScrollY();
            int threshold = draggingHandle ? dpToPx(getContext(), 2) : touchSlop();
            if (Math.hypot(x - downX, y - downViewportY) > threshold) {
                moved = true;
                resetTapSequence();
                mainHandler.removeCallbacks(longPressTask);
            }
            if (dragging && moved) {
                dragX = x;
                dragViewportY = y;
                extendDrag();
                canvasView.removeCallbacks(edgeScrollTask);
                postEdgeScrollIfNeeded();
            }
        }

        private void up(MotionEvent event) {
            boolean tapped = !moved && !longPressed
                    && event.getEventTime() - downTime < ViewConfiguration.getLongPressTimeout()
                    && Math.hypot(event.getX() - downX, event.getY() - getScrollY() - downViewportY) <= touchSlop();
            if (dragging && moved) {
                dragX = event.getX();
                dragViewportY = event.getY() - getScrollY();
                extendDrag();
            }
            finishPointer();
            if (!tapped) {
                resetTapSequence();
                return;
            }
            boolean eligible = canSelectByTap(event);
            if (eligible && continuesTapSequence(event)) {
                boolean wholeRow = tapCount == 2;
                rememberTap(event, wholeRow ? 0 : 2);
                selectAtTap(event, wholeRow);
                return;
            }
            if (canvasSelectionActive) clearCanvasSelection();
            else post(focusAfterTapTask);
            // A tap that dismisses a selection can also be the first tap on another word.
            rememberTap(event, eligible ? 1 : 0);
        }

        private void rememberTap(MotionEvent event, int count) {
            tapCount = count;
            lastTapTime = event.getEventTime();
            lastTapX = event.getX();
            lastTapY = event.getY();
            lastTapScrollY = getScrollY();
        }

        private void selectAtTap(MotionEvent event, boolean wholeRow) {
            int row = canvasRowAt(event.getY());
            if (wholeRow) {
                selectCanvasRow(row);
                return;
            }
            int offset = canvasOffsetAt(event.getX(), event.getY());
            TerminalCanvasRenderer.LineModel model = canvasModel;
            if (offset >= model.lineEnd(row)) return;
            TerminalSelectionGeometry.Range range = TerminalSelectionGeometry.wordRangeAt(
                    model.text, model.lineStart(row), model.lineEnd(row), offset);
            setCanvasSelection(range.start(), range.endExclusive());
        }

        private void longPress() {
            if (pointerId < 0 || canvasModel == null || !canvasRenderingEnabled || pasteConfirmationVisible) return;
            int offset = canvasOffsetAt(downX, getScrollY() + downViewportY);
            longPressed = true;
            resetTapSequence();
            beginDrag(offset);
            setCanvasSelection(offset, offset);
            canvasView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            requestFocus();
        }

        private void grabHandle(float x, float y) {
            boolean hasStart = canvasRenderer.selectionHandleAnchor(canvasModel, canvasSelectionStart, true, startHandle);
            boolean hasEnd = canvasRenderer.selectionHandleAnchor(canvasModel, canvasSelectionEnd, false, endHandle);
            float startDistance = hasStart ? handleDistance(startHandle, x, y) : Float.POSITIVE_INFINITY;
            float endDistance = hasEnd ? handleDistance(endHandle, x, y) : Float.POSITIVE_INFINITY;
            if (!Float.isFinite(Math.min(startDistance, endDistance))) return;
            boolean grabStart = startDistance <= endDistance;
            PointF handle = grabStart ? startHandle : endHandle;
            draggingHandle = true;
            handleBiasX = x - handle.x;
            // Start at the center of the text row under the grip, regardless of where it was grabbed.
            handleBiasY = y - handle.y + canvasRenderer.rowHeightPx() / 2f
                    + dpToPx(getContext(), SELECTION_HANDLE_GAP_DP) + dpToPx(getContext(), SELECTION_HANDLE_RADIUS_DP);
            beginDrag(grabStart ? canvasSelectionEnd : canvasSelectionStart);
        }

        private float handleDistance(PointF handle, float x, float y) {
            float hitRadius = dpToPx(getContext(), HANDLE_TARGET_DP) / 2f;
            float dx = x - handle.x;
            float dy = y - handle.y;
            if (handle.y < getScrollY() || handle.y > getScrollY() + viewportHeightPx()
                    || Math.abs(dx) > hitRadius || Math.abs(dy) > hitRadius) return Float.POSITIVE_INFINITY;
            return dx * dx + dy * dy;
        }

        private void beginDrag(int anchor) {
            dragging = true;
            fixedOffset = anchor;
            requestDisallowInterceptTouchEvent(true);
        }

        private void extendDrag() {
            float y = getScrollY() + Math.max(0f, Math.min(dragViewportY, viewportHeightPx() - 1f));
            // Release the vertical grab offset at the viewport edge so either endpoint can
            // reach the oldest/newest row even when the finger grabbed below the handle.
            int offset = draggingHandle
                    ? canvasCaretAt(dragX - handleBiasX, y - handleBiasY * (1f - edgePressure()))
                    : canvasOffsetAt(dragX, y);
            TerminalSelectionGeometry.Range range = TerminalSelectionGeometry.selectionRange(fixedOffset, offset);
            setCanvasSelection(range.start(), range.endExclusive());
        }

        private float edgePressure() {
            int height = viewportHeightPx();
            float zone = Math.min(dpToPx(getContext(), EDGE_SCROLL_ZONE_DP), height / 2f);
            if (zone <= 0f) return 0f;
            float distance = Math.min(dragViewportY, height - 1f - dragViewportY);
            return Math.max(0f, Math.min(1f, 1f - distance / zone));
        }

        private int nextEdgeScrollY() {
            int current = getScrollY();
            float pressure = edgePressure();
            if (pressure == 0f) return current;
            int delta = Math.max(1, Math.round(dpToPx(getContext(), MAX_EDGE_SCROLL_DP_PER_FRAME) * pressure * pressure));
            return dragViewportY < viewportHeightPx() / 2f ? Math.max(0, current - delta)
                    : Math.min(maximumScrollY(), current + delta);
        }

        private void postEdgeScrollIfNeeded() {
            if (dragging && canvasSelectionActive && nextEdgeScrollY() != getScrollY()) {
                canvasView.postOnAnimation(edgeScrollTask);
            }
        }

        private void scrollAtEdge() {
            if (!dragging || !canvasSelectionActive) return;
            int next = nextEdgeScrollY();
            if (next == getScrollY()) return;
            scrollTo(0, next);
            extendDrag();
            postEdgeScrollIfNeeded();
        }

        private void finishPointer() {
            mainHandler.removeCallbacks(longPressTask);
            if (canvasView != null) canvasView.removeCallbacks(edgeScrollTask);
            if (dragging) requestDisallowInterceptTouchEvent(false);
            pointerId = -1;
            dragging = false;
            draggingHandle = false;
            longPressed = false;
            moved = false;
        }

        void resetTapSequence() { tapCount = 0; }

        void cancel() {
            finishPointer();
            resetTapSequence();
        }
    }

    private int canvasRowAt(float y) {
        TerminalCanvasRenderer.LineModel model = canvasModel;
        if (model == null || model.lineCount <= 0) return 0;
        return Math.max(0, Math.min(model.lineCount - 1,
                (int) ((y - canvasRenderer.originYPx()) / canvasRenderer.rowHeightPx())));
    }

    /** Maps a point in canvas-view coordinates to a cell-start char offset. */
    private int canvasOffsetAt(float x, float y) {
        TerminalCanvasRenderer.LineModel model = canvasModel;
        if (model == null) return 0;
        int row = canvasRowAt(y);
        int column = Math.max(0, (int) ((x - canvasRenderer.originXPx()) / canvasRenderer.cellStepPx()));
        return TerminalSelectionGeometry.offsetAtColumn(model.text, model.lineStart(row), model.lineEnd(row), column);
    }

    private int canvasCaretAt(float x, float y) {
        TerminalCanvasRenderer.LineModel model = canvasModel;
        if (model == null) return 0;
        int row = canvasRowAt(y);
        float column = (x - canvasRenderer.originXPx()) / canvasRenderer.cellStepPx();
        return TerminalSelectionGeometry.nearestBoundaryAtColumn(model.text,
                model.lineStart(row), model.lineEnd(row), column);
    }

    private boolean selectCanvasRow(int row) {
        TerminalCanvasRenderer.LineModel model = canvasModel;
        if (model == null || row < 0 || row >= model.lineCount) return false;
        TerminalSelectionGeometry.Range range = TerminalSelectionGeometry.lineRange(model, row);
        if (range.start() == range.endExclusive()) return false;
        setCanvasSelection(range.start(), range.endExclusive());
        return true;
    }

    private void setCanvasSelection(int start, int end) {
        boolean began = !canvasSelectionActive;
        if (!began && start == canvasSelectionStart && end == canvasSelectionEnd) return;
        canvasSelectionStart = start;
        canvasSelectionEnd = end;
        if (began) {
            canvasSelectionActive = true;
            selecting = true;
            resetInputConnection();
            activeScrollState().selectionChanged(true, getScrollY());
            startCanvasSelectionActionMode();
        }
        canvasView.invalidate();
        canvasAccessibility.invalidateRoot();
        refreshCanvasSelectionActionMode();
    }

    private void refreshCanvasSelectionActionMode() {
        if (canvasSelectionActive && selectionActionMode != null) {
            selectionActionMode.invalidate();
            selectionActionMode.invalidateContentRect();
        }
    }

    /** Clears the Canvas selection (package-private so tests can drive the mode). */
    void clearCanvasSelection() {
        boolean hadSelection = canvasSelectionActive;
        canvasGestures.cancel();
        canvasSelectionActive = false;
        canvasSelectionStart = 0;
        canvasSelectionEnd = 0;
        if (selecting) {
            selecting = false;
            activeScrollState().selectionChanged(false, getScrollY());
        }
        if (selectionActionMode != null) {
            ActionMode mode = selectionActionMode;
            selectionActionMode = null;
            mode.finish();
        }
        if (hadSelection) {
            canvasView.invalidate();
            canvasAccessibility.invalidateRoot();
            post(resumeAfterSelectionTask);
        }
    }

    /** Selects the whole display text in Canvas mode. */
    void selectAllTerminalText() {
        if (canvasModel != null) setCanvasSelection(0, canvasModel.text.length());
    }

    private boolean hasCanvasSelectionText() {
        return canvasSelectionActive && canvasSelectionStart != canvasSelectionEnd;
    }

    private boolean isCanvasRowSelected(int row) {
        if (!hasCanvasSelectionText() || canvasModel == null || row < 0 || row >= canvasModel.lineCount) {
            return false;
        }
        TerminalSelectionGeometry.Range range = TerminalSelectionGeometry.lineRange(canvasModel, row);
        return range.start() < canvasSelectionEnd && range.endExclusive() > canvasSelectionStart;
    }

    private CommandBlockSpan selectedCommandBlock() {
        if (!canvasSelectionActive || canvasSnapshot == null || canvasModel == null) return null;
        int first = canvasModel.lineOfOffset(canvasSelectionStart);
        int last = canvasModel.lineOfOffset(Math.max(canvasSelectionStart, canvasSelectionEnd - 1));
        CommandBlockSpan selected = null;
        for (CommandBlockSpan block : canvasSnapshot.commandBlockSpans()) {
            if (block.headStartLine() > last) break;
            boolean touchesHead = first < block.headEndExclusive();
            boolean touchesOutput = block.outputStartLine() < block.outputEndExclusive()
                    && first < block.outputEndExclusive() && last >= block.outputStartLine();
            if (!touchesHead && !touchesOutput) continue;
            if (selected != null) return null;
            selected = block;
        }
        return selected;
    }

    private boolean hasCommandOutput(CommandBlockSpan block) {
        return block != null && canvasSnapshot != null && canvasSnapshot.commandOutputEndOffset(block) >= 0;
    }

    private boolean copyCommandOutput(CommandBlockSpan block) {
        if (!hasCommandOutput(block)) return false;
        String output = canvasSnapshot.commandOutputText(block);
        return !output.isEmpty() && copyTerminalText(output);
    }

    private boolean copyCommandOutputAtRow(int row) {
        return canvasSnapshot != null && copyCommandOutput(canvasSnapshot.commandBlockAtLine(row));
    }

    private boolean addPasteMenuItem(Menu menu) {
        if (!canWriteTerminalInput() || menu.findItem(android.R.id.paste) != null) return false;
        menu.add(0, android.R.id.paste, 0, R.string.terminal_action_paste)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        return true;
    }

    private void startCanvasSelectionActionMode() {
        android.view.ActionMode.Callback2 callback = new android.view.ActionMode.Callback2() {
            @Override public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                menu.add(0, android.R.id.copy, 0, R.string.terminal_action_copy)
                        .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS
                                | android.view.MenuItem.SHOW_AS_ACTION_WITH_TEXT);
                menu.add(0, android.R.id.selectAll, 0, R.string.terminal_action_select_all)
                        .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_NEVER);
                addPasteMenuItem(menu);
                menu.add(0, R.id.terminal_copy_command_output, 1, R.string.terminal_action_copy_command_output)
                        .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM | MenuItem.SHOW_AS_ACTION_WITH_TEXT);
                menu.add(0, R.id.terminal_previous_command, 2, R.string.terminal_action_previous_command);
                menu.add(0, R.id.terminal_next_command, 3, R.string.terminal_action_next_command);
                return true;
            }

            @Override public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                menu.findItem(android.R.id.copy).setVisible(hasCanvasSelectionText());
                menu.findItem(R.id.terminal_copy_command_output).setVisible(hasCommandOutput(selectedCommandBlock()));
                menu.findItem(R.id.terminal_previous_command).setVisible(adjacentCommandLine(true) >= 0);
                menu.findItem(R.id.terminal_next_command).setVisible(adjacentCommandLine(false) >= 0);
                return true;
            }

            @Override public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                int id = item.getItemId();
                if (id == android.R.id.copy) {
                    boolean copied = copySelection();
                    if (copied) mode.finish();
                    return copied;
                }
                if (id == R.id.terminal_copy_command_output) {
                    boolean copied = copyCommandOutput(selectedCommandBlock());
                    if (copied) mode.finish();
                    return copied;
                }
                if (id == R.id.terminal_previous_command) return scrollToPreviousCommand();
                if (id == R.id.terminal_next_command) return scrollToNextCommand();
                if (id == android.R.id.selectAll) {
                    selectAllTerminalText();
                    return true;
                }
                if (id == android.R.id.paste) {
                    return pasteFromClipboard();
                }
                return false;
            }

            @Override public void onDestroyActionMode(ActionMode mode) {
                if (selectionActionMode != mode) return;
                selectionActionMode = null;
                clearCanvasSelection();
            }

            @Override public void onGetContentRect(ActionMode mode, View view, Rect outRect) {
                computeCanvasSelectionRect(outRect);
            }
        };
        selectionActionMode = canvasView.startActionMode(callback, ActionMode.TYPE_FLOATING);
    }

    /** Selection bounding rect in canvas-view coordinates for the floating toolbar. */
    private void computeCanvasSelectionRect(Rect outRect) {
        TerminalCanvasRenderer.LineModel model = canvasModel;
        if (model == null || model.lineCount == 0 || !canvasSelectionActive) {
            int middle = Math.max(1, canvasView.getWidth() / 2);
            outRect.set(middle, canvasRenderer.originYPx(), middle + 1,
                    canvasRenderer.originYPx() + canvasRenderer.rowHeightPx());
            return;
        }
        int firstRow = model.lineOfOffset(canvasSelectionStart);
        int lastRow = model.lineOfOffset(Math.max(canvasSelectionStart, canvasSelectionEnd - 1));
        int top = canvasRenderer.originYPx() + firstRow * canvasRenderer.rowHeightPx();
        int bottom = canvasRenderer.originYPx() + (lastRow + 1) * canvasRenderer.rowHeightPx();
        outRect.set(0, top, Math.max(1, canvasView.getWidth()), bottom);
    }

    private final class TranscriptView extends androidx.appcompat.widget.AppCompatTextView {
        private final Paint cursorPaint = new Paint();
        TranscriptView(Context context) { super(context); }
        @Override public boolean onTextContextMenuItem(int id) {
            if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) return pasteFromClipboard();
            return super.onTextContextMenuItem(id);
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            maybeFirePresentProbe();
            Layout layout = getLayout();
            if (layout != null && traceViewport()) {
                int top = ModernTerminalView.this.getScrollY() - getTotalPaddingTop();
                int bottom = top + viewportHeightPx();
                int first = layout.getLineForVertical(top);
                int last = layout.getLineForVertical(bottom - 1);
                if (layout.getLineTop(first) < top) first++;
                if (layout.getLineBottom(last) > bottom) last--;
                if (first <= last) reportViewport(layout.getLineStart(first), layout.getLineEnd(last));
            }
            if (layout == null || selecting) return;
            boolean drawCursor = cursorEnabled && cursorVisible && presentedCursorVisible;
            if (!drawCursor && compositionOverlay.isEmpty()) return;
            int offset = Math.max(0, Math.min(cursorOffset, getText().length()));
            int line = layout.getLineForOffset(offset);
            float x = getTotalPaddingLeft() + layout.getPrimaryHorizontal(offset);
            float y = getTotalPaddingTop() + layout.getLineTop(line);
            float bottom = getTotalPaddingTop() + layout.getLineBottom(line);
            if (drawCursor) {
                cursorPaint.setColor(DraculaPalette.themedForeground());
                canvas.drawRect(x, y, x + Math.max(2f, getTextSize() / 10f), bottom, cursorPaint);
            }
            if (!compositionOverlay.isEmpty()) {
                int viewportTop = ModernTerminalView.this.getScrollY();
                int viewportHeight = ModernTerminalView.this.getHeight()
                        - ModernTerminalView.this.getPaddingTop() - ModernTerminalView.this.getPaddingBottom();
                compositionOverlay.draw(canvas, getPaint(), x, y, getTotalPaddingTop() + layout.getLineBaseline(line),
                        bottom - y, getTotalPaddingLeft(), getWidth() - getTotalPaddingRight(),
                        viewportTop, viewportTop + viewportHeight, getCurrentTextColor(), DraculaPalette.themedBackground());
            }
        }
    }

    private static int dpToPx(Context context, int dp) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, context.getResources().getDisplayMetrics());
    }
}
