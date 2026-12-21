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
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.BySelector;
import androidx.test.uiautomator.Direction;
import androidx.test.uiautomator.StaleObjectException;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;
import io.github.nyzeep.orchestella.W0204ScrollGeometry.Move;
import io.github.nyzeep.orchestella.W0204ScrollGeometry.Position;
import io.github.nyzeep.orchestella.W0204ScrollGeometry.Search;
import io.github.nyzeep.orchestella.W0204ScrollGeometry.Swipe;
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
 * UI Automator driver for the production Flutter workspace and native terminal.
 * Flutter exports labels as content descriptions, editable values as text, and
 * Semantics.identifier as the raw Android view id (not an R.id or ValueKey).
 * All action lookups stay in the instrumented package. No state is injected.
 */
final class W0204UiDriver {

    private static final long POLL_INTERVAL_MS = 250L;
    private static final long SCROLL_SETTLE_MS = 750L;
    private static final int MAX_TEXT_SCROLLS = 16;
    private static final int SWIPE_STEPS = 60;
    private static final int APP_BAR_HEIGHT_DP = 72;
    private static final int DISTRO_NAV_BAR_HEIGHT_DP = 62;
    private static final int FLOATING_NAV_MIN_INSET_DP = 21;
    private static final int EDGE_MARGIN_DP = 8;
    private static final Pattern TEXT_ATTR = Pattern.compile("(?:text|content-desc)=\"([^\"]*)\"");
    private static String appPackage;
    private static volatile WindowManager displayWindowManager;

    private W0204UiDriver() {
    }

    static UiDevice deviceFor(Instrumentation instrumentation) {
        appPackage = instrumentation.getTargetContext().getPackageName();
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

    /** The launcher requests notification access after its first frame. */
    static void openCatalogue(UiDevice ui, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        BySelector allow = By.res(Pattern.compile(
                "com\\.(android|google\\.android)\\.permissioncontroller:id/permission_allow_button"));
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                UiObject2 permission = ui.findObject(allow);
                if (permission != null) {
                    permission.click();
                } else {
                    UiObject2 tab = ui.findObject(button("发行版").pkg(appPackage));
                    if (tab != null) {
                        tab.click();
                        if (await(ui, By.desc("发行版目录"), 2_000L) != null) return;
                    }
                }
            } catch (StaleObjectException stale) {
                // The system dialog or the workspace appeared mid-query.
            }
            SystemClock.sleep(POLL_INTERVAL_MS);
        }
        throw new IllegalStateException("Flutter distro catalog did not open");
    }

    static BySelector button(String label) {
        return By.desc(label).enabled(true).clickable(true);
    }

    static UiObject2 requireNode(UiDevice ui, BySelector selector, long timeoutMs) {
        UiObject2 target = await(ui, selector, timeoutMs);
        if (target == null) throw new IllegalStateException("missing UI node: " + selector);
        return target;
    }

    static void click(UiDevice ui, String label, long timeoutMs) {
        requireNode(ui, button(label), timeoutMs).click();
    }

    static UiObject2 await(UiDevice ui, BySelector selector, long timeoutMs) {
        selector = By.copy(selector).pkg(appPackage);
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

    /** Never resolve a repeated button label against a different card or the dock. */
    static void clickInPanel(UiDevice ui, String panel, String label, long timeoutMs) {
        scrollToTarget(ui, button(label).hasAncestor(By.res(panel)), timeoutMs,
                panel.startsWith("distro_card_"), true);
    }

    static UiObject2 scrollTo(UiDevice ui, BySelector selector, long timeoutMs) {
        return scrollToTarget(ui, selector, timeoutMs, false, false);
    }

    static void scrollAndClick(UiDevice ui, String label, long timeoutMs) {
        scrollToTarget(ui, button(label), timeoutMs, false, true);
    }

    private static UiObject2 scrollToTarget(
            UiDevice ui, BySelector selector, long timeoutMs, boolean distroPage, boolean click) {
        selector = By.copy(selector).pkg(appPackage);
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
                        UiObject2 container = scrollableAncestor(target);
                        reachedBoundary = scrollReportsBoundary(ui, viewport, container, move);
                    }
                    nextScrollAt = SystemClock.elapsedRealtime() + SCROLL_SETTLE_MS;
                }
            } catch (StaleObjectException stale) {
                // The lazy list or current page has changed. Resolve the target again.
            }
            SystemClock.sleep(POLL_INTERVAL_MS);
        }
        throw new IllegalStateException("UI node missing after scroll: " + selector);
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

    private static UiObject2 scrollableAncestor(UiObject2 node) {
        UiObject2 current = node == null ? null : node.getParent();
        while (current != null && !current.isScrollable()) {
            current = current.getParent();
        }
        return current;
    }

    /** Read a single rendered card again on every poll. Never retain a stale Flutter node. */
    static List<String> panelLabels(UiDevice ui, String identifier) {
        UiObject2 panel = ui.findObject(By.res(identifier).pkg(appPackage));
        List<String> labels = new ArrayList<>();
        if (panel != null) {
            for (UiObject2 child : panel.findObjects(By.desc(Pattern.compile("(?s).+")))) {
                String label = child.getContentDescription();
                if (label != null) labels.add(label);
            }
        }
        return labels;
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
