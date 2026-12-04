package io.github.nyzeep.orchestella;

import android.app.Instrumentation;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Insets;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.SystemClock;
import android.view.Display;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.BySelector;
import androidx.test.uiautomator.Direction;
import androidx.test.uiautomator.StaleObjectException;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy;
import io.github.nyzeep.orchestella.W0204ScrollGeometry.Move;
import io.github.nyzeep.orchestella.W0204ScrollGeometry.Position;
import io.github.nyzeep.orchestella.W0204ScrollGeometry.Search;
import io.github.nyzeep.orchestella.W0204ScrollGeometry.Swipe;
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3DistroIcons;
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
    private static final long SCROLL_SETTLE_MS = 750L;
    private static final int STALE_ATTEMPTS = 6;
    private static final int MAX_TEXT_SCROLLS = 16;
    private static final int MAX_CARD_SCROLLS = 8;
    private static final int SWIPE_STEPS = 60;
    private static final int APP_BAR_HEIGHT_DP = 72;
    private static final int DISTRO_NAV_BAR_HEIGHT_DP = 62;
    private static final int FLOATING_NAV_MIN_INSET_DP = 21;
    private static final int EDGE_MARGIN_DP = 8;
    private static final String UML_ROOTFS_CARD_TITLE = "UML rootfs (Alpine minirootfs)";
    private static final Pattern TEXT_ATTR = Pattern.compile("text=\"([^\"]*)\"");
    private static volatile WindowManager displayWindowManager;

    private W0204UiDriver() {
    }

    static UiDevice deviceFor(Instrumentation instrumentation) {
        displayWindowManager = windowManagerFor(instrumentation.getTargetContext());
        return UiDevice.getInstance(instrumentation);
    }

    private static WindowManager windowManagerFor(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return null;
        }
        DisplayManager manager = context.getSystemService(DisplayManager.class);
        Display display = manager == null ? null : manager.getDisplay(Display.DEFAULT_DISPLAY);
        if (display == null) {
            return null;
        }
        try {
            return context.createDisplayContext(display)
                    .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION, null)
                    .getSystemService(WindowManager.class);
        } catch (IllegalArgumentException | IllegalStateException unavailable) {
            return null;
        }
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
        // The existing W0105 entry point also opens lazy distro cards by title.
        if (isDistroTitle(text)) {
            scrollToTarget(ui, null, By.text(text), "text not found for click: " + text, timeoutMs, true, true);
            return;
        }
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (clickIfPresent(ui, By.text(text))) {
                return;
            }
            SystemClock.sleep(POLL_INTERVAL_MS);
        }
        throw new IllegalStateException("text not found for click: " + text);
    }

    private static boolean isDistroTitle(String text) {
        return Oe3DistroIcons.INSTANCE.getEntries().stream().anyMatch(icon -> text.equals(icon.getDisplayName()));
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
        scrollToTarget(ui, anchorText, By.text(text), "text not found after scroll: " + text,
                timeoutMs, isDistroTitle(text), true);
    }

    /** Scrolls until text containing {@code fragment} is visible, then clicks it; fails closed. */
    static void scrollToAndClickTextContains(UiDevice ui, String fragment, long timeoutMs) {
        scrollToTarget(ui, null, By.textContains(fragment), "text fragment not found after scroll: " + fragment,
                timeoutMs, isDistroTitle(fragment), true);
    }

    static UiObject2 tryScrollToText(UiDevice ui, String text, long timeoutMs) {
        return scrollToTarget(ui, null, By.text(text), "text not found after scroll: " + text,
                timeoutMs, false, false);
    }

    static void selectWizardStrategy(UiDevice ui, ExecutionStrategy strategy, long timeoutMs) {
        scrollToTarget(ui, "执行策略与能力边界", wizardStrategyOption(strategy),
                "wizard strategy option not found: " + strategy, timeoutMs, false, true);
        requireWizardStrategySelected(ui, strategy, timeoutMs);
    }

    static void requireWizardStrategySelected(UiDevice ui, ExecutionStrategy strategy, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        BySelector selector = wizardStrategyOption(strategy);
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                UiObject2 option = ui.findObject(selector);
                if (option != null && option.isSelected()) return;
            } catch (StaleObjectException stale) {
                // Compose may replace the selected option as the preflight completes.
            }
            SystemClock.sleep(POLL_INTERVAL_MS);
        }
        throw new IllegalStateException("wizard strategy is not selected: " + strategy
                + "; visible=" + visibleTexts(ui, 80));
    }

    private static BySelector wizardStrategyOption(ExecutionStrategy strategy) {
        return By.res("wizard:strategy-option:" + strategy.name());
    }

    private static UiObject2 scrollToTarget(
            UiDevice ui, String anchorText, BySelector selector, String notFound, long timeoutMs,
            boolean distroPage, boolean click) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        long nextScrollAt = SystemClock.elapsedRealtime() + SCROLL_SETTLE_MS;
        boolean reachedBoundary = false;
        Search search = new Search(MAX_TEXT_SCROLLS);
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                W0204ScrollGeometry viewport = safeViewport(ui, distroPage);
                UiObject2 target = ui.findObject(selector);
                Rect bounds = target == null ? null : target.getVisibleBounds();
                Position position = positionOf(viewport, bounds);
                if (position == Position.VISIBLE) {
                    if (!click || ui.click(bounds.centerX(), bounds.centerY())) {
                        return target;
                    }
                } else if (SystemClock.elapsedRealtime() >= nextScrollAt) {
                    Move move = search.next(position, reachedBoundary);
                    if (move != Move.STOP) {
                        UiObject2 container = scrollContainerFor(ui, target, anchorText, distroPage);
                        reachedBoundary = scrollReportsBoundary(ui, viewport, container, move);
                    }
                    nextScrollAt = SystemClock.elapsedRealtime() + SCROLL_SETTLE_MS;
                }
            } catch (StaleObjectException stale) {
                // Re-query after Compose has replaced the node or scrollable ancestor.
            }
            SystemClock.sleep(POLL_INTERVAL_MS);
        }
        if (click) throw new IllegalStateException(notFound + "; visible=" + visibleTexts(ui, 80));
        return null;
    }

    static void swipeUp(UiDevice ui) {
        try {
            swipe(ui, safeViewport(ui, false).swipe(Move.FORWARD));
        } catch (RuntimeException ignored) {
            // The display can change during a probe; the caller can poll again.
        }
    }

    private static W0204ScrollGeometry safeViewport(UiDevice ui, boolean distroPage) {
        Resources resources = Resources.getSystem();
        int width = ui.getDisplayWidth();
        int height = ui.getDisplayHeight();
        int heightDp = ui.getDisplaySizeDp().y;
        float density = heightDp > 0 ? (float) height / heightDp : resources.getDisplayMetrics().density;
        int leftInset = 0;
        int rightInset = 0;
        int statusBar;
        int navigationBar;
        WindowManager windowManager = displayWindowManager;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && windowManager != null) {
            Insets system = windowManager.getMaximumWindowMetrics().getWindowInsets()
                    .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            leftInset = system.left;
            rightInset = system.right;
            statusBar = system.top;
            navigationBar = system.bottom;
        } else {
            statusBar = systemBarHeight(resources, "status_bar_height", 32, density);
            navigationBar = systemBarHeight(resources, "navigation_bar_height", 48, density);
        }
        // OeScaffold draws a 72 dp header on top of the scrollable content after the status bar.
        int top = statusBar + Math.round((APP_BAR_HEIGHT_DP + EDGE_MARGIN_DP) * density);
        int margin = Math.round(EDGE_MARGIN_DP * density);
        int bottomInset = navigationBar;
        if (distroPage) {
            // Cover the fixed and floating navigation layouts on the catalogue page.
            bottomInset = Math.round(DISTRO_NAV_BAR_HEIGHT_DP * density)
                    + Math.max(navigationBar + margin, Math.round(FLOATING_NAV_MIN_INSET_DP * density));
        }
        int bottom = height - bottomInset - margin;
        return new W0204ScrollGeometry(leftInset, top, width - rightInset, bottom);
    }

    private static int systemBarHeight(Resources resources, String name, int fallbackDp, float density) {
        int id = resources.getIdentifier(name, "dimen", "android");
        float heightDp = id == 0 ? fallbackDp
                : resources.getDimension(id) / resources.getDisplayMetrics().density;
        return Math.round(heightDp * density);
    }

    private static Position positionOf(W0204ScrollGeometry viewport, Rect bounds) {
        return bounds == null ? Position.MISSING
                : viewport.positionOf(bounds.left, bounds.top, bounds.right, bounds.bottom);
    }

    private static boolean scrollReportsBoundary(
            UiDevice ui, W0204ScrollGeometry viewport, UiObject2 container, Move move) {
        if (container == null) {
            return !swipe(ui, viewport.swipe(move));
        }
        Rect bounds = container.getVisibleBounds();
        W0204ScrollGeometry area = viewport.within(bounds.left, bounds.top, bounds.right, bounds.bottom);
        Swipe swipe = area.swipe(move);
        if (swipe == null) {
            return true;
        }
        container.setGestureMargins(
                area.left() - bounds.left,
                Math.min(swipe.startY(), swipe.endY()) - bounds.top,
                bounds.right - area.right(),
                bounds.bottom - Math.max(swipe.startY(), swipe.endY()));
        // Confine UiAutomator's scroll to the planned segment. It pauses before release
        // and reports the scroll boundary, which is useful on lazy lists.
        int speed = Math.max(1, Math.abs(swipe.startY() - swipe.endY()) * 2);
        Direction direction = move == Move.NUDGE_BACK ? Direction.UP : Direction.DOWN;
        return !container.scroll(direction, 1f, speed);
    }

    private static boolean swipe(UiDevice ui, Swipe swipe) {
        if (swipe == null) {
            return false;
        }
        Point end = new Point(swipe.x(), swipe.endY());
        // Hold at the end before release to avoid a fling in the coordinate fallback.
        return ui.swipe(new Point[] {new Point(swipe.x(), swipe.startY()), end, end}, SWIPE_STEPS);
    }

    /**
     * Walks up from a node whose text contains {@code anchorText} to find the
     * nearest scrollable ancestor container, avoiding unrelated background
     * scrollables matched by a global {@code By.scrollable(true)} query.
     */
    static UiObject2 scrollContainerOf(UiDevice ui, String anchorText) {
        for (int attempt = 0; attempt < STALE_ATTEMPTS; attempt++) {
            try {
                return scrollableAncestor(ui.findObject(By.textContains(anchorText)));
            } catch (StaleObjectException stale) {
                SystemClock.sleep(120L);
            }
        }
        return null;
    }

    private static UiObject2 scrollContainerFor(
            UiDevice ui, UiObject2 node, String anchorText, boolean distroPage) {
        UiObject2 container = anchorText == null ? null : scrollContainerOf(ui, anchorText);
        if (container == null) {
            container = scrollableAncestor(node);
        }
        if (container == null && distroPage) {
            container = scrollContainerOf(ui, UML_ROOTFS_CARD_TITLE);
        }
        return container;
    }

    private static UiObject2 scrollableAncestor(UiObject2 node) {
        UiObject2 current = node == null ? null : node.getParent();
        while (current != null && !current.isScrollable()) {
            current = current.getParent();
        }
        return current;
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
     * button labels on sibling cards are never clicked. Returns once the action
     * has a safe tap position, or fails with the visible texts for diagnosis.
     */
    static UiObject2 cardScope(UiDevice ui, String markerText, String actionText, long timeoutMs) {
        return findCardScope(ui, markerText, actionText, true, timeoutMs);
    }

    private static UiObject2 findCardScope(
            UiDevice ui, String markerText, String targetText, boolean exactTarget, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        long nextScrollAt = SystemClock.elapsedRealtime() + SCROLL_SETTLE_MS;
        boolean reachedBoundary = false;
        Search search = new Search(MAX_CARD_SCROLLS);
        BySelector markerSelector = By.textContains(markerText);
        boolean distroPage = isDistroTitle(markerText);
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                W0204ScrollGeometry viewport = safeViewport(ui, distroPage);
                UiObject2 marker = ui.findObject(markerSelector);
                Position position = Position.MISSING;
                if (marker != null) {
                    CardMatch match = smallestAncestorContaining(marker, targetText, exactTarget);
                    if (match != null) {
                        if (!exactTarget) {
                            return match.scope();
                        }
                        position = positionOf(viewport, match.target().getVisibleBounds());
                        if (position == Position.VISIBLE) {
                            return match.scope();
                        }
                    }
                    if (position == Position.MISSING) {
                        position = positionOf(viewport, marker.getVisibleBounds());
                    }
                }
                if (SystemClock.elapsedRealtime() >= nextScrollAt) {
                    Move move = search.next(position, reachedBoundary);
                    if (move == Move.STOP) {
                        break;
                    }
                    UiObject2 container = scrollContainerFor(ui, marker, null, distroPage);
                    reachedBoundary = scrollReportsBoundary(ui, viewport, container, move);
                    nextScrollAt = SystemClock.elapsedRealtime() + SCROLL_SETTLE_MS;
                }
            } catch (StaleObjectException stale) {
                // Re-query on the next poll.
            }
            SystemClock.sleep(POLL_INTERVAL_MS);
        }
        throw new IllegalStateException("card scope timeout: " + markerText + " / " + targetText
                + "; visible=" + visibleTexts(ui, 60));
    }

    private record CardMatch(UiObject2 scope, UiObject2 target) {
    }

    private static CardMatch smallestAncestorContaining(
            UiObject2 marker, String targetText, boolean exactTarget) {
        UiObject2 current = marker;
        // Crossing into the scrollable list could match an action on a sibling card.
        while (current != null && !current.isScrollable()) {
            UiObject2 match = exactTarget
                    ? findDescendantByText(current, targetText)
                    : findDescendantByTextContains(current, targetText);
            if (match != null) {
                return new CardMatch(current, match);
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
