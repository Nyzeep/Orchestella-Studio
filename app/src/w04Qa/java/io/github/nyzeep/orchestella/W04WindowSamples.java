package io.github.nyzeep.orchestella;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.PixelCopy;
import android.view.Surface;
import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** In-memory motion check for the unmodified rotating cube, sampled only on fresh AHB frames. */
final class W04WindowSamples {
    private static final int SIDE = 48;
    private final Surface surface;
    private final Rect crop;
    private final Handler callbacks = new Handler(Looper.getMainLooper());

    W04WindowSamples(WaylandSurfaceView view, ViewportAspectCalculator.ViewportMapping mapping) {
        surface = view.getHolder().getSurface();
        crop = new Rect(mapping.destX(), mapping.destY(),
                mapping.destX() + mapping.destWidth(), mapping.destY() + mapping.destHeight());
    }

    int observe(HostCompositorBridge bridge, long previousFrame) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 23_000L;
        int[] previous = null;
        int changes = 0;
        while (changes < 2 && SystemClock.elapsedRealtime() < deadline) {
            HostCompositorBridge.Stats stats = bridge.getStats();
            if (stats.activeLayers() == 1 && stats.compositeFrames() > previousFrame) {
                int[] next = sample();
                if (previous != null && changed(previous, next)) changes++;
                previous = next;
                previousFrame = stats.compositeFrames();
            }
            SystemClock.sleep(90);
        }
        return changes;
    }

    private int[] sample() throws Exception {
        Bitmap pixels = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888);
        ArrayBlockingQueue<Integer> completed = new ArrayBlockingQueue<>(1);
        PixelCopy.request(surface, new Rect(crop), pixels, completed::offer, callbacks);
        Integer result = completed.poll(2, TimeUnit.SECONDS);
        if (result == null) throw new IOException("window_pixel_timeout");
        try {
            if (result != PixelCopy.SUCCESS) throw new IOException("window_pixel_copy");
            int[] values = new int[SIDE * SIDE];
            pixels.getPixels(values, 0, SIDE, 0, 0, SIDE, SIDE);
            return values;
        } finally {
            pixels.recycle();
        }
    }

    private static boolean changed(int[] a, int[] b) {
        int changed = 0;
        for (int i = 0; i < a.length; i++) {
            // Exclude subtle dithering and a few moving cursor pixels.
            if (((a[i] ^ b[i]) & 0xe0e0e0) != 0 && ++changed >= 16) return true;
        }
        return false;
    }
}
