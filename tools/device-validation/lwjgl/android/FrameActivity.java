// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.s2r02gfx;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

import java.io.File;

/** Standalone QA receiver. Only two private, unscaled compositor captures are accepted. */
public class FrameActivity extends Activity {
    private static final String TAG = "OEFrameQA";
    private final Rect client = new Rect(160, 90, 1120, 630);
    private final Paint paint = new Paint();
    private final Bitmap[] captures = new Bitmap[2];
    private int gen;
    private long until;
    private int frames;
    private View output;

    public static final class Peer extends FrameActivity {}

    private void event(String state) {
        Log.i(TAG, "task=" + getTaskId() + " gen=" + gen + " frames=" + frames + " " + state);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        paint.setFilterBitmap(false);
        for (int i = 0; i < 2; i++) {
            File file = new File(getFilesDir(), i == 0 ? "first.png" : "actual.png");
            Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath());
            if (bitmap == null || bitmap.getWidth() != 1280 || bitmap.getHeight() != 720) {
                event("missing_capture");
                finish();
                return;
            }
            bitmap.setDensity(Bitmap.DENSITY_NONE);
            captures[i] = bitmap;
        }
        output = new View(this) {
            @Override protected void onDraw(Canvas canvas) {
                canvas.drawColor(Color.BLACK);
                if (gen < 1 || gen > 2 || getWidth() < client.width() || getHeight() < client.height()) {
                    event("client_unavailable");
                    return;
                }
                int x = (getWidth() - client.width()) / 2;
                int y = (getHeight() - client.height()) / 2;
                canvas.drawBitmap(captures[gen - 1], client,
                        new Rect(x, y, x + client.width(), y + client.height()), paint);
                if (frames++ == 0) {
                    int[] pos = new int[2];
                    getLocationOnScreen(pos);
                    event("draw x=" + (x + pos[0]) + " y=" + (y + pos[1])
                            + " hw=" + canvas.isHardwareAccelerated() + " multi=" + isInMultiWindowMode());
                }
                if (SystemClock.uptimeMillis() < until) postInvalidateOnAnimation();
            }
        };
        setContentView(output);
        select(getIntent());
    }

    private void select(Intent intent) {
        gen = intent.getIntExtra("gen", 0);
        int orientation = intent.getIntExtra("orientation", -1);
        if (orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                || orientation == ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                || orientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) {
            setRequestedOrientation(orientation);
        }
        frames = 0;
        until = SystemClock.uptimeMillis() + 5000;
        output.invalidate();
        event("selected");
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        select(intent);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        event("focus=" + focused);
    }

    @Override protected void onResume() { super.onResume(); event("resume"); }
    @Override protected void onPause() { event("pause"); super.onPause(); }
    @Override protected void onStop() { event("stop"); super.onStop(); }
    @Override protected void onDestroy() { event("destroy"); super.onDestroy(); }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) event("pointer_down");
        return true;
    }

    @Override public boolean onKeyDown(int key, KeyEvent e) {
        if (key != KeyEvent.KEYCODE_W) return super.onKeyDown(key, e);
        event("w_down");
        return true;
    }
}
