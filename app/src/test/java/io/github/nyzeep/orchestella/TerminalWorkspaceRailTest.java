package io.github.nyzeep.orchestella;

import static org.junit.Assert.*;
import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.annotation.Config;
import java.io.ByteArrayOutputStream;

@RunWith(AndroidJUnit4.class) @Config(sdk = 35)
public class TerminalWorkspaceRailTest {
    private static Button key(View view, String text) {
        if (view instanceof Button b && text.contentEquals(b.getText())) return b;
        if (view instanceof ViewGroup group) for (int i=0; i<group.getChildCount(); i++) {
            Button b=key(group.getChildAt(i),text); if(b!=null) return b;
        }
        return null;
    }
    @Test public void newSessionIsAVisibleFailClosedActionAndNeverSendsShellKeys() {
        Context context = ApplicationProvider.getApplicationContext();
        MobileAuxiliaryKeyBar rail = new MobileAuxiliaryKeyBar(context);
        rail.setWorkspaceRailEnabled(true);
        boolean[] connected = {false};
        int[] calls = {0};
        rail.setNewSessionAction(() -> calls[0]++, () -> connected[0]);
        rail.setInputSink(bytes -> fail("opening a PTY must not type into the existing shell"));
        key(rail, "更多").performClick();
        Button create = key(rail, context.getString(R.string.terminal_session_short));
        assertFalse(create.isEnabled());
        create.performClick();
        assertEquals(0, calls[0]);
        connected[0] = true;
        rail.refreshNewSessionAction();
        assertEquals("新建终端会话", create.getContentDescription());
        assertTrue(create.isEnabled());
        create.performClick();
        assertEquals(1, calls[0]);
    }

    @Test public void groupedNavigationChangesOnlyTheDisplayAndClassicRemainsAvailable() {
        Context context = ApplicationProvider.getApplicationContext();
        MobileAuxiliaryKeyBar rail = new MobileAuxiliaryKeyBar(context);
        rail.setWorkspaceRailEnabled(true);
        assertFalse(rail.isExpanded());
        key(rail,"更多").performClick();
        key(rail,"导航").performClick();
        final int[] actions = {0,0};
        ByteArrayOutputStream pty = new ByteArrayOutputStream();
        ModernTerminalView terminal = new ModernTerminalView(context) {
            @Override public boolean scrollToPreviousCommand() { actions[0]++; return true; }
            @Override public boolean scrollToNextCommand() { actions[1]++; return false; }
        };
        rail.setInputSink(bytes -> pty.write(bytes, 0, bytes.length));
        rail.setTerminalView(terminal);
        assertTrue(key(rail,context.getString(R.string.terminal_rail_previous)).performClick());
        assertTrue(key(rail,context.getString(R.string.terminal_rail_next)).performClick());
        assertArrayEquals(new int[]{1,1},actions);
        assertEquals(0,pty.size());
        rail.setTerminalView(null);
        key(rail,context.getString(R.string.terminal_rail_previous)).performClick();
        key(rail,"PASTE").performClick();
        assertEquals(0,pty.size());
        rail.setWorkspaceRailEnabled(false);
        assertNull(key(rail,context.getString(R.string.terminal_rail_previous)));
        assertNotNull(key(rail,"ESC"));
    }

