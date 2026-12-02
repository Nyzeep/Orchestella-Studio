package io.github.nyzeep.orchestella.terminal;

import android.graphics.Rect;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat;
import androidx.core.view.accessibility.AccessibilityNodeProviderCompat;
import androidx.customview.widget.ExploreByTouchHelper;
import io.github.nyzeep.orchestella.R;
import io.github.nyzeep.orchestella.terminal.TerminalCanvasRenderer.LineModel;
import io.github.nyzeep.orchestella.terminal.TerminalScreenModel.Snapshot;
import io.github.nyzeep.orchestella.terminal.TerminalScreenModel.Snapshot.CommandBlockSpan;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.IntPredicate;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/** Exposes the Canvas transcript as one virtual accessibility node per visible display row. */
public class TerminalCanvasAccessibilityHelper extends ExploreByTouchHelper {
    private static final int[] NO_ROW_IDS = {};

    private final View host;
    private final Supplier<LineModel> modelSupplier;
    private final Supplier<TerminalCanvasRenderer> rendererSupplier;
    private final IntSupplier viewportTopPx;
    private final IntSupplier viewportHeightPx;
    private final BooleanSupplier selectionAvailable;
    private final Runnable copySelection;
    private final Supplier<Snapshot> snapshotSupplier;
    private final IntPredicate rowSelected;
    private final IntPredicate selectRow;
    private final IntPredicate copyOutput;
    private AccessibilityNodeProviderCompat visibleNodeProvider;
    private LineModel lastModel;
    private Snapshot lastSnapshot;
    private int nextRowId;
    private int[] rowIds = NO_ROW_IDS;

    public TerminalCanvasAccessibilityHelper(View host,
            Supplier<LineModel> modelSupplier,
            Supplier<TerminalCanvasRenderer> rendererSupplier,
            IntSupplier viewportTopPx,
            IntSupplier viewportHeightPx,
            BooleanSupplier selectionAvailable,
            Runnable copySelection) {
        this(host, modelSupplier, rendererSupplier, viewportTopPx, viewportHeightPx,
                selectionAvailable, copySelection, () -> null, row -> false, null, row -> false);
    }

    /** The model and snapshot suppliers refer to the same presented frame. Callbacks take display row indexes. */
    public TerminalCanvasAccessibilityHelper(View host,
            Supplier<LineModel> modelSupplier,
            Supplier<TerminalCanvasRenderer> rendererSupplier,
            IntSupplier viewportTopPx,
            IntSupplier viewportHeightPx,
            BooleanSupplier selectionAvailable,
            Runnable copySelection,
            Supplier<Snapshot> snapshotSupplier,
            IntPredicate rowSelected,
            IntPredicate selectRow,
            IntPredicate copyOutput) {
        super(host);
        this.host = host;
        this.modelSupplier = modelSupplier;
        this.rendererSupplier = rendererSupplier;
        this.viewportTopPx = viewportTopPx;
        this.viewportHeightPx = viewportHeightPx;
        this.selectionAvailable = selectionAvailable;
        this.copySelection = copySelection;
        this.snapshotSupplier = snapshotSupplier;
        this.rowSelected = rowSelected;
        this.selectRow = selectRow;
        this.copyOutput = copyOutput;
    }

    @Override public AccessibilityNodeProviderCompat getAccessibilityNodeProvider(View view) {
        if (visibleNodeProvider == null) {
            AccessibilityNodeProviderCompat delegate = super.getAccessibilityNodeProvider(view);
            // AndroidX handles focus and direct provider requests before consulting subclass actions.
            visibleNodeProvider = new AccessibilityNodeProviderCompat() {
                @Override public AccessibilityNodeInfoCompat createAccessibilityNodeInfo(int id) {
                    return id == HOST_ID || isVisibleId(id) ? delegate.createAccessibilityNodeInfo(id) : null;
                }

                @Override public boolean performAction(int id, int action, Bundle arguments) {
                    boolean clearingFocus = action == AccessibilityNodeInfoCompat.ACTION_CLEAR_ACCESSIBILITY_FOCUS
                            || action == AccessibilityNodeInfoCompat.ACTION_CLEAR_FOCUS;
                    return (id == HOST_ID || clearingFocus || isVisibleId(id))
                            && delegate.performAction(id, action, arguments);
                }

                @Override public AccessibilityNodeInfoCompat findFocus(int focus) {
                    int id = focus == AccessibilityNodeInfo.FOCUS_ACCESSIBILITY
                            ? getAccessibilityFocusedVirtualViewId() : getKeyboardFocusedVirtualViewId();
                    return createAccessibilityNodeInfo(id);
                }
            };
        }
        return visibleNodeProvider;
    }

