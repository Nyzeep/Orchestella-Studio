// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.litesession;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/** No launcher icon, input extras, URI grants, or public command endpoint. */
public final class AlpineActivity extends Activity {
    private static AlpineTerminal owner;
    private AlpineTerminal session;
    private TextView status, output;
    private EditText line;
    private ScrollView scroll;
    private Button send, interrupt, size, leave;
    private final Runnable render = this::refresh;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (!AlpineTerminal.PACKAGE.equals(getPackageName()) || getApplicationInfo().targetSdkVersion != 36 ||
                !AlpineTerminal.HOST.equals(getCallingPackage()) ||
                getPackageManager().checkSignatures(getPackageName(), AlpineTerminal.HOST)
                    != PackageManager.SIGNATURE_MATCH || (getIntent().getFlags() & 3) != 0) {
            finish();
            return;
        }
        if (owner == null) {
            owner = new AlpineTerminal();
            owner.start(getApplicationContext());
        }
        session = owner;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int gap = (int)(12 * getResources().getDisplayMetrics().density);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars() |
                    WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(bars.left + gap, bars.top + gap, bars.right + gap, bars.bottom + gap);
            return insets;
        });
        status = new TextView(this);
        status.setTextSize(15);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(status);
        scroll = new ScrollView(this);
        output = new TextView(this);
        output.setTypeface(Typeface.MONOSPACE);
        output.setTextSize(14);
        output.setTextIsSelectable(true);
        scroll.addView(output);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        var controls = new HorizontalScrollView(this);
        var row = new LinearLayout(this);
        leave = button(row, "退出", v -> close());
        interrupt = button(row, "Ctrl+C", v -> enqueue("\003"));
        size = button(row, "切至 120×40", v -> {
            boolean wide = !session.wide;
            if (enqueue(wide ? "\036" : "\035")) {
                session.wide = wide;
                refresh();
            }
        });
        button(row, "许可", v -> showNotice());
        controls.addView(row);
        root.addView(controls);
        var entry = new LinearLayout(this);
        line = new EditText(this);
        line.setSingleLine();
        line.setHint("输入可信命令");
        line.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        line.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI |
                EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        line.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        line.setFilters(new InputFilter[]{new InputFilter.LengthFilter(4094)});
        line.setOnEditorActionListener((view, action, key) -> {
            if (key != null && key.getKeyCode() != KeyEvent.KEYCODE_ENTER) return false;
            if (key == null || key.getAction() == KeyEvent.ACTION_DOWN) submit();
            return true;
        });
        entry.addView(line, new LinearLayout.LayoutParams(0, -2, 1));
        send = button(entry, "发送", v -> submit());
        root.addView(entry);
        setContentView(root);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(0, this::close);
        }
        refresh();
    }

    private void showNotice() {
        try (var input = getAssets().open("NOTICE.txt"); var bytes = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[4096];
            int n;
            while ((n = input.read(chunk)) >= 0) bytes.write(chunk, 0, n);
            new AlertDialog.Builder(this).setTitle("PRoot 与依赖许可")
                    .setMessage(bytes.toString("UTF-8")).setPositiveButton("关闭", null).show();
        } catch (IOException e) {
            Toast.makeText(this, "无法读取许可说明", Toast.LENGTH_SHORT).show();
        }
    }

    private Button button(LinearLayout row, String label, View.OnClickListener action) {
        var view = new Button(this);
        view.setText(label);
        view.setOnClickListener(action);
        row.addView(view);
        return view;
    }

    private void submit() {
        String command = line.getText().toString();
        for (int i = 0; i < command.length(); i++) {
            if (Character.isISOControl(command.charAt(i))) {
                line.setError("请逐行输入，不要粘贴控制字符。");
                return;
            }
        }
        if (enqueue(command + "\n")) line.setText("");
    }

    private boolean enqueue(String text) {
        if (session.send(text)) return true;
        line.setError("暂时无法发送。请缩短输入或稍后重试。");
        return false;
    }

    @Override public boolean dispatchKeyEvent(KeyEvent key) {
        if (session != null && key.isCtrlPressed() && key.getKeyCode() == KeyEvent.KEYCODE_C) {
            if (key.getAction() == KeyEvent.ACTION_DOWN) enqueue("\003");
            return true;
        }
        return super.dispatchKeyEvent(key);
    }

    private void refresh() {
        var current = session.state;
        if (current == AlpineTerminal.State.CLEAN) {
            setResult(session.entered ? RESULT_OK : RESULT_FIRST_USER);
            finish();
            return;
        }
        if (!session.status.contentEquals(status.getText())) status.setText(session.status);
        boolean ready = current == AlpineTerminal.State.READY;
        send.setEnabled(ready);
        line.setEnabled(ready);
        interrupt.setEnabled(ready);
        size.setEnabled(ready);
        size.setText(session.wide ? "切至 96×32" : "切至 120×40");
        leave.setEnabled(current != AlpineTerminal.State.STOPPING);
        leave.setText(current == AlpineTerminal.State.BLOCKED ? "返回" : "退出");
        boolean follow = !scroll.canScrollVertically(1);
        output.setText(session.output());
        if (follow) scroll.post(() -> scroll.scrollTo(0, output.getHeight()));
    }

    private void close() {
        if (session == null || session.state == AlpineTerminal.State.BLOCKED) finish();
        else session.stop("正在停止并清退子进程…");
    }

    @Override public void onBackPressed() { close(); }

    @Override protected void onStart() {
        super.onStart();
        if (session != null) session.attach(render);
    }

    @Override protected void onStop() {
        if (session != null) session.detach(render);
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (isFinishing() && session != null && session == owner) {
            if (session.state == AlpineTerminal.State.CLEAN) owner = null;
            else session.stop("正在停止并清退子进程…");
        }
        super.onDestroy();
    }
}
