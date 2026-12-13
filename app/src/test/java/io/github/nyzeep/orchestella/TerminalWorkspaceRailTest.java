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
    @Test public void gatedSingleRowNavigatesDisplayOnlyAndClassicRemainsAvailable() {
        Context context = ApplicationProvider.getApplicationContext();
        MobileAuxiliaryKeyBar rail = new MobileAuxiliaryKeyBar(context);
        rail.setWorkspaceRailEnabled(true);
        assertTrue(rail.getChildAt(0) instanceof HorizontalScrollView);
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
