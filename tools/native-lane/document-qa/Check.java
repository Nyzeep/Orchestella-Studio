// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.streamcheck;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Debug;
import android.os.Process;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.widget.*;
import io.github.nyzeep.orchestella.compat.CompatExport;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.UUID;
import kotlin.Unit;
import org.json.JSONObject;

/** Manual QA only. No incoming paths, URI arguments, start commands or external storage. */
public final class Check extends Activity {
    private static final String STORE = "io.github.nyzeep.orchestella.qa.streamstore";
    private static final int ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final String[] ENTRY = {"cancel", "revoke", "space", "disconnect", "retry", "small"};
    private static final long MIB = 1L << 20;
    private static final String FILE = "中文结果.html";
    private String[] queue;
    private int index;
    private String batch;
    private volatile boolean stop;
    private Button small, large;
    private TextView status;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        var box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(40, 180, 40, 60);
        status = new TextView(this);
        status.setText("独立合成文档 · 不访问用户目录\n先执行故障与 128 MiB 核验。");
        box.addView(status);
        small = new Button(this);
        small.setText("故障与 128 MiB");
        small.setOnClickListener(v -> begin(ENTRY));
        large = new Button(this);
        large.setText("1 GiB");
        large.setEnabled(qualified());
        large.setOnClickListener(v -> { if (qualified()) begin(new String[]{"large"}); });
        var cancel = new Button(this);
        cancel.setText("停止");
        cancel.setOnClickListener(v -> stop = true);
        box.addView(small); box.addView(large); box.addView(cancel);
        setContentView(box);
    }

    private boolean qualified() {
        return getPreferences(MODE_PRIVATE).getBoolean("small", false);
    }

    private void begin(String[] trials) {
        if (queue != null) return;
        if (trials == ENTRY && !getPreferences(MODE_PRIVATE).edit().remove("small").commit()) return;
        queue = trials;
        index = 0;
        batch = UUID.randomUUID().toString();
        small.setEnabled(false);
        large.setEnabled(false);
        stop = false;
        next();
    }

    private void next() {
        if (stop || isDestroyed()) { end("已停止"); return; }
        if (index == queue.length) {
            if (queue == ENTRY && !getPreferences(MODE_PRIVATE).edit().putBoolean("small", true).commit()) {
                end("无法保存准入状态"); return;
            }
            end("通过 · " + batch); return;
        }
        status.setText("选择合成文档 · " + queue[index]);
        startActivityForResult(new Intent().setClassName(STORE, STORE + ".Issue")
                .putExtra("mode", queue[index]), 10);
    }

    private void end(String text) {
        queue = null;
        status.setText(text);
        small.setEnabled(true);
        large.setEnabled(qualified());
    }

    @Override protected void onDestroy() { stop = true; super.onDestroy(); }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (queue == null || request != 10 || result != RESULT_OK || data == null ||
                data.getStringExtra("selection") == null) { end("选择失效"); return; }
        var uri = Uri.parse(data.getStringExtra("selection"));
        String mode = queue[index];
        if (!"content".equals(uri.getScheme()) || !(STORE + ".documents").equals(uri.getAuthority()) ||
            !DocumentsContract.getDocumentId(uri).matches(mode + "-[0-9a-f-]{36}")) { end("文档标识不符"); return; }
        new Thread(() -> {
            boolean ok = false;
            var report = new JSONObject();
            try {
                report.put("batch", batch).put("mode", mode);
                ok = trial(uri, mode, report);
            } catch (Exception e) {
                try { report.put("error", e.getClass().getSimpleName()); } catch (Exception ignored) {}
            } finally {
                if (granted(uri)) {
                    try { call(uri, "qa-revoke"); } catch (Exception e) { ok = false; }
                }
                ok &= !granted(uri) && !stop;
            }
            try {
                report.put("ok", ok).put("released", !granted(uri));
                var dir = getFilesDir().toPath();
                var stage = Files.createTempFile(dir, "pending-", ".tmp");
                Files.write(stage, report.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                Files.move(stage, dir.resolve(batch + "-" + mode + ".json"), StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) { ok = false; }
            final boolean complete = ok;
            runOnUiThread(() -> {
                if (!complete) end("未通过 · " + mode + " · " + batch);
                else { index++; next(); }
            });
        }, "stream-check").start();
    }

    private Bundle call(Uri uri, String method) {
        return getContentResolver().call(uri, method, DocumentsContract.getDocumentId(uri), null);
    }

    private boolean granted(Uri uri) {
        return checkUriPermission(uri, Process.myPid(), Process.myUid(), ACCESS) == PackageManager.PERMISSION_GRANTED;
    }

    private static String hex(byte[] bytes) {
        var value = new StringBuilder();
        for (byte b : bytes) value.append(Integer.toHexString(256 + (b & 255)), 1, 3);
        return value.toString();
    }

    private boolean trial(Uri uri, String mode, JSONObject report) throws Exception {
        long size = (mode.equals("large") ? 1024L : mode.equals("small") ? 128L : 4L) * MIB;
        long free = getFilesDir().getUsableSpace();
        report.put("size", size).put("availableBefore", free);
        if (!granted(uri) || free < size + 2L * 1024 * MIB) return false;
        var input = new Pattern(size);
        final long[] pos = {-1, -1}, start = new long[2], elapsed = new long[2];
        final long[] peak = {Debug.getPss(), 0};
        final int[] samples = new int[2];
        final boolean[] cancelled = {false};
        Bundle[] store = {call(uri, "qa-status")};
        report.put("clientStartKiB", peak[0]).put("providerStartKiB", store[0].getLong("providerPssKiB"));
        String title;
        try (var export = CompatExport.Companion.html(FILE, input, size, (writing, bytes) -> {
            int side = writing ? 0 : 1;
            long now = SystemClock.elapsedRealtimeNanos();
            if (bytes <= pos[side] || bytes > size) throw new IllegalStateException();
            if (bytes == 0) start[side] = now;
            pos[side] = bytes;
            elapsed[side] = now - start[side];
            if (bytes == 0 || bytes % (8 * MIB) == 0 || bytes == size || bytes == MIB) {
                ++samples[side];
                peak[0] = Math.max(peak[0], Debug.getPss());
                boolean revoke = writing && bytes == MIB && mode.equals("revoke");
                store[0] = call(uri, revoke ? "qa-revoke" : "qa-status");
                peak[1] = Math.max(peak[1], store[0].getLong("providerPeakKiB"));
                runOnUiThread(() -> status.setText(mode + (writing ? " · 写入 " : " · 回读 ") +
                        (bytes / MIB) + "/" + (size / MIB) + " MiB"));
                if (writing && bytes == MIB && mode.equals("cancel")) cancelled[0] = true;
            }
            return Unit.INSTANCE;
        })) {
            var receipt = export.save(this, uri, ACCESS, () -> !cancelled[0] && !stop);
            title = receipt.getTitle();
            report.put("receipt", title).put("renamed", receipt.getText().contains("中文结果 (1).html"));
        }
        if (granted(uri)) store[0] = call(uri, "qa-status");
        Bundle stats = store[0];
        String fault = stats.getString("injected", "");
        long actual = stats.getLong("length");
        report.put("writeBytes", pos[0]).put("readBytes", pos[1]).put("length", actual)
            .put("writeNs", elapsed[0]).put("readNs", elapsed[1]).put("writeSamples", samples[0])
            .put("readSamples", samples[1]).put("clientPeakKiB", peak[0]).put("providerPeakKiB", peak[1])
            .put("availableAfter", getFilesDir().getUsableSpace()).put("injected", fault)
            .put("originalIntact", stats.getBoolean("intact"));
        if (!stats.getBoolean("intact") || stop) return false;
        switch (mode) {
            case "cancel": return cancelled[0] && title.equals("保存未完成") && actual == MIB;
            case "revoke": return fault.equals("revoked") && title.equals("保存未完成") && !granted(uri) && actual == MIB;
            case "space": return fault.equals("ENOSPC") && title.equals("保存空间不足") && actual == MIB;
            case "disconnect": return fault.equals("read-pipe") && title.equals("已写入，未能核验") &&
                    pos[1] == MIB && actual == size;
            default:
                if (!title.equals("已保存并核验") || actual != size || pos[0] != size || pos[1] != size ||
                    !report.getBoolean("renamed")) return false;
        }
        var check = MessageDigest.getInstance("SHA-256");
        long count = 0, reopen = SystemClock.elapsedRealtimeNanos();
        try (InputStream stream = getContentResolver().openInputStream(uri)) {
            byte[] buf = new byte[65536];
            for (int n; (n = stream.read(buf)) != -1;) {
                if (n == 0 || stop || (count += n) > size) return false;
                check.update(buf, 0, n);
            }
        }
        String expected = hex(input.sha.digest()), observed = hex(check.digest());
        report.put("reopenNs", SystemClock.elapsedRealtimeNanos() - reopen).put("reopenBytes", count)
            .put("expected", expected).put("observed", observed);
        return count == size && expected.equals(observed);
    }

    // Distinct 64 KiB records; the first eight bytes are the big-endian record index.
    static final class Pattern extends InputStream {
        final MessageDigest sha;
        final byte[] block = new byte[65536];
        final long size;
        long pos;
        Pattern(long size) throws Exception {
            this.size = size;
            sha = MessageDigest.getInstance("SHA-256");
            for (int i = 0; i < block.length; ++i) block[i] = (byte)i;
        }
        @Override public int read() {
            if (pos == size) return -1;
            byte[] b = new byte[1];
            read(b, 0, 1);
            return b[0] & 255;
        }
        @Override public int read(byte[] to, int off, int len) {
            if (len == 0) return 0;
            if (pos == size) return -1;
            int at = (int)(pos % block.length);
            if (at == 0) ByteBuffer.wrap(block).putLong(pos / block.length);
            int n = (int)Math.min(size - pos, Math.min(len, block.length - at));
            System.arraycopy(block, at, to, off, n);
            sha.update(to, off, n);
            pos += n;
            return n;
        }
    }
}