    private record VisibleRows(LineModel model, Snapshot snapshot, Rect clip,
            int originY, int rowHeight, int first, int last, int[] ids) {
        int rowForId(int id) {
            for (int row = first; row <= last; row++) {
                if (ids[row] == id) return row;
            }
            return INVALID_ID;
        }
    }

    private VisibleRows visibleRows() {
        LineModel model = modelSupplier.get();
        Snapshot snapshot = snapshotSupplier.get();
        updateRowIds(model, snapshot);
        TerminalCanvasRenderer renderer = rendererSupplier.get();
        if (model == null || renderer == null || renderer.rowHeightPx() <= 0) return null;

        int top = viewportTopPx.getAsInt();
        Rect clip = new Rect(0, top, host.getWidth(), top + Math.max(0, viewportHeightPx.getAsInt()));
        if (host.isAttachedToWindow()) {
            Rect visible = new Rect();
            if (!host.getLocalVisibleRect(visible) || !clip.intersect(visible)) return null;
        }
        if (clip.isEmpty()) return null;
        int originY = renderer.originYPx();
        int rowHeight = renderer.rowHeightPx();
        int[] rows = TerminalCanvasRenderer.visibleRowRange(clip.top, clip.bottom, originY, rowHeight, model.lineCount);
        return new VisibleRows(model, snapshot, clip, originY, rowHeight, rows[0], rows[1], rowIds);
    }

    /** Retires old node IDs at a session, buffer or display epoch boundary. */
    public void retireVirtualRows() {
        rowIds = NO_ROW_IDS;
        lastModel = null;
        lastSnapshot = null;
    }

    private void updateRowIds(LineModel model, Snapshot snapshot) {
        if (model == lastModel && snapshot == lastSnapshot) return;
        if (model == null) {
            retireVirtualRows();
            return;
        }
        boolean historyShifted = snapshot != null && lastSnapshot != null
                && snapshot.evictedHistoryRows != lastSnapshot.evictedHistoryRows;
        int[] ids = new int[model.lineCount];
        if ((long) nextRowId + ids.length > Integer.MAX_VALUE) {
            retireVirtualRows();
            nextRowId = 0;
        }
        // Preserve unchanged rows while output rewrites the active row. A shifted
        // history can reuse the same text at a different location, so retire its IDs.
        int stableRows = historyShifted ? 0 : Math.min(rowIds.length, ids.length);
        Set<Integer> stableCommands = stableRows == 0 ? Set.of() : stableCommandHeads(model, snapshot);
        for (int row = 0; row < ids.length; row++) {
            boolean sameRow = row < stableRows && sameText(model, lastModel, row, row + 1)
                    && sameCommandContext(snapshot, row, stableCommands);
            ids[row] = sameRow ? rowIds[row] : nextRowId++;
        }
        rowIds = ids;
        lastModel = model;
        lastSnapshot = snapshot;
    }

    private Set<Integer> stableCommandHeads(LineModel model, Snapshot snapshot) {
        if (snapshot == null || lastSnapshot == null || snapshot.commandBlockSpans().isEmpty()
                || lastSnapshot.commandBlockSpans().isEmpty()) return Set.of();
        Set<Integer> starts = new HashSet<>();
        for (CommandBlockSpan block : snapshot.commandBlockSpans()) {
            int first = block.headStartLine();
            int end = block.headEndExclusive();
            CommandBlockSpan previous = lastSnapshot.commandBlockAtLine(first);
            if (previous != null && previous.headStartLine() == first && previous.headEndExclusive() == end
                    && sameText(model, lastModel, first, end)) starts.add(first);
        }
        return starts;
    }

    private boolean sameCommandContext(Snapshot snapshot, int row, Set<Integer> stableCommands) {
        CommandBlockSpan block = snapshot == null ? null : snapshot.commandBlockAtLine(row);
        CommandBlockSpan previous = lastSnapshot == null ? null : lastSnapshot.commandBlockAtLine(row);
        if (block == null || previous == null) return block == previous;
        return block.headStartLine() == previous.headStartLine() && stableCommands.contains(block.headStartLine());
    }

    private static boolean sameText(LineModel current, LineModel previous, int first, int end) {
        int start = current.lineStart(first);
        int oldStart = previous.lineStart(first);
        int length = current.lineEnd(end - 1) - start;
        return length == previous.lineEnd(end - 1) - oldStart
                && current.text.regionMatches(start, previous.text, oldStart, length);
    }

    private boolean isVisibleId(int id) {
        VisibleRows rows = visibleRows();
        return rows != null && rows.rowForId(id) != INVALID_ID;
    }

