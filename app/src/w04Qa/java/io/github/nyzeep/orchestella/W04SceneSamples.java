package io.github.nyzeep.orchestella;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.PixelCopy;
import android.view.Surface;
import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Pixel oracle for the four scripted Vulkan scenes and the final empty scene. */
final class W04SceneSamples {
    private final Surface surface;
    private final Rect content;
    private final Handler callbacks = new Handler(Looper.getMainLooper());
    private final int[] base;

    W04SceneSamples(WaylandSurfaceView view, ViewportAspectCalculator.ViewportMapping m)
            throws Exception {
        surface = view.getHolder().getSurface();
        content = new Rect(m.destX(), m.destY(), m.destX() + m.destWidth(), m.destY() + m.destHeight());
        base = sample();
    }

    int observe(HostCompositorBridge bridge) throws Exception {
        int[][] scenes = {
                {Color.RED, Color.BLUE, Color.BLUE},
                {Color.RED, Color.rgb(128, 0, 128), blendBlue(base[2])},
                {Color.RED, Color.RED, Color.BLUE},
                {Color.BLUE, Color.BLUE, base[2]},
                base
        };
        long deadline = SystemClock.elapsedRealtime() + 18_000L;
        int step = 0;
        while (step < scenes.length && SystemClock.elapsedRealtime() < deadline) {
            if (bridge.getStats().activeLayers() == (step == 4 ? 0 : 2)) {
                int[] pixels = sample();
                int[] expected = scenes[step];
                if (near(pixels[0], expected[0]) && near(pixels[1], expected[1])
                        && near(pixels[2], expected[2])) {
                    step++;
                }
            }
            SystemClock.sleep(80L);
        }
        return step;
    }

    private int[] sample() throws Exception {
        Bitmap pixels = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888);
        ArrayBlockingQueue<Integer> completed = new ArrayBlockingQueue<>(1);
        PixelCopy.request(surface, new Rect(content), pixels, completed::offer, callbacks);
        Integer result = completed.poll(2, TimeUnit.SECONDS);
        if (result == null || result != PixelCopy.SUCCESS) throw new IOException("scene_pixel_copy");
        try {
            // Stay inside each rectangle and away from the pointer at the output centre.
            return new int[] {pixels.getPixel(16, 13), pixels.getPixel(32, 13), pixels.getPixel(48, 13)};
        } finally {
            pixels.recycle();
        }
    }

    private static int blendBlue(int base) {
        return Color.rgb(Color.red(base) / 2, Color.green(base) / 2, (Color.blue(base) + 255) / 2);
    }

    private static boolean near(int sample, int expected) {
        return Math.abs(Color.red(sample) - Color.red(expected)) <= 10
                && Math.abs(Color.green(sample) - Color.green(expected)) <= 10
                && Math.abs(Color.blue(sample) - Color.blue(expected)) <= 10;
    }
}
