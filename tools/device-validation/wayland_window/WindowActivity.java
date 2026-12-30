// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.s2r04window;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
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
import android.view.InputDevice;
import android.view.MotionEvent;
import android.os.SystemClock;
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
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** QA display. The document and all editing operations live in Linux. */
public final class WindowActivity extends Activity {
    private static final int W = WindowLink.WIDTH, H = WindowLink.HEIGHT;
    private static final String TAG = "NotesWindowQA";
    private final WindowLink.Commands commands = new WindowLink.Commands();
    private final Object state = new Object();
    private volatile int epoch;
    private volatile boolean active, closed, ready, direct;
    private final StringBuilder records = new StringBuilder(), timings = new StringBuilder();
    private volatile ServerSocket server;
    private volatile Socket peer;
    private Screen screen;
    private TextView status;
    private Thread worker;
    private Thread probe;
    private volatile boolean uncertainInput;
    private ByteBuffer displayP3;

    private final class Screen extends View {
        final Paint paint = new Paint();
        final Rect target = new Rect();
        final Bitmap[] visible = new Bitmap[WindowLink.TILES];
        Bitmap bitmap;
        boolean tiled;
        void clearFrame() {
            bitmap = null;
            tiled = false;
            Arrays.fill(visible, null);
            target.setEmpty();
            invalidate();
        }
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
            if (bitmap == null && !tiled) return;
            int x = (getWidth() - W) / 2, y = (getHeight() - H) / 2;
            target.set(x, y, x + W, y + H);
            if (!tiled) {
                c.drawBitmap(bitmap, null, target, paint);
                return;
            }
            int cols = W / WindowLink.TW;
            for (int i = 0; i < visible.length; i++) {
                c.drawBitmap(visible[i], x + (i % cols)*WindowLink.TW, y + (i / cols)*WindowLink.TH, paint);
            }
        }
        @Override public boolean onTouchEvent(MotionEvent event) {
            boolean mouse = event.isFromSource(InputDevice.SOURCE_MOUSE);
            if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                int x = (int)Math.floor(event.getX()) - target.left;
                int y = (int)Math.floor(event.getY()) - target.top;
                if (x >= 0 && y >= 0 && x < W && y < H) enqueue("point " + x + " " + y);
                if (!mouse) performClick();
            }
            return true;
        }
        @Override public boolean onGenericMotionEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_SCROLL) {
                float offset = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
                if (offset != 0) return enqueue(offset > 0 ? "wheel-up" : "wheel-down");
            }
            return super.onGenericMotionEvent(event);
        }
        @Override public boolean onCheckIsTextEditor() { return true; }
        @Override public InputConnection onCreateInputConnection(EditorInfo options) {
            options.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
            options.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING;
            final int owner = epoch;
            return new BaseInputConnection(this, true) {
                private String composing = "";
                private boolean valid() {
                    return owner == epoch && active && ready && !closed;
                }
                @Override public boolean setComposingText(CharSequence s, int position) {
                    if (!valid() || s == null || position != 1 || !safeText(s.toString())) return false;
                    composing = s.toString();
                    preview.setText(composing);
                    return true;
                }
                @Override public boolean finishComposingText() {
                    return composing.isEmpty() || commitText(composing, 1);
                }
                @Override public boolean commitText(CharSequence s, int position) {
                    if (!valid() || position != 1 || s == null || !safeText(s.toString())) return false;
                    if (s.length() > 0 && !enqueue("type " + s)) return false;
                    composing = "";
                    preview.setText("");
                    return true;
                }
                @Override public boolean deleteSurroundingText(int before, int after) {
                    if (!valid() || !composing.isEmpty()) return false;
                    return before == 1 && after == 0 ? enqueue("back")
                            : before == 0 && after == 1 && enqueue("delete");
                }
                @Override public boolean performContextMenuAction(int id) { return false; }
                @Override public void closeConnection() {
                    composing = "";
                    if (owner == epoch) preview.setText("");
                    super.closeConnection();
                }
            };
        }
    }

    private TextView preview;

    private static boolean safeText(String s) {
        if (s.length() > 1019 || s.getBytes(StandardCharsets.UTF_8).length > 1019) return false;
        for (int i = 0; i < s.length();) {
            int cp = s.codePointAt(i);
            int type = Character.getType(cp);
            if (cp != '\n' && (Character.isISOControl(cp) || type == Character.FORMAT
                    || type == Character.UNASSIGNED || type == Character.PRIVATE_USE
                    || type == Character.SURROGATE || (Character.isSpaceChar(cp) && cp != ' '))) return false;
            i += Character.charCount(cp);
        }
        return true;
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
        preview = new TextView(this);
        preview.setSingleLine();
        preview.setGravity(Gravity.CENTER);
        root.addView(preview);
        screen = new Screen(this);
        root.addView(screen, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout bar = new LinearLayout(this);
        String[] labels = {"保存", "重开", "缩放", "重连", "连帧", "切换模式", "退出"};
        String[] actions = {"save", "open", "zoom", "reconnect", "burst", "mode", "quit"};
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
        screen.postDelayed(() -> {
            if (!closed && active && !ready) status.setText("还没有 Linux 画面，请检查来宾是否已启动");
        }, 15000);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        String command = null;
        if (event.isCtrlPressed()) {
            if (key == KeyEvent.KEYCODE_S) command = "save";
            else if (key == KeyEvent.KEYCODE_O) command = "open";
            else if (key == KeyEvent.KEYCODE_C) command = "copy";
            else if (key == KeyEvent.KEYCODE_V) command = "paste";
            else return super.dispatchKeyEvent(event);
        } else if (key == KeyEvent.KEYCODE_F10) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && active && !closed)
                probeGraphics();
            return true;
        } else if (key == KeyEvent.KEYCODE_F7) command = "mode";
        else if (key == KeyEvent.KEYCODE_F8 || key == KeyEvent.KEYCODE_F9) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && active && ready)
                exercise(key == KeyEvent.KEYCODE_F8);
            return true;
        } else if (key >= KeyEvent.KEYCODE_F1 && key <= KeyEvent.KEYCODE_F6) {
            command = new String[]{"save", "open", "zoom", "reconnect", "burst", "quit"}[key - KeyEvent.KEYCODE_F1];
        } else if (key == KeyEvent.KEYCODE_DEL) command = "back";
        else if (key == KeyEvent.KEYCODE_FORWARD_DEL) command = "delete";
        else if (key == KeyEvent.KEYCODE_DPAD_UP) command = "up";
        else if (key == KeyEvent.KEYCODE_DPAD_DOWN) command = "down";
        else if (key == KeyEvent.KEYCODE_MOVE_HOME) command = "home";
        else if (key == KeyEvent.KEYCODE_MOVE_END) command = "end";
        else if (key == KeyEvent.KEYCODE_DPAD_LEFT) command = "left";
        else if (key == KeyEvent.KEYCODE_DPAD_RIGHT) command = "right";
        else if (key == KeyEvent.KEYCODE_ENTER) command = "type \n";
        else if (event.getUnicodeChar() >= 32 && Character.isValidCodePoint(event.getUnicodeChar()))
            command = "type " + new String(Character.toChars(event.getUnicodeChar()));
        if (command == null) return super.dispatchKeyEvent(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN && (event.getRepeatCount() == 0
                || (!event.isCtrlPressed() && (key < KeyEvent.KEYCODE_F1 || key > KeyEvent.KEYCODE_F12))))
            enqueue(command);
        return true;
    }

    private void probeGraphics() {
        if (probe != null && probe.isAlive()) return;
        probe = new Thread(() -> {
            try {
                WindowProbe checks = new WindowProbe(new File(getApplicationInfo().nativeLibraryDir));
                String kgsl = checks.run("kgsl");
                String vk = checks.run("vk");
                // Only successful host readbacks are reusable. Never log the device fingerprint.
                SharedPreferences cache = getSharedPreferences("host-graphics", MODE_PRIVATE);
                String fingerprint = android.os.Build.FINGERPRINT;
                long updated = getPackageManager().getPackageInfo(getPackageName(), 0).lastUpdateTime;
                boolean cached = WindowProbe.reusable(cache.getString("exact", ""), fingerprint, updated, vk);
                String ahb = cached ? WindowProbe.EXACT : checks.run("ahb");
                if (!cached && WindowProbe.EXACT.equals(ahb))
                    cache.edit().putString("exact", WindowProbe.cacheKey(fingerprint, updated, vk)).apply();
                Log.i(TAG, "graphics kgsl=" + kgsl + " vulkan=" + vk + " host=" + ahb + " cached=" + cached
                        + " provider=system external=not_packaged gl32=untested transport=shm_tcp no_guest_fd");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException e) {
                Log.i(TAG, "graphics unavailable transport=shm_tcp");
            }
        }, "WindowProbe");
        probe.start();
    }

    // Explicit synthetic QA controls. Exercise the same callbacks as the view.
    private void exercise(boolean ime) {
        long t = SystemClock.uptimeMillis();
        if (ime) {
            InputConnection editor = screen.onCreateInputConnection(new EditorInfo());
            boolean ok = editor.setComposingText("zhong", 1) && preview.getText().toString().equals("zhong")
                    && editor.setComposingText("zhongwen", 1) && editor.commitText("中文", 1)
                    && preview.length() == 0 && editor.finishComposingText();
            editor.closeConnection();
            if (ok) dispatchKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_S, 0,
                    KeyEvent.META_CTRL_ON));
            Log.i(TAG, "synthetic_composition=" + ok);
            return;
        }
        for (int code : new int[]{KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_V})
            dispatchKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0, KeyEvent.META_CTRL_ON));
        MotionEvent mouse = MotionEvent.obtain(t, t, MotionEvent.ACTION_UP, screen.target.left + 82,
                screen.target.top + 84, 0);
        mouse.setSource(InputDevice.SOURCE_MOUSE);
        try { screen.onTouchEvent(mouse); } finally { mouse.recycle(); }
        enqueue("end");
        enqueue("type \n1\n2\n3\n4\n5\n6\n7\n8\n9\n10\n11\n12");
        MotionEvent.PointerProperties prop = new MotionEvent.PointerProperties();
        prop.id = 0;
        prop.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords pointer = new MotionEvent.PointerCoords();
        for (int direction : new int[]{1, -1}) {
            pointer.setAxisValue(MotionEvent.AXIS_VSCROLL, direction);
            MotionEvent wheel = MotionEvent.obtain(t, t, MotionEvent.ACTION_SCROLL, 1,
                    new MotionEvent.PointerProperties[]{prop}, new MotionEvent.PointerCoords[]{pointer},
                    0, 0, 1, 1, -1, 0, InputDevice.SOURCE_MOUSE, 0);
            try { screen.onGenericMotionEvent(wheel); } finally { wheel.recycle(); }
        }
    }

    private boolean enqueue(String command) {
        if (command.startsWith("type ") && !safeText(command.substring(5))) return false;
        boolean ok;
        synchronized (state) {
            if (!active || !ready || closed || command.getBytes(StandardCharsets.UTF_8).length > 1024)
                return false;
            ok = commands.offer(command);
        }
        if (!ok) status.setText("正在处理之前的操作，请稍候重试");
        return ok;
    }

    private void reconnect(int ticket, boolean changeMode) throws InterruptedException, IOException {
        CountDownLatch resetDone = new CountDownLatch(1);
        runOnUiThread(() -> {
            if (ticket == epoch && active && !closed) {
                if (changeMode) direct = !direct;
                reset(true);
            }
            resetDone.countDown();
        });
        if (!resetDone.await(4, TimeUnit.SECONDS)) throw new IOException("reconnect timeout");
    }

    private void reset(boolean focused) {
        synchronized (state) {
            active = focused;
            ready = false;
            epoch++;
            uncertainInput |= commands.cancel();
            try { if (peer != null) peer.close(); } catch (IOException ignored) {}
            state.notifyAll();
        }
        screen.clearFrame();
        preview.setText("");
        if (focused) getSystemService(InputMethodManager.class).restartInput(screen);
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
        try (ServerSocketChannel incoming = ServerSocketChannel.open()) {
            ServerSocket listener = incoming.socket();
            listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 1);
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
                int ticket = epoch;
                try (SocketChannel channel = incoming.accept(); Selector idle = Selector.open()) {
                    Socket client = channel.socket();
                    synchronized (state) {
                        if (!active || closed) continue;
                        peer = client;
                        ticket = epoch;
                        commands.begin();
                    }
                    WindowLink link = new WindowLink(client, key, floor);
                    Uploads uploads = new Uploads(direct);
                    String command = uploads.tiled ? "focus direct" : "focus";
                    int burst = 0;
                    while (active && epoch == ticket && !closed) {
                        long sent = System.nanoTime();
                        WindowLink.Frame frame = link.request(command);
                        if (frame == null) {
                            writeReceipt("submitted.txt", records);
                            writeReceipt("timings.txt", timings);
                            Log.i(TAG, "exit_ack");
                            runOnUiThread(this::finishAndRemoveTask);
                            return;
                        }
                        floor = frame.gen;
                        present(ticket, link.id, command, sent, frame, burst == 0, uploads);
                        synchronized (state) {
                            if (ticket != epoch || !active || closed) break;
                            if (burst == 0 && !command.startsWith("focus")) commands.confirmed();
                            ready = true;
                        }
                        if (burst == 0) command = commands.await(channel, idle);
                        if ("cancel".equals(command)) break;
                        if (WindowLink.Commands.reconnect(command)) {
                            reconnect(ticket, "mode".equals(command));
                            break;
                        }
                        if ("burst".equals(command)) burst = 48;
                        if (burst > 0) {
                            command = "type " + (char)('a' + ((48 - burst) % 26));
                            burst--;
                        }
                    }
                } catch (IOException e) {
                    Log.i(TAG, "link_closed");
                    final int failed;
                    synchronized (state) {
                        if (ticket != epoch || closed) continue;
                        ready = false;
                        uncertainInput |= commands.cancel();
                        failed = ++epoch;
                    }
                    runOnUiThread(() -> {
                        if (failed == epoch && active && !closed) {
                            preview.setText("");
                            getSystemService(InputMethodManager.class).restartInput(screen);
                            if (!ready) {
                                screen.clearFrame();
                                status.setText("连接中断，等待 Linux 窗口重新连接");
                            }
                        }
                    });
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

    private void writeReceipt(String name, StringBuilder data) throws IOException {
        try (FileOutputStream stream = openFileOutput(name, MODE_PRIVATE)) {
            stream.write(data.toString().getBytes(StandardCharsets.US_ASCII));
        }
    }

    private Bitmap bitmap(int w, int h) {
        ColorSpace.Named space = displayP3 != null ? ColorSpace.Named.DISPLAY_P3 : ColorSpace.Named.SRGB;
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888, false, ColorSpace.get(space));
    }

    private void convert(byte[] rgb, int start, byte[] rgba) {
        int pixels = rgba.length / 4;
        for (int i = 0, j = start; i < pixels*4; i += 4, j += 3) {
            if (displayP3 != null) {
                int offset = 3 * (((rgb[j] & 255) << 16) | ((rgb[j+1] & 255) << 8) | (rgb[j+2] & 255));
                rgba[i] = displayP3.get(offset);
                rgba[i+1] = displayP3.get(offset+1);
                rgba[i+2] = displayP3.get(offset+2);
            } else {
                rgba[i] = rgb[j];
                rgba[i+1] = rgb[j+1];
                rgba[i+2] = rgb[j+2];
            }
            rgba[i+3] = (byte)255;
        }
    }

    // A connection owns exactly one pool. Dropping references on disconnect is
    // safe even if Android still references the last frame on its render thread.
    private final class Uploads {
        final boolean tiled;
        final int width, height;
        final Bitmap[][] slots;
        final int[] next;
        final ByteBuffer upload;
        int allocated;

        Uploads(boolean tiled) {
            this.tiled = tiled;
            width = tiled ? WindowLink.TW : W;
            height = tiled ? WindowLink.TH : H;
            slots = new Bitmap[tiled ? WindowLink.TILES : 1][2];
            next = new int[slots.length];
            upload = ByteBuffer.allocate(width * height * 4);
        }

        Bitmap prepare(int id, byte[] pixels, int start) {
            int slot = next[id];
            next[id] ^= 1;
            if (slots[id][slot] == null) {
                slots[id][slot] = bitmap(width, height);
                allocated++;
            }
            convert(pixels, start, upload.array());
            upload.rewind();
            slots[id][slot].copyPixelsFromBuffer(upload);
            return slots[id][slot];
        }
    }

    private void present(int ticket, String session, String command, long sent, WindowLink.Frame f,
                         boolean notify, Uploads uploads) throws IOException, InterruptedException {
        // The next request can reuse the receive buffer only after this fence.
        final Bitmap[] updates = new Bitmap[f.direct ? f.rows : 1];
        for (int k = 0; k < updates.length; k++) {
            int off = k * WindowLink.TILE_BYTES;
            updates[k] = f.direct ? uploads.prepare(f.payload[off] & 255, f.payload, off + 1)
                    : uploads.prepare(0, f.rgb, 0);
        }
        long uploaded = System.nanoTime();
        CountDownLatch fence = new CountDownLatch(1);
        long[] stamp = new long[1];
        int[] pos = new int[3];
        runOnUiThread(() -> {
            if (ticket != epoch || !active || closed || !screen.isHardwareAccelerated()
                    || screen.getWidth() < W || screen.getHeight() < H) {
                fence.countDown();
                return;
            }
            screen.tiled = f.direct;
            if (f.direct) {
                for (int k = 0; k < f.rows; k++) screen.visible[f.payload[k * WindowLink.TILE_BYTES] & 255] = updates[k];
            } else screen.bitmap = updates[0];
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
        long persisted = 0;
        if (!f.direct) {
            long start = System.nanoTime();
            try (FileOutputStream file = openFileOutput("frame-" + f.gen + ".z", MODE_PRIVATE)) {
                file.write(f.payload);
            }
            persisted = System.nanoTime() - start;
        }
        String[] fds = new File("/proc/self/fd").list();
        String record = f.receipt(session, command, sent, "-")
                + " " + stamp[0] + " " + pos[0] + " " + pos[1] + " "
                + pos[2] + " " + (fds == null ? -1 : fds.length) + " " + Debug.getPss() + " " + ticket;
        records.append(record).append("\n");
        timings.append(f.gen).append(" ").append(f.decoded).append(" ").append(uploaded)
                .append(" ").append(persisted).append("\n");
        if (notify) {
            Log.i(TAG, "submitted " + record);
            Runtime vm = Runtime.getRuntime();
            Log.i(TAG, "memory gen=" + f.gen + " slots=" + uploads.allocated + " upload=" + uploads.upload.capacity()
                    + " java=" + (vm.totalMemory() - vm.freeMemory()) + " native=" + Debug.getNativeHeapAllocatedSize());
        }
        runOnUiThread(() -> {
            if (ticket == epoch && active) {
                if ("open".equals(command)) uncertainInput = false;
                status.setText("Linux 笔记   ·   " + (f.direct ? "低开销" : "审计") + "   ·   " + f.gen
                        + (uncertainInput ? "   ·   连接中断前有操作未确认，请核对" : ""));
            }
        });
    }

    @Override protected void onDestroy() {
        closed = true;
        reset(false);
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        if (worker != null) worker.interrupt();
        if (probe != null) probe.interrupt();
        super.onDestroy();
    }
}
