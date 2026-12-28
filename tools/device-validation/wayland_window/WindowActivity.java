// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.s2r03window;

import android.app.Activity;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Debug;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.SecureRandom;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** QA display. The document and all editing operations live in Linux. */
public final class WindowActivity extends Activity {
    private static final int W = WindowLink.WIDTH, H = WindowLink.HEIGHT;
    private static final String TAG = "NotesWindowQA";
    private final ArrayBlockingQueue<String> commands = new ArrayBlockingQueue<>(64);
    private final Object state = new Object();
    private volatile int epoch;
    private volatile boolean active, closed, ready;
    private volatile ServerSocket server;
    private volatile Socket peer;
    private Screen screen;
    private TextView status;
    private Thread worker;
    private final Bitmap[] slots = new Bitmap[2];
    private final byte[] rgba = new byte[W * H * 4];
    private final ByteBuffer upload = ByteBuffer.wrap(rgba);
    private ByteBuffer displayP3;
    private int slot;

    private final class Screen extends View {
        final Paint paint = new Paint();
        final Rect target = new Rect();
        Bitmap bitmap;
        Screen(Context context) {
            super(context);
            setFocusableInTouchMode(true);
            setContentDescription("Linux 笔记编辑区，点按打开键盘");
            paint.setFilterBitmap(false);
            setOnClickListener(v -> {
                requestFocus();
                getSystemService(InputMethodManager.class).showSoftInput(this, InputMethodManager.SHOW_IMPLICIT);
            });
        }
        @Override protected void onDraw(Canvas c) {
            c.drawColor(Color.rgb(14, 17, 23));
            if (bitmap == null) return;
            int x = (getWidth() - W) / 2, y = (getHeight() - H) / 2;
            target.set(x, y, x + W, y + H);
            c.drawBitmap(bitmap, null, target, paint);
        }
        @Override public boolean onCheckIsTextEditor() { return true; }
        @Override public InputConnection onCreateInputConnection(EditorInfo options) {
            options.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
            options.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING;
            return new BaseInputConnection(this, false) {
                @Override public boolean commitText(CharSequence s, int position) {
                    return s.length() > 0 && enqueue("type " + s);
                }
                @Override public boolean deleteSurroundingText(int before, int after) {
                    return before == 1 && after == 0 && enqueue("back");
                }
            };
        }
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        File table = new File(getFilesDir(), "display-p3.rgb");
        if (table.isFile() && table.length() == 3L * (1 << 24) && getDisplay().isWideColorGamut()) {
            try (FileInputStream file = new FileInputStream(table)) {
                displayP3 = file.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, table.length());
                getWindow().setColorMode(ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT);
            } catch (IOException e) {
                Log.i(TAG, "using_srgb");
            }
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(14, 17, 23));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets pad = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            v.setPadding(pad.left, pad.top, pad.right, pad.bottom);
            return insets;
        });
        status = new TextView(this);
        status.setGravity(Gravity.CENTER);
        status.setText("等待 Linux 窗口");
        root.addView(status);
        screen = new Screen(this);
        root.addView(screen, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout bar = new LinearLayout(this);
        String[] labels = {"保存", "重开", "缩放", "重连", "连帧", "退出"};
        String[] actions = {"save", "open", "zoom", "reconnect", "burst", "quit"};
        for (int i = 0; i < labels.length; i++) {
            Button button = new Button(this);
            button.setText(labels[i]);
            button.setMinWidth(0);
            button.setMinimumWidth(0);
            String action = actions[i];
            button.setOnClickListener(v -> enqueue(action));
            bar.addView(button);
        }
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.addView(bar);
        root.addView(scroll);
        setContentView(root);
        screen.requestFocus();
        worker = new Thread(this::listen, "NotesWindow");
        worker.start();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        String command = null;
        if (key >= KeyEvent.KEYCODE_F1 && key <= KeyEvent.KEYCODE_F6) {
            command = new String[]{"save", "open", "zoom", "reconnect", "burst", "quit"}[key - KeyEvent.KEYCODE_F1];
        } else if (key == KeyEvent.KEYCODE_DEL) command = "back";
        else if (key == KeyEvent.KEYCODE_DPAD_LEFT) command = "left";
        else if (key == KeyEvent.KEYCODE_DPAD_RIGHT) command = "right";
        else if (key == KeyEvent.KEYCODE_ENTER) command = "type \n";
        else if (event.getUnicodeChar() >= 32 && Character.isValidCodePoint(event.getUnicodeChar()))
            command = "type " + new String(Character.toChars(event.getUnicodeChar()));
        if (command == null) return super.dispatchKeyEvent(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN) enqueue(command);
        return true;
    }

    private boolean enqueue(String command) {
        if (!active || !ready || closed || command.getBytes(StandardCharsets.UTF_8).length > 1024) return false;
        if ("reconnect".equals(command)) {
            reset(true);
            return true;
        }
        boolean ok = commands.offer(command);
        if (!ok) status.setText("输入过快，请稍候重试");
        return ok;
    }

    private void reset(boolean focused) {
        synchronized (state) {
            active = focused;
            ready = false;
            epoch++;
            commands.clear();
            commands.offer("cancel");
            try { if (peer != null) peer.close(); } catch (IOException ignored) {}
            state.notifyAll();
        }
        screen.bitmap = null;
        screen.invalidate();
        status.setText(focused ? "连接 Linux 窗口…" : "已暂停输入");
        Log.i(TAG, "focus=" + focused + " epoch=" + epoch);
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (screen != null && active != focus && !closed) reset(focus);
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (active && ready) screen.post(() -> enqueue("refresh"));
    }

    private void listen() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        File endpoint = new File(getFilesDir(), "endpoint");
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server = listener;
            File pending = new File(getFilesDir(), "pending");
            try (FileOutputStream stream = new FileOutputStream(pending)) {
                stream.write((listener.getLocalPort() + "\n").getBytes(StandardCharsets.US_ASCII));
                stream.write(key);
            }
            if (!pending.renameTo(endpoint)) throw new IOException("endpoint");
            Log.i(TAG, "waiting");
            int floor = 0;
            while (!closed) {
                synchronized (state) {
                    while (!closed && !active) state.wait();
                }
                if (closed) return;
                try (Socket client = listener.accept()) {
                    int ticket;
                    synchronized (state) {
                        if (!active || closed) continue;
                        peer = client;
                        ticket = epoch;
                        commands.clear();
                    }
                    WindowLink link = new WindowLink(client, key, floor);
                    String command = "focus";
                    int burst = 0;
                    while (active && epoch == ticket && !closed) {
                        long sent = System.nanoTime();
                        WindowLink.Frame frame = link.request(command);
                        if (frame == null) {
                            Log.i(TAG, "exit_ack");
                            runOnUiThread(this::finishAndRemoveTask);
                            return;
                        }
                        floor = frame.gen;
                        present(ticket, link.id, command, sent, frame);
                        if (ticket != epoch || !active) break;
                        ready = true;
                        if (burst == 0) command = commands.take();
                        if ("cancel".equals(command)) break;
                        if ("burst".equals(command)) burst = 48;
                        if (burst > 0) {
                            command = "type " + (char)('a' + ((48 - burst) % 26));
                            burst--;
                        }
                    }
                } catch (IOException e) {
                    Log.i(TAG, "link_closed");
                } finally {
                    ready = false;
                    peer = null;
                }
            }
        } catch (IOException | InterruptedException e) {
            if (!closed) Log.e(TAG, "receiver_failed");
        } finally {
            if (endpoint.exists() && !endpoint.delete()) Log.e(TAG, "endpoint_cleanup_failed");
        }
    }

    private void present(int ticket, String session, String command, long sent, WindowLink.Frame f)
            throws IOException, InterruptedException {
        // Only the display copy changes encoding. Preserve the verified sRGB delta base.
        boolean p3 = displayP3 != null;
        if (slots[slot] == null) {
            ColorSpace.Named space = p3 ? ColorSpace.Named.DISPLAY_P3 : ColorSpace.Named.SRGB;
            slots[slot] = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888, false, ColorSpace.get(space));
            Log.i(TAG, "slot=" + slot + " space=" + space);
        }
        Bitmap bitmap = slots[slot];
        slot ^= 1;
        for (int i = 0, j = 0; i < rgba.length; i += 4, j += 3) {
            if (p3) {
                int offset = 3 * (((f.rgb[j] & 255) << 16) | ((f.rgb[j+1] & 255) << 8) | (f.rgb[j+2] & 255));
                rgba[i] = displayP3.get(offset);
                rgba[i+1] = displayP3.get(offset+1);
                rgba[i+2] = displayP3.get(offset+2);
            } else {
                rgba[i] = f.rgb[j];
                rgba[i+1] = f.rgb[j+1];
                rgba[i+2] = f.rgb[j+2];
            }
            rgba[i+3] = (byte)255;
        }
        CountDownLatch fence = new CountDownLatch(1);
        long[] stamp = new long[1];
        int[] pos = new int[3];
        runOnUiThread(() -> {
            if (ticket != epoch || !active || !screen.isHardwareAccelerated()
                    || screen.getWidth() < W || screen.getHeight() < H) {
                fence.countDown();
                return;
            }
            // Serialize pixel writes with onDraw. The previous submission used the other slot.
            upload.rewind();
            bitmap.copyPixelsFromBuffer(upload);
            screen.bitmap = bitmap;
            screen.getLocationOnScreen(pos);
            pos[0] += (screen.getWidth() - W) / 2;
            pos[1] += (screen.getHeight() - H) / 2;
            pos[2] = screen.getDisplay().getRotation() * 90;
            screen.getViewTreeObserver().registerFrameCommitCallback(() -> {
                stamp[0] = System.nanoTime();
                fence.countDown();
            });
            screen.invalidate();
        });
        if (!fence.await(4, TimeUnit.SECONDS) || ticket != epoch || stamp[0] == 0 || !active)
            throw new IOException("commit not observed");
        try (FileOutputStream file = openFileOutput("frame-" + f.gen + ".z", MODE_PRIVATE)) {
            file.write(f.compressed);
        }
        String[] fds = new File("/proc/self/fd").list();
        String record = session + " " + f.seq + " " + f.gen + " " + command.split(" ")[0] + " "
                + f.top + " " + f.rows + " " + f.hash + " " + WindowLink.hex(WindowLink.digest(f.compressed))
                + " " + sent + " " + f.received + " " + stamp[0] + " " + pos[0] + " " + pos[1] + " "
                + pos[2] + " " + (fds == null ? -1 : fds.length) + " " + Debug.getPss() + " " + ticket + "\n";
        try (FileOutputStream trace = openFileOutput("submitted.txt", MODE_APPEND)) {
            trace.write(record.getBytes(StandardCharsets.US_ASCII));
        }
        Log.i(TAG, "submitted gen=" + f.gen + " angle=" + pos[2]);
        runOnUiThread(() -> {
            if (ticket == epoch && active) status.setText("Linux 笔记   ·   " + f.gen);
        });
    }

    @Override protected void onDestroy() {
        closed = true;
        reset(false);
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        if (worker != null) worker.interrupt();
        super.onDestroy();
    }
}
