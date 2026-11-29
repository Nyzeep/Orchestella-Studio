package io.github.nyzeep.orchestella;

import android.app.Instrumentation;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.BySelector;
import androidx.test.uiautomator.Direction;
import androidx.test.uiautomator.StaleObjectException;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * UI Automator helpers for the W02·04 real-click QA evidence. androidTest-only:
 * the driver walks the production Compose/View UI with the same taps a user
 * would perform and captures screenshots plus visible-text snapshots as
 * evidence; it never injects test-only state into the app under test.
 *
 * <p>androidx.test.uiautomator 2.3.0 notes: {@code UiDevice.typeText},
 * {@code getRootInActiveWindow} and boolean {@code setText} no longer exist, so
 * text entry goes through {@link Instrumentation#sendStringSync} (the same
 * IME/InputConnection path a real keyboard uses), text snapshots parse
 * {@link UiDevice#dumpWindowHierarchy}, and every node access is wrapped in a
 * bounded stale-retry because Compose recomposition invalidates UiObject2
 * references asynchronously.
 */
final class W0204UiDriver {

    private static final long POLL_INTERVAL_MS = 250L;
    private static final int STALE_ATTEMPTS = 6;
    private static final Pattern TEXT_ATTR = Pattern.compile("text=\"([^\"]*)\"");

    private W0204UiDriver() {
    }

    static UiDevice deviceFor(Instrumentation instrumentation) {
        return UiDevice.getInstance(instrumentation);
    }

    /** Wakes the screen and dismisses lockscreen/AOD before driving UI taps. */
    static void wakeAndUnlockDevice(UiDevice ui) {
        try {
            if (!ui.isScreenOn()) {
                ui.wakeUp();
                SystemClock.sleep(500L);
            }
            try {
                ui.executeShellCommand("wm dismiss-keyguard");
            } catch (Exception ignored) {
            }
            SystemClock.sleep(300L);
            if (!ui.isScreenOn()) {
                ui.wakeUp();
                SystemClock.sleep(400L);
            }
        } catch (Exception ignored) {
        }
    }

    /** Types a string into the focused view via the real IME bridge path. */
    static void typeText(Instrumentation instrumentation, String text) {
        instrumentation.sendStringSync(text);
    }

    /**
     * Dismisses first-launch system permission dialogs with the same taps a
     * user would make (the allow/while-using buttons). Stops as soon as no
     * known permission button is visible.
     */
    static void dismissPermissionDialogs(UiDevice ui, int maxRounds) {
        String[] allowTexts = {
                "仅在使用中允许", "在使用中允许", "始终允许", "允许", "本次使用允许",
                "Allow only while using the app", "While using the app", "Allow", "Only this time",
        };
        for (int round = 0; round < maxRounds; round++) {
            boolean clicked = false;
            for (String text : allowTexts) {
                if (clickIfPresent(ui, By.text(text))) {
                    clicked = true;
                    SystemClock.sleep(800L);
                    break;
                }
            }
            if (!clicked) {
                return;
            }
        }
    }

    /** Waits until a node whose text equals {@code text} exists; null on timeout. */
    static UiObject2 awaitText(UiDevice ui, String text, long timeoutMs) {
        return await(ui, By.text(text), timeoutMs);
    }

    /** Waits until a node whose text contains {@code fragment} exists; null on timeout. */
    static UiObject2 awaitTextContains(UiDevice ui, String fragment, long timeoutMs) {
        return await(ui, By.textContains(fragment), timeoutMs);
    }

    /** Waits until a node whose content description contains {@code fragment} exists; null on timeout. */
    static UiObject2 awaitDescContains(UiDevice ui, String fragment, long timeoutMs) {
        return await(ui, By.descContains(fragment), timeoutMs);
    }

    /** Waits until a view with the given resource id exists; null on timeout. */
    static UiObject2 awaitRes(UiDevice ui, String packageName, String resId, long timeoutMs) {
        return await(ui, By.res(packageName + ":id/" + resId), timeoutMs);
    }

    static UiObject2 await(UiDevice ui, BySelector selector, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                UiObject2 node = ui.findObject(selector);
                if (node != null) {
                    return node;
                }
            } catch (StaleObjectException stale) {
                // Tree updated under us; re-query on the next poll.
            }
            SystemClock.sleep(POLL_INTERVAL_MS);
        }
        return null;
    }

    /** Clicks the first node with the exact text after waiting for it; fails closed. */
    static void clickText(UiDevice ui, String text, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (clickIfPresent(ui, By.text(text))) {
                return;
            }
            SystemClock.sleep(POLL_INTERVAL_MS);
        }
        throw new IllegalStateException("text not found for click: " + text);
    }

    /** Clicks the first node whose text contains {@code fragment}; fails closed. */
    static void clickTextContains(UiDevice ui, String fragment, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (clickIfPresent(ui, By.textContains(fragment))) {
                return;
            }
            SystemClock.sleep(POLL_INTERVAL_MS);
        }
        throw new IllegalStateException("text fragment not found for click: " + fragment);
    }

    /** One bounded find+click attempt; false when absent or the tree went stale. */
    static boolean clickIfPresent(UiDevice ui, BySelector selector) {
        for (int attempt = 0; attempt < STALE_ATTEMPTS; attempt++) {
            try {
                UiObject2 node = ui.findObject(selector);
                if (node != null) {
                    node.click();
                    return true;
                }
                return false;
            } catch (StaleObjectException stale) {
                SystemClock.sleep(120L);
            }
        }
        return false;
    }

    /** Scrolls until the text is visible, then clicks it; fails closed. */
    static void scrollToAndClickText(UiDevice ui, String text, long timeoutMs) {
        scrollToAndClickText(ui, null, text, timeoutMs);
    }

    /**
     * Scrolls the anchored container (when found) or the active window until
     * exact {@code text} appears, waiting a quiet settle window after each
     * gesture so Compose Accessibility refreshes before the next scroll; fails
     * closed.
     */
    static void scrollToAndClickText(
            UiDevice ui, String anchorText, String text, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (clickIfPresent(ui, By.text(text))) {
                return;
            }
            boolean scrolled = false;
            if (anchorText != null) {
                UiObject2 container = scrollContainerOf(ui, anchorText);
                if (container != null) {
                    try {
                        container.scroll(Direction.DOWN, 0.85f);
                        scrolled = true;
                    } catch (StaleObjectException ignored) {
                        scrolled = false;
                    }
                }
            }
            if (!scrolled) {
                swipeUp(ui);
            }
            for (int settle = 0; settle < 5 && SystemClock.elapsedRealtime() < deadline; settle++) {
                SystemClock.sleep(300L);
                if (clickIfPresent(ui, By.text(text))) {
                    return;
                }
            }
        }
        throw new IllegalStateException(
                "text not found after scroll: " + text
                        + "; visible=" + visibleTexts(ui, 80));
    }

    /** Scrolls until text containing {@code fragment} is visible, then clicks it; fails closed. */
    static void scrollToAndClickTextContains(UiDevice ui, String fragment, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        int swipes = 0;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (clickIfPresent(ui, By.textContains(fragment))) {
                return;
            }
            if (swipes++ < 8) {
                swipeUp(ui);
                for (int settle = 0; settle < 5 && SystemClock.elapsedRealtime() < deadline; settle++) {
                    SystemClock.sleep(300L);
                    if (clickIfPresent(ui, By.textContains(fragment))) {
                        return;
                    }
                }
            } else {
                SystemClock.sleep(POLL_INTERVAL_MS);
            }
        }
        throw new IllegalStateException(
                "text fragment not found after scroll: " + fragment
                        + "; visible=" + visibleTexts(ui, 80));
    }

    static void swipeUp(UiDevice ui) {
        try {
            ui.swipe(
                    ui.getDisplayWidth() / 2,
                    (int) (ui.getDisplayHeight() * 0.78),
                    ui.getDisplayWidth() / 2,
                    (int) (ui.getDisplayHeight() * 0.22),
                    40);
        } catch (Throwable ignored) {
            // The screen may be too small for the swipe; polling still applies.
        }
    }

    /**
     * Walks up from a node whose text contains {@code anchorText} to find the
     * nearest scrollable ancestor container, avoiding unrelated background
     * scrollables matched by a global {@code By.scrollable(true)} query.
     */
    static UiObject2 scrollContainerOf(UiDevice ui, String anchorText) {
        for (int attempt = 0; attempt < STALE_ATTEMPTS; attempt++) {
            try {
                UiObject2 anchor = ui.findObject(By.textContains(anchorText));
                if (anchor == null) {
                    return null;
                }
                UiObject2 current = anchor.getParent();
                while (current != null) {
                    if (current.isScrollable()) {
                        return current;
                    }
                    current = current.getParent();
                }
                return null;
            } catch (StaleObjectException stale) {
                SystemClock.sleep(120L);
            }
        }
        return null;
    }

    /**
     * Fallback/diagnostic helper using the live {@link AccessibilityNodeInfo}
     * tree from {@link Instrumentation#getUiAutomation()} to scroll the anchored
     * container forward and bring {@code targetFragment} into view, returning a
     * compact diagnostic summary string.
     */
    static String scrollTargetIntoViewViaA11y(
            Instrumentation inst, String anchorText, String targetFragment) {
        try {
            AccessibilityNodeInfo root = inst.getUiAutomation().getRootInActiveWindow();
            if (root == null) {
                return "targetFound=false;root=null";
            }
            AccessibilityNodeInfo targetNode = findA11yNodeByTextContains(root, targetFragment);
            AccessibilityNodeInfo anchorNode = findA11yNodeByTextContains(root, anchorText);

            boolean targetFound = targetNode != null;
            boolean visible = false;
            boolean showOnScreen = false;
            String targetBounds = "none";
            if (targetNode != null) {
                Rect r = new Rect();
                targetNode.getBoundsInScreen(r);
                targetBounds = r.toShortString();
                visible = targetNode.isVisibleToUser();
                showOnScreen = targetNode.performAction(
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.getId());
            }

            AccessibilityNodeInfo cursor = anchorNode != null ? anchorNode.getParent()
                    : (targetNode != null ? targetNode.getParent() : null);
            AccessibilityNodeInfo scrollable = null;
            while (cursor != null) {
                if (cursor.isScrollable()) {
                    scrollable = cursor;
                    break;
                }
                cursor = cursor.getParent();
            }

            boolean scrollFwd = false;
            String containerBounds = "none";
            String containerActions = "none";
            if (scrollable != null) {
                Rect cb = new Rect();
                scrollable.getBoundsInScreen(cb);
                containerBounds = cb.toShortString();
                containerActions = String.valueOf(scrollable.getActionList().size());
                scrollFwd = scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
            }

            return "targetFound=" + targetFound
                    + ";visible=" + visible
                    + ";targetBounds=" + targetBounds
                    + ";showOnScreen=" + showOnScreen
                    + ";scrollFwd=" + scrollFwd
                    + ";containerBounds=" + containerBounds
                    + ";actions=" + containerActions;
        } catch (Throwable t) {
            return "a11yError=" + t.getClass().getSimpleName() + ":" + t.getMessage();
        }
    }

    private static AccessibilityNodeInfo findA11yNodeByTextContains(
            AccessibilityNodeInfo node, String fragment) {
        if (node == null) {
            return null;
        }
        CharSequence text = node.getText();
        if (text != null && text.toString().contains(fragment)) {
            return node;
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            AccessibilityNodeInfo match = findA11yNodeByTextContains(child, fragment);
            if (match != null) {
                return match;
            }
        }
        return null;
    }

    /**
     * Returns the smallest ancestor of the node containing {@code markerText}
     * whose subtree also contains a node with {@code actionText}. Used to scope
     * a card-level CTA (e.g. the Debian card's 创建实例 button) so identical
     * button labels on sibling cards are never clicked. Scrolls while the
     * marker is off-screen; a visible marker without the action text fails
     * closed with the visible texts for diagnosis.
     */
    static UiObject2 cardScope(UiDevice ui, String markerText, String actionText, long timeoutMs) {
        return findCardScope(ui, markerText, actionText, true, timeoutMs);
    }

    private static UiObject2 findCardScope(
            UiDevice ui, String markerText, String targetText, boolean exactTarget, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        int missScrolls = 0;
        int structureScrolls = 0;
        while (SystemClock.elapsedRealtime() < deadline) {
            boolean markerSeen = false;
            try {
                UiObject2 marker = ui.findObject(By.textContains(markerText));
                if (marker != null) {
                    markerSeen = true;
                    UiObject2 scope = smallestAncestorContaining(marker, targetText, exactTarget);
                    if (scope != null) {
                        return scope;
                    }
                    // The card CTA sits below the fold (lazy list has not
                    // composed it yet); a short swipe brings it on-screen
                    // while the card title usually stays visible.
                    if (++structureScrolls > 4) {
                        List<String> visible = visibleTexts(ui, 60);
                        throw new IllegalStateException(
                                "no ancestor of '" + markerText + "' contains '" + targetText
                                        + "'; visible=" + visible);
                    }
                }
            } catch (StaleObjectException stale) {
                // Re-query on the next poll.
            }
            if (!markerSeen && missScrolls++ >= 2) {
                List<String> visible = visibleTexts(ui, 60);
                throw new IllegalStateException(
                        "marker text not found: " + markerText + "; visible=" + visible);
            }
            swipeUp(ui);
            SystemClock.sleep(POLL_INTERVAL_MS);
        }
        throw new IllegalStateException("card scope timeout: " + markerText);
    }

    private static UiObject2 smallestAncestorContaining(
            UiObject2 marker, String targetText, boolean exactTarget) {
        UiObject2 current = marker.getParent();
        while (current != null) {
            UiObject2 match = exactTarget
                    ? findDescendantByText(current, targetText)
                    : findDescendantByTextContains(current, targetText);
            if (match != null) {
                return current;
            }
            current = current.getParent();
        }
        return null;
    }

    /**
     * Returns the smallest ancestor of the node containing {@code cardTitle}
     * whose subtree also carries a 状态： status node. Re-resolve this scope on
     * every poll: Compose recomposition invalidates cached UiObject2
     * references, so long-running waits must never hold one across updates.
     */
    static UiObject2 statusScope(UiDevice ui, String cardTitle, long timeoutMs) {
        return findCardScope(ui, cardTitle, "状态：", false, timeoutMs);
    }

    /** Scrolls the card/action into view via {@link #cardScope} and clicks {@code actionText}. */
    static void clickCardAction(UiDevice ui, String cardTitle, String actionText, long timeoutMs) {
        UiObject2 scope = cardScope(ui, cardTitle, actionText, timeoutMs);
        clickChildByText(scope, actionText);
    }

    /** Clicks a descendant of {@code scope} whose text equals {@code text}; fails closed. */
    static void clickChildByText(UiObject2 scope, String text) {
        for (int attempt = 0; attempt < STALE_ATTEMPTS; attempt++) {
            try {
                UiObject2 target = findDescendantByText(scope, text);
                if (target != null) {
                    target.click();
                    return;
                }
                throw new IllegalStateException("child text not found: " + text);
            } catch (StaleObjectException stale) {
                SystemClock.sleep(120L);
            }
        }
        throw new IllegalStateException("child text click kept failing stale: " + text);
    }

    static UiObject2 findDescendantByText(UiObject2 scope, String text) {
        if (text.equals(scope.getText())) {
            return scope;
        }
        for (UiObject2 child : scope.getChildren()) {
            UiObject2 found = findDescendantByText(child, text);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    static UiObject2 findDescendantByTextContains(UiObject2 scope, String fragment) {
        String own = scope.getText();
        if (own != null && own.contains(fragment)) {
            return scope;
        }
        for (UiObject2 child : scope.getChildren()) {
            UiObject2 found = findDescendantByTextContains(child, fragment);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** Captures a PNG screenshot into {@code shotsDir} and returns the file path. */
    static Path screenshot(UiDevice ui, Path shotsDir, String label) {
        try {
            Files.createDirectories(shotsDir);
            File out = Files.createTempFile(shotsDir, "shot-" + System.currentTimeMillis() + "-" + label + "-", ".png")
                    .toFile();
            boolean ok = ui.takeScreenshot(out);
            Path path = out.toPath();
            if (!ok || !Files.isRegularFile(path) || Files.size(path) == 0) {
                Files.deleteIfExists(path);
                return null;
            }
            return path;
        } catch (Throwable failure) {
            // Screenshot evidence must never fail the probe run itself.
            return null;
        }
    }

    /**
     * Flattens the visible text attributes of the current window hierarchy into
     * a compact evidence snapshot (documents the UI states the probe drove
     * through without relying on removed root-node APIs).
     */
    static List<String> visibleTexts(UiDevice ui, int maxNodes) {
        List<String> texts = new ArrayList<>();
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            ui.dumpWindowHierarchy(buffer);
            String dump = buffer.toString(StandardCharsets.UTF_8);
            Matcher matcher = TEXT_ATTR.matcher(dump);
            while (matcher.find() && texts.size() < maxNodes) {
                String value = matcher.group(1).trim();
                if (!value.isEmpty() && !texts.contains(value)) {
                    texts.add(value);
                }
            }
        } catch (Throwable ignored) {
            // Evidence snapshots must never fail the probe run itself.
        }
        return texts;
    }
}
