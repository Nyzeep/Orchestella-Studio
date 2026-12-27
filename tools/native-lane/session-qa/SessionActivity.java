// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.litesession;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.view.WindowInsets;
import android.widget.ScrollView;
import android.system.Os;
import android.system.OsConstants;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/** No terminal input, launch extras, host paths, network or inherited environment. */
public final class SessionActivity extends Activity {
    private static final SessionTask task = new SessionTask();
    private Button button;
    private TextView report;
    private final Runnable render = () -> {
        button.setEnabled(!task.running);
        report.setText(task.message);
    };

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
        button = new Button(this);
        button.setText(roots ? "检查轻量会话与双根安装" : "检查轻量会话");
        report = new TextView(this);
        report.setTextSize(16);
        layout.addView(button);
        layout.addView(report);
        scroll.addView(layout);
        setContentView(scroll);
        Context app = getApplicationContext();
        button.setOnClickListener(view -> task.start(
                command -> new Thread(command, "session-qa").start(), app.getMainExecutor(), () -> {
                    String control = probe(app);
                    return roots && control.endsWith("proot=ok reaped=ok\nexit=0")
                            ? control + "\n" + RootSession.run(app) : control;
                }));
    }

    @Override protected void onStart() {
        super.onStart();
        task.attach(render);
    }

    @Override protected void onStop() {
        task.detach(render);
        super.onStop();
    }

    private static String probe(Context context) {
        var app = context.getApplicationInfo();
        if (app.targetSdkVersion != 36 || !(context.getPackageName().equals("io.github.nyzeep.orchestella.qa.litesession")
            || context.getPackageName().equals(RootSession.PACKAGE)))
            return "identity=blocked";
        var binary = new File(app.nativeLibraryDir, "libsession.so");
        if (!binary.canExecute() || binary.canWrite()) return "installation=blocked";
        var running = new File(context.getNoBackupFilesDir(), ".probe-running");
        try {
            if (!running.createNewFile()) return "previous supervision incomplete";
            var result = ProbeResult.run(new ProcessBuilder(binary.getPath()).directory(context.getNoBackupFilesDir()),
                    context.getCacheDir(), 18, 2048);
            if (result.code == 0 && result.text.endsWith("proot=ok reaped=ok\n") && !running.delete())
                return "receipt=blocked";
            return "target=36 page=" + Os.sysconf(OsConstants._SC_PAGESIZE) + "\n"
                    + result.text + "exit=" + result.code;
        } catch (Exception e) {
            return "supervisor=blocked " + e.getClass().getSimpleName();
        }
    }
}

/** Process-local receipt. Only the main thread changes state or notifies started activities. */
final class SessionTask {
    private final Set<Runnable> views = Collections.newSetFromMap(new WeakHashMap<>());
    boolean running;
    String message = "独立测试，只运行随包子进程。没有用户数据或目录授权。";

    void attach(Runnable view) {
        views.add(view);
        view.run();
    }

    void detach(Runnable view) {
        views.remove(view);
    }

    void start(Executor worker, Executor main, Supplier<String> probe) {
        if (running) return;
        running = true;
        message = "检查中…";
        views.forEach(Runnable::run);
        try {
            worker.execute(() -> {
                String result = "supervisor=blocked";
                try {
                    result = probe.get();
                } catch (RuntimeException failure) {
                    result += " " + failure.getClass().getSimpleName();
                } finally {
                    String receipt = result;
                    main.execute(() -> finish(receipt));
                }
            });
        } catch (RuntimeException failure) {
            finish("supervisor=blocked " + failure.getClass().getSimpleName());
        }
    }

    private void finish(String receipt) {
        message = receipt;
        running = false;
        views.forEach(Runnable::run);
    }
}
