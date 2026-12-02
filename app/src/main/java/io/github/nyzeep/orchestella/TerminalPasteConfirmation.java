package io.github.nyzeep.orchestella;

import android.app.Activity;
import io.github.nyzeep.orchestella.terminal.TerminalPasteGuard;
import io.github.nyzeep.orchestella.ui.design.components.OeDialogHost;
import io.github.nyzeep.orchestella.ui.design.components.OeDialogs;
import java.util.function.BooleanSupplier;

/** Mediates clipboard consent for the Activity's current terminal binding. */
final class TerminalPasteConfirmation {
    private final Activity activity;
    private final ModernTerminalView terminal;
    private final BooleanSupplier terminalActive;
    private OeDialogHost.Handle pending;

    TerminalPasteConfirmation(Activity activity, ModernTerminalView terminal,
                              BooleanSupplier terminalActive) {
        this.activity = activity;
        this.terminal = terminal;
        this.terminalActive = terminalActive;
    }

    boolean allowPaste(String text) {
        if (!terminalActive.getAsBoolean() || (pending != null && pending.isShowing())) return false;
        if (!TerminalPasteGuard.requiresConfirmation(text)) return true;

        long target = terminal.pasteTargetGeneration();
        TerminalPasteGuard.Summary summary = TerminalPasteGuard.summarize(
                text, terminal.isBracketedPasteEnabled());
        pending = OeDialogs.confirm(
                activity,
                activity.getString(R.string.terminal_paste_confirm_title),
                message(summary),
                activity.getString(R.string.terminal_paste_confirm_action),
                activity.getString(R.string.terminal_paste_cancel_action),
                true,
                true,
                () -> {
                    if (isCurrentTarget(target)) terminal.pasteConfirmedText(text);
                },
                userInitiated -> {
                    pending = null;
                    terminal.setPasteConfirmationVisible(false);
                    if (userInitiated) {
                        terminal.post(() -> {
                            if (pending == null && isCurrentTarget(target)) terminal.requestTerminalFocus();
                        });
                    }
                });
        if (pending != null && pending.isShowing()) terminal.setPasteConfirmationVisible(true);
        return false;
    }

    void dismiss() {
        if (pending != null) pending.dismiss();
        pending = null;
    }

    private boolean isCurrentTarget(long target) {
        return terminalActive.getAsBoolean() && terminal.pasteTargetGeneration() == target;
    }

    private String message(TerminalPasteGuard.Summary summary) {
        String preview = String.join("\n", summary.previewLines());
        if (summary.lineCount() > summary.previewLines().size()) preview += "\n…";
        return activity.getString(R.string.terminal_paste_summary,
                summary.lineCount(), summary.characterCount())
                + "\n" + activity.getString(summary.bracketedPaste()
                        ? R.string.terminal_paste_bracketed_on : R.string.terminal_paste_bracketed_off)
                + "\n\n" + activity.getString(
                        R.string.terminal_paste_preview, summary.previewLines().size(), preview);
    }
}