    @Override protected int getVirtualViewAt(float x, float y) {
        VisibleRows rows = visibleRows();
        if (rows == null || !(x >= rows.clip.left && x < rows.clip.right
                && y >= rows.clip.top && y < rows.clip.bottom) || y < rows.originY) return INVALID_ID;
        int row = (int) ((y - rows.originY) / rows.rowHeight);
        return row >= rows.first && row <= rows.last ? rows.ids[row] : INVALID_ID;
    }

    @Override protected void getVisibleVirtualViews(List<Integer> ids) {
        VisibleRows rows = visibleRows();
        if (rows == null) return;
        for (int row = rows.first; row <= rows.last; row++) ids.add(rows.ids[row]);
    }

    @Override protected void onPopulateNodeForVirtualView(int id, AccessibilityNodeInfoCompat node) {
        VisibleRows rows = visibleRows();
        int row = rows == null ? INVALID_ID : rows.rowForId(id);
        if (row == INVALID_ID) {
            // Internal hover-exit and clear-focus events can still populate a retired ID.
            node.setBoundsInParent(new Rect());
            node.setText("");
            node.setEnabled(false);
            node.setFocusable(false);
            return;
        }

        int top = rows.originY + row * rows.rowHeight;
        node.setBoundsInParent(new Rect(rows.clip.left, Math.max(top, rows.clip.top),
                rows.clip.right, Math.min(top + rows.rowHeight, rows.clip.bottom)));
        node.setClassName(TextView.class.getName());
        String line = rows.model.text.substring(rows.model.lineStart(row), rows.model.lineEnd(row));
        String label = TextUtils.getTrimmedLength(line) == 0 ? host.getContext().getString(R.string.terminal_a11y_blank_row) : line;
        node.setText(label);

        CommandBlockSpan block = commandBlock(rows, row);
        if (block != null && row >= block.headStartLine() && row < block.headEndExclusive()) {
            node.setContentDescription(host.getContext().getString(R.string.terminal_a11y_command_row, label));
        }
        boolean selected = rowSelected.test(row);
        node.setSelected(selected);
        if (selected) node.setStateDescription(host.getContext().getString(R.string.terminal_a11y_row_selected));
        if (canSelect(rows.model, row)) {
            node.addAction(AccessibilityActionCompat.ACTION_SELECT);
            addAction(node, R.id.terminal_select_row, R.string.terminal_action_select_row);
        }
        if (selectionAvailable.getAsBoolean()) {
            node.addAction(AccessibilityActionCompat.ACTION_COPY);
            addAction(node, R.id.terminal_copy_selection, R.string.terminal_action_copy);
        }
        if (hasCommandOutput(rows, block)) {
            addAction(node, R.id.terminal_copy_command_output, R.string.terminal_action_copy_command_output);
        }
    }

    @Override protected boolean onPerformActionForVirtualView(int id, int action, Bundle arguments) {
        VisibleRows rows = visibleRows();
        int row = rows == null ? INVALID_ID : rows.rowForId(id);
        if (row == INVALID_ID) return false;
        if (action == AccessibilityNodeInfoCompat.ACTION_COPY || action == R.id.terminal_copy_selection) {
            if (!selectionAvailable.getAsBoolean()) return false;
            copySelection.run();
            return true;
        }
        if (action == AccessibilityNodeInfoCompat.ACTION_SELECT || action == R.id.terminal_select_row) {
            return canSelect(rows.model, row) && selectRow.test(row);
        }
        return action == R.id.terminal_copy_command_output && hasCommandOutput(rows, commandBlock(rows, row))
                && copyOutput.test(row);
    }

    private boolean canSelect(LineModel model, int row) {
        return selectRow != null && model.lineStart(row) < model.lineEnd(row);
    }

    private static CommandBlockSpan commandBlock(VisibleRows rows, int row) {
        return rows.snapshot == null ? null : rows.snapshot.commandBlockAtLine(row);
    }

    private static boolean hasCommandOutput(VisibleRows rows, CommandBlockSpan block) {
        if (block == null || block.outputStartLine() < 0 || block.outputStartLine() >= block.outputEndExclusive()
                || block.outputEndExclusive() > rows.model.lineCount) return false;
        int end = rows.snapshot.commandOutputEndOffset(block);
        return end > rows.model.lineStart(block.outputStartLine()) && end <= rows.model.text.length();
    }

    private void addAction(AccessibilityNodeInfoCompat node, int id, int label) {
        node.addAction(new AccessibilityActionCompat(id, host.getContext().getString(label)));
    }
}
