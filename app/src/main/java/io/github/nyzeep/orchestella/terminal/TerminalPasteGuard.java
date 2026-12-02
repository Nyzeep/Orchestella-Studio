package io.github.nyzeep.orchestella.terminal;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Classifies clipboard text before it reaches the terminal input stream. */
public final class TerminalPasteGuard {
    private static final int MAX_DIRECT_CHARACTERS = 4096;
    private static final int MAX_PREVIEW_LINES = 3;
    private static final int MAX_PREVIEW_CHARACTERS = 40;
    private static final int MAX_REDACTION_SCAN_CHARACTERS = 160;
    private static final String MASKED_LINE = "••••";
    private static final Pattern CREDENTIAL_LABEL = Pattern.compile(
            "\\b[a-z0-9_-]{0,24}(?:password|passwd|passphrase|secret|token|api[_-]?key|access[_-]?key)"
                    + "\\s*[\"']?\\s*[:=]"
                    + "|--(?:password|passwd|passphrase|secret|token|api-key|access-key)(?:\\s|=)"
                    + "|\\bauthorization\\s*[:=]|\\bbearer\\s+\\S"
                    + "|://[^\\s/@]+:[^\\s/@]+@",
            Pattern.CASE_INSENSITIVE);

    public record Summary(int lineCount, int characterCount, List<String> previewLines,
                          boolean bracketedPaste) {}

    private TerminalPasteGuard() {}

    public static boolean requiresConfirmation(String text) {
        int characters = 0;
        for (int offset = 0; offset < text.length();) {
            int codePoint = text.codePointAt(offset);
            if (++characters > MAX_DIRECT_CHARACTERS
                    || isLineBreak(codePoint)
                    || isDangerousControl(codePoint)) {
                return true;
            }
            offset += Character.charCount(codePoint);
        }
        return false;
    }

    /** Summarizes the text without allocating a copy of its unshown lines. */
    public static Summary summarize(String text, boolean bracketedPaste) {
        List<String> preview = new ArrayList<>(MAX_PREVIEW_LINES);
        int lineCount = 1;
        int characterCount = 0;
        int lineStart = 0;
        boolean privateKey = false;
        for (int offset = 0; offset < text.length();) {
            int codePoint = text.codePointAt(offset);
            int next = offset + Character.charCount(codePoint);
            characterCount++;
            if (isLineBreak(codePoint)) {
                if (lineCount <= MAX_PREVIEW_LINES) {
                    privateKey = addPreviewLine(preview, text, lineStart, offset, privateKey);
                }
                if (codePoint == '\r' && next < text.length() && text.charAt(next) == '\n') {
                    next++;
                    characterCount++;
                }
                lineCount++;
                lineStart = next;
            }
            offset = next;
        }
        if (lineCount <= MAX_PREVIEW_LINES) {
            addPreviewLine(preview, text, lineStart, text.length(), privateKey);
        }
        return new Summary(lineCount, characterCount, List.copyOf(preview), bracketedPaste);
    }

    private static boolean addPreviewLine(List<String> preview, String text, int start, int end,
                                          boolean privateKey) {
        StringBuilder sample = new StringBuilder();
        int characters = 0;
        int boundary = 0;
        int offset = start;
        while (offset < end && characters < MAX_REDACTION_SCAN_CHARACTERS) {
            int codePoint = text.codePointAt(offset);
            sample.appendCodePoint(isDangerousControl(codePoint) ? 0xFFFD : codePoint);
            offset += Character.charCount(codePoint);
            if (++characters == MAX_PREVIEW_CHARACTERS) boundary = sample.length();
        }
        String line = sample.toString();
        boolean beginsPrivateKey = line.contains("-----BEGIN ") && line.contains(" PRIVATE KEY-----");
        boolean endsPrivateKey = line.contains("-----END ") && line.contains(" PRIVATE KEY-----");
        // Inspect the original range so separators such as tabs remain visible to the matcher.
        boolean hasCredential = CREDENTIAL_LABEL.matcher(text).region(start, offset).find();
        if (privateKey || beginsPrivateKey || endsPrivateKey || hasCredential) {
            preview.add(MASKED_LINE);
        } else {
            preview.add(characters <= MAX_PREVIEW_CHARACTERS ? line : line.substring(0, boundary) + "…");
        }
        return (privateKey || beginsPrivateKey) && !endsPrivateKey;
    }

    private static boolean isLineBreak(int codePoint) {
        return codePoint == '\r' || codePoint == '\n' || codePoint == 0x85
                || codePoint == 0x2028 || codePoint == 0x2029;
    }

    private static boolean isDangerousControl(int codePoint) {
        // ISO controls include C0, DEL and C1. Bidi controls can disguise what the preview says.
        return Character.isISOControl(codePoint)
                || codePoint == 0x061C || codePoint == 0x200E || codePoint == 0x200F
                || (codePoint >= 0x202A && codePoint <= 0x202E)
                || (codePoint >= 0x2066 && codePoint <= 0x2069);
    }
}
