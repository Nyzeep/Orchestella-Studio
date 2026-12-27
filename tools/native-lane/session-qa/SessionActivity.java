// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.litesession;

import android.app.Activity;
import android.os.Bundle;
import android.view.WindowInsets;
import android.widget.ScrollView;
import android.system.Os;
import android.system.OsConstants;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** No terminal input, launch extras, host paths, network or inherited environment. */
public final class SessionActivity extends Activity {
    private static final AtomicBoolean running = new AtomicBoolean();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        var layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int gap = (int) (16 * getResources().getDisplayMetrics().density);
        var scroll = new ScrollView(this);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(bars.left + gap, bars.top + gap, bars.right + gap, bars.bottom + gap);
            return insets;
        });
        boolean roots = getPackageName().equals(RootSession.PACKAGE);
        var button = new Button(this);
        button.setText(roots ? "检查轻量会话与双根安装" : "检查轻量会话");
        var report = new TextView(this);
        report.setTextSize(16);
        report.setText("独立测试，只运行随包子进程。没有用户数据或目录授权。");
        layout.addView(button);
        layout.addView(report);
        scroll.addView(layout);
        setContentView(scroll);
        button.setOnClickListener(view -> {
            if (!running.compareAndSet(false, true)) return;
            button.setEnabled(false);
            report.setText("检查中…");
            new Thread(() -> {
                String control = probe();
                String result = roots && control.endsWith("proot=ok reaped=ok\nexit=0")
                    ? control + "\n" + RootSession.run(this) : control;
                running.set(false);
                runOnUiThread(() -> {
                    if (!isDestroyed()) {
                        report.setText(result);
                        button.setEnabled(true);
                    }
                });
            }, "session-qa").start();
        });
    }

    private String probe() {
        var app = getApplicationInfo();
        if (app.targetSdkVersion != 36 || !(getPackageName().equals("io.github.nyzeep.orchestella.qa.litesession")
            || getPackageName().equals(RootSession.PACKAGE)))
            return "identity=blocked";
        var binary = new File(app.nativeLibraryDir, "libsession.so");
        if (!binary.canExecute() || binary.canWrite()) return "installation=blocked";
        var builder = new ProcessBuilder(binary.getPath()).directory(getNoBackupFilesDir());
        builder.environment().clear();
        builder.redirectErrorStream(true);
        Process child = null;
        try {
            child = builder.start();
            child.getOutputStream().close();
            if (!child.waitFor(18, TimeUnit.SECONDS)) {
                child.destroyForcibly();
                return child.waitFor(2, TimeUnit.SECONDS) ? "supervisor=timeout" : "supervisor=timeout reaped=blocked";
            }
            try (var stream = child.getInputStream()) {
                byte[] bytes = new byte[2048];
                int n = 0;
                while (n < bytes.length) {
                    int count = stream.read(bytes, n, bytes.length - n);
                    if (count < 0) break;
                    n += count;
                }
                if (n == bytes.length) return "report=oversized";
                return "target=36 page=" + Os.sysconf(OsConstants._SC_PAGESIZE) + "\n"
                    + new String(bytes, 0, n, StandardCharsets.US_ASCII) + "exit=" + child.exitValue();
            }
        } catch (Exception e) {
            return "supervisor=blocked " + e.getClass().getSimpleName();
        } finally {
            if (child != null) {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    try {
                        child.waitFor(2, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                try { child.getInputStream().close(); } catch (IOException ignored) { }
                try { child.getErrorStream().close(); } catch (IOException ignored) { }
            }
        }
    }
}
