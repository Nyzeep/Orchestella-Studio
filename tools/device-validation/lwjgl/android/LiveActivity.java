// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.s2r02gfx;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Receives two live compositor PNGs through a temporary local adb forward.
 * An acknowledgement proves an HWUI submission. Visibility needs a screenshot. */
public final class LiveActivity extends Activity {
    private static final String TAG = "OEFrameQA";
    private final Paint paint = new Paint();
    private final Rect client = new Rect(160, 90, 1120, 630);
    private final Rect target = new Rect();
    private volatile LocalServerSocket server;
    private volatile LocalSocket peer;
    private View output;
    private Bitmap frame;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        String name = getIntent().getStringExtra("socket");
        if (Build.VERSION.SDK_INT < 29 || name == null || !name.matches("oeqa[0-9a-f]{16}")) {
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        paint.setFilterBitmap(false);
        output = new View(this) {
            @Override protected void onDraw(Canvas canvas) {
                canvas.drawColor(Color.BLACK);
                if (frame == null) return;
                int x = (getWidth() - client.width()) / 2;
                int y = (getHeight() - client.height()) / 2;
                target.set(x, y, x + client.width(), y + client.height());
                canvas.drawBitmap(frame, client, target, paint);
            }
        };
        setContentView(output);
        new Thread(() -> receive(name), "FrameReceiver").start();
    }

    private void receive(String name) {
        try {
            server = new LocalServerSocket(name);
            Log.i(TAG, "receiver_ready");
            try (LocalSocket socket = server.accept()) {
                peer = socket;
                if (socket.getPeerCredentials().getUid() != 2000) throw new IOException("unexpected peer");
                socket.setSoTimeout(120000);
                DataInputStream input = new DataInputStream(socket.getInputStream());
                DataOutputStream reply = new DataOutputStream(socket.getOutputStream());
                for (int gen = 1; gen <= 2; gen++) {
                    if (input.readInt() != gen) throw new IOException("out of order");
                    int size = input.readInt();
                    if (size <= 0 || size > 4 * 1024 * 1024) throw new IOException("invalid length");
                    byte[] encoded = new byte[size];
                    input.readFully(encoded);
                    long arrival = SystemClock.elapsedRealtimeNanos();
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(encoded, 0, size, opts);
                    if (opts.outWidth != 1280 || opts.outHeight != 720 || !"image/png".equals(opts.outMimeType))
                        throw new IOException("invalid capture");
                    Bitmap decoded = BitmapFactory.decodeByteArray(encoded, 0, size);
                    if (decoded == null) throw new IOException("decode failed");
                    CountDownLatch committed = new CountDownLatch(1);
                    long[] stamp = new long[1];
                    int[] pos = new int[2];
                    runOnUiThread(() -> {
                        if (!output.isHardwareAccelerated() || !hasWindowFocus() || isDestroyed()
                                || output.getWidth() < client.width() || output.getHeight() < client.height()) return;
                        frame = decoded;
                        output.getLocationOnScreen(pos);
                        pos[0] += (output.getWidth() - client.width()) / 2;
                        pos[1] += (output.getHeight() - client.height()) / 2;
                        output.getViewTreeObserver().registerFrameCommitCallback(() -> {
                            stamp[0] = SystemClock.elapsedRealtimeNanos();
                            committed.countDown();
                        });
                        output.invalidate();
                    });
                    if (!committed.await(5, TimeUnit.SECONDS)) throw new IOException("no commit");
                    reply.writeInt(gen);
                    reply.writeInt(pos[0]);
                    reply.writeInt(pos[1]);
                    reply.writeLong(arrival);
                    reply.writeLong(stamp[0]);
                    reply.flush();
                    Log.i(TAG, "committed gen=" + gen);
                }
            }
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, "receiver_incomplete");
        } finally {
            closeSockets();
        }
    }

    private void closeSockets() {
        try { if (peer != null) peer.close(); } catch (IOException ignored) {}
        try { if (server != null) server.close(); } catch (IOException ignored) {}
    }

    @Override protected void onDestroy() {
        closeSockets();
        super.onDestroy();
    }
}
