// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.litesession;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** One owner across Activity recreation. Only the dedicated package owns the root. */
final class AlpineTerminal {
    static final String PACKAGE = "io.github.nyzeep.orchestella.qa.litealpine";
    static final String HOST = "io.github.nyzeep.orchestella.qa.litefiles";
    enum State { STARTING, READY, STOPPING, CLEAN, BLOCKED }
    private static final byte[] CLOSE = new byte[0];
    private final ArrayBlockingQueue<byte[]> commands = new ArrayBlockingQueue<>(32);
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final TerminalText history = new TerminalText();
    volatile State state = State.STARTING;
    private final Runnable expire = () -> {
        if (state == State.STARTING) stop("启动超时，正在停止…");
    };
    private final Runnable stalled = () -> {
        if (state == State.STOPPING) update(State.STOPPING, "尚未确认清退，暂时无法重启。");
    };
    private Runnable observer;
    private boolean scheduled;
    boolean wide; // UI thread only
    volatile boolean entered;
    volatile String status = "正在核验 Alpine 和已安装工具…";

    synchronized void attach(Runnable view) {
        observer = view;
        render();
    }

    synchronized void detach(Runnable view) {
        if (view == observer) observer = null;
    }

    private synchronized void render() {
        if (scheduled || observer == null) return;
        scheduled = true;
        ui.postDelayed(() -> {
            Runnable view;
            synchronized (this) {
                scheduled = false;
                view = observer;
            }
            if (view != null) view.run();
        }, 32);
    }

    private synchronized void update(State value, String message) {
        status = message;
        state = value;
        render();
    }

    synchronized String output() {
        return history.text.toString();
    }

    private synchronized void append(char[] data, int count) {
        history.append(data, count);
        if (state == State.STARTING && history.text.indexOf("Alpine 3.24.3 | PTY 96x32") >= 0 &&
                history.text.indexOf("qa# ") >= 0) {
            ui.removeCallbacks(expire);
            entered = true;
            update(State.READY, "可输入 · 仅限可信命令，PRoot 与测试应用共用身份");
        }
        render();
    }

    synchronized boolean send(String line) {
        if (state != State.READY) return false;
        byte[] data = line.getBytes(StandardCharsets.UTF_8);
        if (data.length == 0 || data.length > 4095 || !commands.offer(data)) return false;
        return true;
    }

    synchronized void stop(String message) {
        if (state != State.STARTING && state != State.READY) return;
        update(State.STOPPING, message);
        commands.clear();
        commands.offer(CLOSE);
        ui.postDelayed(stalled, 6000);
    }

    private void write(Process process) {
        try (OutputStream stream = process.getOutputStream()) {
            for (;;) {
                byte[] next = commands.take();
                if (next == CLOSE) break;
                stream.write(next);
                stream.flush();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            stop("输入通道已断开，正在停止…");
        }
    }

    private void read(Process process) {
        try (var reader = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)) {
            char[] chunk = new char[4096];
            int count;
            while ((count = reader.read(chunk)) >= 0) append(chunk, count);
        } catch (IOException e) {
            stop("显示通道已断开，正在停止…");
        }
    }

    void start(Context app) {
        new Thread(() -> {
            try {
                run(app);
            } catch (Exception e) {
                // A surviving marker disables every later launch, even in a new process.
                update(State.BLOCKED, "启动失败或未确认清退。请保留测试现场，暂时无法重启。");
            } finally {
                ui.removeCallbacks(expire);
                ui.removeCallbacks(stalled);
            }
        }, "alpine-qa").start();
    }

    private void run(Context app) throws Exception {
        File work = new File(app.getNoBackupFilesDir(), "terminal");
        File ready = new File(work, ".ready");
        File running = new File(work, ".running");
        boolean fresh = !work.exists();
        if (fresh ? !work.mkdir() : !ready.isFile()) throw new IOException();
        if (!running.createNewFile()) throw new IOException();
        if (fresh) RootSession.unpack(app.getAssets(), work, "alpine.bin");
        if (!RootSession.check(app, work, "alpine", fresh, new StringBuilder())) throw new IOException();
        if (fresh && !ready.createNewFile()) throw new IOException();

        File binary = new File(app.getApplicationInfo().nativeLibraryDir, "libalpinepty.so");
        if (!binary.canExecute() || binary.canWrite()) throw new IOException();
        ProcessBuilder builder = new ProcessBuilder(binary.getPath()).directory(work).redirectErrorStream(true);
        builder.environment().clear();
        int code = 0;
        if (state == State.STARTING) {
            File latch = new File(work, ".input-open");
            if (!latch.createNewFile()) throw new IOException();
            Process process = builder.start();
            Thread writer = new Thread(() -> write(process), "alpine-input");
            Thread reader = new Thread(() -> read(process), "alpine-output");
            reader.start();
            writer.start();
            ui.postDelayed(expire, 20000);
            // Neither an unread PTY nor a blocked writer can keep this owner
            // from withdrawing the latch and starting the shutdown deadline.
            try {
                while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                    if (state != State.STOPPING) continue;
                    if (!latch.delete() || !process.waitFor(6, TimeUnit.SECONDS)) throw new IOException();
                    break;
                }
            } finally {
                writer.interrupt();
            }
            writer.join(1000);
            reader.join(1000);
            if (writer.isAlive() || reader.isAlive() || (latch.exists() && !latch.delete())) throw new IOException();
            code = process.exitValue();
            if (code == 13) {
                update(State.BLOCKED, "跟踪进程异常退出。子进程已清退，已阻止自动重启。");
                return;
            }
        }
        // Native 0/10/11 all require ECHILD. Other exits and signal deaths leave the marker.
        if ((code != 0 && code != 10 && code != 11) || !running.delete()) throw new IOException();
        boolean clean = entered && code == 0;
        update(State.CLEAN, clean ? "已退出，子进程已清退。" : "会话已停止，子进程已清退。");
    }
}

/** Plain scrollback for the line-oriented QA console. BusyBox ash emits
 * cursor-position queries, erase commands and carriage returns even in dumb
 * mode. Keep escape processing state across arbitrary UTF-8 reader chunks. */
final class TerminalText {
    final StringBuilder text = new StringBuilder();
    private boolean carriage;
    private int escape;

    void append(char[] chunk, int count) {
        for (int i = 0; i < count; i++) {
            char c = chunk[i];
            if (escape == 3 || escape == 4) {
                if (c == 7 || (escape == 4 && c == '\\')) escape = 0;
                else escape = c == 27 ? 4 : 3;
            } else if (c == 27) {
                escape = 1;
            } else if (escape == 1) {
                escape = c == '[' ? 2 : c == ']' ? 3 : 0;
            } else if (escape == 2) {
                if (c >= '@' && c <= '~') escape = 0;
            } else if (c == '\r') {
                carriage = true;
            } else if (c == '\n') {
                carriage = false;
                text.append(c);
            } else if (c == '\t' || !Character.isISOControl(c)) {
                if (carriage) text.setLength(text.lastIndexOf("\n") + 1);
                carriage = false;
                text.append(c);
            }
        }
        if (text.length() > 32768) text.delete(0, text.length() - 24576);
    }
}
