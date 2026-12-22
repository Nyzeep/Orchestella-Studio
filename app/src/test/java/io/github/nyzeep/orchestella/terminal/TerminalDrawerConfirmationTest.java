package io.github.nyzeep.orchestella.terminal;

import static org.junit.Assert.*;
import android.app.Activity;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import io.github.nyzeep.orchestella.ExecutionSession;
import io.github.nyzeep.orchestella.ExecutionSessionRegistry;
import io.github.nyzeep.orchestella.ModernTerminalView;
import io.github.nyzeep.orchestella.R;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.annotation.Config;

@RunWith(AndroidJUnit4.class) @Config(sdk = 35)
public class TerminalDrawerConfirmationTest {
    @Test public void headlessGuestOnlyNavigatesToItsOwnDiagnostics() throws Exception {
        var controller = Robolectric.buildActivity(Activity.class).create().start();
        var context = new ContextThemeWrapper(controller.get(), R.style.Theme_Orchestella);
        String id = "wayland-diagnostics";
        try (var input = new PipedInputStream(); var writer = new PipedOutputStream(input)) {
            var session = new ExecutionSession() {
                public int waitFor() { return 0; }
                public OutputStream terminalInput() { return OutputStream.nullOutputStream(); }
                public InputStream terminalOutput() { return input; }
                public OutputStream controlInput() { return OutputStream.nullOutputStream(); }
                public InputStream controlOutput() { return InputStream.nullInputStream(); }
                public void close() {}
            };
            ExecutionSessionRegistry.register(id, session);
            var inspected = new ArrayList<ExecutionSession>();
            var panel = new TerminalDrawerPanel(context, id, new TerminalDrawerPanel.DrawerCallback() {
                public void onSessionSelected(TerminalSessionInstance s) {}
                public void onNewSessionRequested() {}
                public void onSessionRenamed(TerminalSessionInstance s, String n) {}
                public void onSessionClosed(TerminalSessionInstance s) {}
                public void onCloseDrawerRequested() {}
                public void onDesktopModeRequested() { fail("No display channel"); }
                public void onDesktopSetupRequested(ExecutionSession expected) { inspected.add(expected); }
            });
            panel.setInstanceRunningProvider(() -> true);
            var button = find(panel, context.getString(R.string.terminal_drawer_wayland_setup_desc),
                    View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
            assertTrue(button.isEnabled());
            button.performClick();
            assertEquals(java.util.List.of(session), inspected);
            panel.setInstanceId("other-guest");
            assertFalse(button.isEnabled());
            button.performClick();
            assertEquals(1, inspected.size());
        } finally {
            ExecutionSessionRegistry.unregister(id);
            controller.stop().destroy();
        }
    }

    @Test @Config(qualifiers="w360dp-h320dp-mdpi")
    public void fileAndCreateActionsUseEqualTargetsAndReflowWithLargeText() {
        var controller = Robolectric.buildActivity(Activity.class).create().start();
        Activity a = controller.get();
        try {
            for (float scale : new float[]{1f, 2f}) {
                var cfg = new android.content.res.Configuration(a.getResources().getConfiguration());
                cfg.fontScale = scale;
                var ctx = new ContextThemeWrapper(a.createConfigurationContext(cfg), R.style.Theme_Orchestella);
                var panel = new TerminalDrawerPanel(ctx, "drawer-layout", null);
                var files = new Button(ctx);
                files.setText(R.string.terminal_files);
                io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle.action(files);
                panel.setFilesAction(files);
                panel.setNewTerminalAvailable(true, false);
                panel.wrapControlsForShortWindows();
                panel.setWorkspaceChrome(true);
                relayout(panel);
                View create = find(panel, ctx.getString(R.string.terminal_drawer_new), View.FIND_VIEWS_WITH_TEXT);
                assertSame(files.getParent(), create.getParent());
                assertTrue(create.getHeight() >= 48);
                assertEquals(files.getWidth(), create.getWidth());
                if (scale == 1f) {
                    assertEquals(files.getTop(), create.getTop());
                    assertEquals(files.getBottom(), create.getBottom());
                }
                panel.setNewTerminalAvailable(false, true);
                relayout(panel);
                assertFalse(create.isEnabled());
                assertTrue(create.getRight() <= ((View) create.getParent()).getWidth());
                if (scale == 2f) assertTrue(create.getTop() >= files.getBottom());
            }
        } finally { controller.stop().destroy(); }
    }

    @Test @Config(qualifiers="w360dp-h320dp-mdpi")
    public void lastRowClickRevealsCancelAndConfirmAtDoubleFontWithoutChangingImeTarget() {
        var controller = Robolectric.buildActivity(Activity.class).create().start();
        Activity a = controller.get();
        var cfg = new android.content.res.Configuration(a.getResources().getConfiguration());
        cfg.fontScale = 2f;
        var ctx = new ContextThemeWrapper(a.createConfigurationContext(cfg),R.style.Theme_Orchestella);
        var manager = MultiTerminalSessionManager.getInstance();
        String id = "w05-short-window";
        for (int i=1; i<=9; i++) manager.createSession(id, "视图 " + i);
        var last = manager.createSession(id,"合成末行工作视图");
        int[] closes = {0};
        try {
            var panel = new TerminalDrawerPanel(ctx,id,new TerminalDrawerPanel.DrawerCallback() {
                public void onSessionSelected(TerminalSessionInstance s) {}
                public void onNewSessionRequested() {}
                public void onSessionRenamed(TerminalSessionInstance s,String n) {}
                public void onSessionClosed(TerminalSessionInstance s) { assertSame(last,s); closes[0]++; }
                public void onCloseDrawerRequested() {}
                public void onDesktopModeRequested() {}
            });
            panel.wrapControlsForShortWindows();
            panel.setWorkspaceChrome(true);
            var scroller = (android.widget.ScrollView)panel.getChildAt(0);
            LinearLayout root = new LinearLayout(ctx);
            root.setOrientation(LinearLayout.VERTICAL);
            ModernTerminalView terminal = new ModernTerminalView(ctx);
            terminal.setInputSink(bytes -> {}); terminal.setTerminalInputEnabled(true);
            root.addView(terminal,new LinearLayout.LayoutParams(-1,48));
            root.addView(panel,new LinearLayout.LayoutParams(-1,224));
            a.setContentView(root);
            controller.resume().visible();
            relayout(root);
            terminal.requestTerminalFocus();
            assertSame(terminal,root.findFocus());
            for (int choice : new int[]{R.string.terminal_workspace_cancel,R.string.terminal_workspace_confirm}) {
                String label=ctx.getString(R.string.terminal_drawer_close_title)+" "+last.getTitle();
                View close=null;
                int end=Math.max(0,scroller.getChildAt(0).getHeight()-scroller.getHeight());
                for(int y=end;y>=0 && close==null;y-=24) {
                    scroller.scrollTo(0,y);
                    relayout(root);
                    ArrayList<View> found=new ArrayList<>();
                    panel.findViewsWithText(found,label,View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
                    for(View candidate : found) {
                        var seen=new android.graphics.Rect();
                        if(candidate.getGlobalVisibleRect(seen) && seen.height()>=48) { close=candidate; break; }
                    }
                }
                assertNotNull("last row must be reachable by scrolling the real list; range="+end,close);
                android.graphics.Rect bounds = new android.graphics.Rect(0,0,close.getWidth(),close.getHeight());
                close.requestRectangleOnScreen(bounds,true);
                assertTrue("last row must require scrolling",scroller.getScrollY()>0);
                tapVisible(root,close);
                relayout(root);
                String prompt=ctx.getString(R.string.terminal_workspace_close,last.getTitle());
                View message=find(panel,prompt,View.FIND_VIEWS_WITH_TEXT);
                assertTrue("confirmation message visible",message.getGlobalVisibleRect(new android.graphics.Rect()));
                for (int action : new int[]{R.string.terminal_workspace_cancel,R.string.terminal_workspace_confirm}) {
                    View button=find(panel,ctx.getString(action),View.FIND_VIEWS_WITH_TEXT);
                    var rect=new android.graphics.Rect();
                    assertTrue(button.getGlobalVisibleRect(rect));
                    assertTrue("entire 48dp action target must be visible: "+rect,rect.height()>=48 && rect.width()>=48);
                }
                assertFalse("offline/unknown views must not claim shell liveness",prompt.contains("继续运行"));
                assertSame(terminal,root.findFocus());
                tapVisible(root,find(panel,ctx.getString(choice),View.FIND_VIEWS_WITH_TEXT));
                relayout(root);
                assertEquals(choice==R.string.terminal_workspace_confirm?1:0,closes[0]);
            }
        } finally { manager.closeAllSessions(id); controller.pause().stop().destroy(); }
    }

    private static void relayout(View view) {
        view.measure(View.MeasureSpec.makeMeasureSpec(320,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(320,View.MeasureSpec.EXACTLY));
        view.layout(0,0,320,320);
        view.getViewTreeObserver().dispatchOnPreDraw();
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
    }

    private static View find(View panel,String value,int flags) {
        ArrayList<View> hits=new ArrayList<>();
        panel.findViewsWithText(hits,value,flags);
        assertEquals(value,1,hits.size());
        return hits.get(0);
    }

    private static void tapVisible(View root,View target) {
        var r=new android.graphics.Rect();
        assertTrue("target visible",target.getGlobalVisibleRect(r));
        int[] origin=new int[2];root.getLocationInWindow(origin);
        long now=android.os.SystemClock.uptimeMillis();
        for(int action : new int[]{android.view.MotionEvent.ACTION_DOWN,android.view.MotionEvent.ACTION_UP}) {
            var e=android.view.MotionEvent.obtain(now,now+action,action,r.exactCenterX()-origin[0],r.exactCenterY()-origin[1],0);
            try { assertTrue(root.dispatchTouchEvent(e)); } finally { e.recycle(); }
        }
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(150));
    }

    @Test public void inlineCloseKeepsTerminalFocusAndCannotCloseAfterRebind() {
        var controller = Robolectric.buildActivity(Activity.class).create().start();
        Activity a = controller.get();
        var ctx = new ContextThemeWrapper(a, R.style.Theme_Orchestella);
        var manager = MultiTerminalSessionManager.getInstance();
        var tab = manager.createSession("w05-synthetic-confirm", "test");
        int[] closed = {0};
        try {
            var panel = new TerminalDrawerPanel(ctx, tab.getInstanceId(), new TerminalDrawerPanel.DrawerCallback() {
                public void onSessionSelected(TerminalSessionInstance s) {}
                public void onNewSessionRequested() {}
                public void onSessionRenamed(TerminalSessionInstance s, String name) {}
                public void onSessionClosed(TerminalSessionInstance s) { closed[0]++; }
                public void onCloseDrawerRequested() {}
                public void onDesktopModeRequested() {}
            });
            var root = new LinearLayout(ctx); root.setOrientation(LinearLayout.VERTICAL);
            var term = new ModernTerminalView(ctx);
            var bytes = new ByteArrayOutputStream();
            term.setInputSink(b -> bytes.write(b,0,b.length)); term.setTerminalInputEnabled(true);
            root.addView(term,new LinearLayout.LayoutParams(-1,200));
            root.addView(panel); a.setContentView(root); panel.setWorkspaceChrome(true);
            controller.resume().visible();
            root.measure(View.MeasureSpec.makeMeasureSpec(600,View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(800,View.MeasureSpec.EXACTLY));
            root.layout(0,0,600,800);
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            term.requestTerminalFocus();
            View focus = root.findFocus(); assertSame(term,focus);
            panel.requestViewClose(tab);
            assertSame(focus, root.findFocus());
            assertTrue(term.sendTerminalText("x"));
            assertArrayEquals(new byte[]{'x'}, bytes.toByteArray());
            assertEquals(0, closed[0]);
            ArrayList<View> result = new ArrayList<>();
            panel.findViewsWithText(result,ctx.getString(R.string.terminal_workspace_confirm),View.FIND_VIEWS_WITH_TEXT);
            Button confirm = (Button) result.get(0);
            panel.cancelPendingClose(); confirm.performClick(); assertEquals(0,closed[0]);
            panel.requestViewClose(tab); panel.setInstanceId("w05-synthetic-other");
            confirm.performClick(); assertEquals(0,closed[0]);
            panel.setInstanceId(tab.getInstanceId()); panel.requestViewClose(tab);
            confirm.performClick(); confirm.performClick(); assertEquals(1,closed[0]);
        } finally {
            manager.closeSession(tab.getInstanceId(),tab.getSessionId()); controller.pause().stop().destroy();
        }
    }
}