    @Test public void disclosureAlwaysReachableAndExpandingNeverReplacesTheEditor() {
        Context ctx = ApplicationProvider.getApplicationContext();
        var bar = new MobileAuxiliaryKeyBar(ctx);
        var view = new ModernTerminalView(ctx);
        var sticky = new StickyModifierStateMachine();
        var bytes = new ByteArrayOutputStream();
        view.setInputSink(bytes::writeBytes);
        view.setStickyStateMachine(sticky);
        bar.setTerminalView(view);
        bar.setStateMachine(sticky);
        bar.setWorkspaceRailEnabled(true);
        var connection = view.getCurrentInputConnection();
        int target = ctx.getResources().getDimensionPixelSize(R.dimen.oe_btn_h_secondary);
        for (int direction : new int[]{View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL}) {
            bar.setLayoutDirection(direction);
            int width = 3 * target;
            Runnable layout = () -> {
                bar.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(5 * target, View.MeasureSpec.AT_MOST));
                bar.layout(0, 0, width, bar.getMeasuredHeight());
            };
            layout.run();
            assertEquals(target, bar.getHeight());
            var more = key(bar, "更多");
            assertTrue(more.getLeft() >= 0 && more.getRight() <= width && more.getWidth() >= target);
            assertFalse(more.getParent() instanceof HorizontalScrollView);
            assertFalse(more.isFocusable());
            key(bar,"CTRL").performClick();
            more.performClick();
            layout.run();
            assertTrue(bar.isExpanded());
            assertEquals(2 * target, bar.getHeight());
            assertSame(more,key(bar,"收起"));
            assertTrue(sticky.isCtrlActive());
            assertSame(connection, view.getCurrentInputConnection());
            key(bar,"符号").performClick();
            key(bar,"‹ 符号").performClick();
            key(bar,"功能").performClick();
            assertSame(connection, view.getCurrentInputConnection());
            assertTrue(sticky.isCtrlActive());
            key(bar,"F12").performClick();
            assertFalse(sticky.isCtrlActive());
            assertEquals("\u001b[24;5~", bytes.toString(java.nio.charset.StandardCharsets.UTF_8));
            bytes.reset();
            bar.setExpansionAvailable(false);
            layout.run();
            assertFalse(bar.isExpanded());
            assertEquals(target, bar.getHeight());
            more.performClick();
            assertFalse(bar.isExpanded());
            bar.setExpansionAvailable(true);
            more.performClick();
            key(bar,"收起").performClick();
            assertFalse(bar.isExpanded());
        }
    }

    @Test public void openDrawerTracksMeasuredViewportAcrossImeAndRotation() {
        Context ctx = ApplicationProvider.getApplicationContext();
        TerminalActivity.WorkspaceDrawer drawer = new TerminalActivity.WorkspaceDrawer(ctx);
        View panel = new View(ctx);
        drawer.addView(new View(ctx), new androidx.drawerlayout.widget.DrawerLayout.LayoutParams(-1, -1));
        drawer.addView(panel, new androidx.drawerlayout.widget.DrawerLayout.LayoutParams(
                900, -1, android.view.Gravity.END));
        drawer.openDrawer(panel, false);
        for (int[] size : new int[][]{{2166, 386}, {1080, 1439}, {1080, 2310}, {320, 360}, {2166, 1080}}) {
            drawer.measure(View.MeasureSpec.makeMeasureSpec(size[0], View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(size[1], View.MeasureSpec.EXACTLY));
            drawer.layout(0, 0, size[0], size[1]);
            assertTrue(drawer.isDrawerOpen(panel));
            assertEquals(size[0], panel.getRight());
            assertEquals(0, panel.getTop());
            assertEquals(size[1], panel.getBottom());
            assertEquals(Math.min(Math.round(300 * ctx.getResources().getDisplayMetrics().density),
                    (int) (size[0] * 0.82f)), panel.getWidth());
        }
    }

    @Test public void newlyRevealedWorkspaceOwnsTheEntirePointerStreamDuringClose() {
        Context ctx = ApplicationProvider.getApplicationContext();
        TerminalActivity.WorkspaceDrawer drawer = new TerminalActivity.WorkspaceDrawer(ctx);
        View content = new View(ctx), panel = new View(ctx);
        int[] delivered = {0};
        content.setOnTouchListener((v,e) -> { delivered[0]++; return true; });
        drawer.addView(content, new androidx.drawerlayout.widget.DrawerLayout.LayoutParams(-1,-1));
        drawer.addView(panel, new androidx.drawerlayout.widget.DrawerLayout.LayoutParams(200,-1,android.view.Gravity.RIGHT));
        drawer.measure(View.MeasureSpec.makeMeasureSpec(360,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(500,View.MeasureSpec.EXACTLY));
        drawer.layout(0,0,360,500);
        for (int reveal : new int[]{30,50,70,30,70}) {
            panel.layout(360-2*reveal,0,560-2*reveal,500);
            drawer.closing=true;
            int before=delivered[0];
            for (int action : new int[]{0,2,1}) {
                // On MOVE and UP the pointer crosses onto the still visible drawer.
                android.view.MotionEvent e=android.view.MotionEvent.obtain(1,2+action,action,action==0?30:355,60,0);
                try { assertTrue(drawer.dispatchTouchEvent(e)); } finally { e.recycle(); }
            }
            assertEquals(before+3,delivered[0]);
        }
    }

    @Test public void imePinAndSmallWindowDoNotUnconditionallyExposeRail() {
        assertFalse(TerminalActivity.showWorkspaceRail(true, false, false, false, true));
        assertTrue(TerminalActivity.showWorkspaceRail(true, true, false, false, true));
        assertTrue(TerminalActivity.showWorkspaceRail(true, false, true, false, true));
        assertFalse(TerminalActivity.showWorkspaceRail(true, true, true, true, true));
        assertFalse(TerminalActivity.showWorkspaceRail(false, true, true, false, true));
        assertTrue(TerminalActivity.showWorkspaceRail(true, false, false, false, false));
    }
}
