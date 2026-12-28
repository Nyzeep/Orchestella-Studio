// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.streamcheck;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Debug;
import android.os.Process;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import io.github.nyzeep.orchestella.compat.CompatExport;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.UUID;
import kotlin.Unit;
import org.json.JSONObject;

/** Shell-driven self-instrumentation. No exported Activity, path or URI arguments. */
public final class Check extends Instrumentation {
    private static final String STORE = "io.github.nyzeep.orchestella.qa.streamstore";
    private static final int ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final String[] ENTRY = {"cancel", "revoke", "space", "disconnect", "retry", "small"};
    private static final long MIB = 1L << 20;
    private static final String FILE = "中文结果.html";
    private final String batch = UUID.randomUUID().toString();
    private String selected;
    private volatile boolean stop;
    private Context app;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        selected = args == null ? null : args.getString("tier");
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        result.putString("batch", batch);
        boolean ok = false;
        try {
            app = getTargetContext();
            if (!"io.github.nyzeep.orchestella.qa.streamcheck".equals(app.getPackageName()) ||
                app.getApplicationInfo().uid != Process.myUid() ||
                !app.getPackageName().equals(getContext().getPackageName())) throw new SecurityException();
            var gate = app.getSharedPreferences("admission", Context.MODE_PRIVATE);
            if ("small".equals(selected)) {
                if (!gate.edit().clear().commit()) throw new IOException();
                for (String mode : ENTRY) {
                    result.putString("last", mode);
                    if (!runCase(mode)) return;
                }
                ok = gate.edit().putString("small", batch).commit();
            } else if ("large".equals(selected) && gate.contains("small")) {
                result.putString("small", gate.getString("small", ""));
                result.putString("last", "large");
                ok = runCase("large");
            }
        } catch (Exception e) {
            result.putString("error", e.getClass().getSimpleName());
        } finally {
            result.putString("verdict", ok ? "verified" : "incomplete");
            finish(ok ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
        }
    }

    @Override public void onDestroy() { stop = true; super.onDestroy(); }

    private boolean runCase(String mode) throws Exception {
        Bundle grant = app.getContentResolver().call(Uri.parse("content://" + STORE + ".issue"), "issue", mode, null);
        Uri uri = Uri.parse(grant.getString("selection"));
        if (!"content".equals(uri.getScheme()) || !(STORE + ".documents").equals(uri.getAuthority()) ||
            !DocumentsContract.getDocumentId(uri).matches(mode + "-[0-9a-f-]{36}")) throw new SecurityException();
        var report = new JSONObject();
        report.put("batch", batch).put("mode", mode);
        boolean ok = false;
        try {
            ok = trial(uri, mode, report);
        } catch (Exception e) {
            report.put("error", e.getClass().getSimpleName());
        } finally {
            if (granted(uri)) {
                try { call(uri, "qa-revoke"); } catch (Exception e) { ok = false; }
            }
            ok &= !granted(uri) && !stop;
        }
        report.put("ok", ok).put("released", !granted(uri));
        var dir = app.getFilesDir().toPath();
        var stage = Files.createTempFile(dir, "pending-", ".tmp");
        Files.write(stage, report.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        Files.move(stage, dir.resolve(batch + "-" + mode + ".json"), StandardCopyOption.ATOMIC_MOVE);
        var status = new Bundle();
        status.putString("mode", mode);
        status.putBoolean("verified", ok);
        sendStatus(1, status);
        return ok;
    }

    private Bundle call(Uri uri, String method) {
        return app.getContentResolver().call(uri, method, DocumentsContract.getDocumentId(uri), null);
    }

    private boolean granted(Uri uri) {
        return app.checkUriPermission(uri, Process.myPid(), Process.myUid(), ACCESS) == PackageManager.PERMISSION_GRANTED;
    }

    private static String hex(byte[] bytes) {
        var value = new StringBuilder();
        for (byte b : bytes) value.append(Integer.toHexString(256 + (b & 255)), 1, 3);
        return value.toString();
    }

    private boolean trial(Uri uri, String mode, JSONObject report) throws Exception {
        long size = (mode.equals("large") ? 1024L : mode.equals("small") ? 128L : 4L) * MIB;
        long free = app.getFilesDir().getUsableSpace();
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
                if (bytes == 0 || bytes == size || bytes % (64 * MIB) == 0) {
                    var checkpoint = new Bundle();
                    checkpoint.putString("progress", mode + (writing ? " write " : " read ") + bytes + "/" + size);
                    sendStatus(2, checkpoint);
                }
                if (writing && bytes == MIB && mode.equals("cancel")) cancelled[0] = true;
            }
            return Unit.INSTANCE;
        })) {
            var receipt = export.save(app, uri, ACCESS, () -> !cancelled[0] && !stop);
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
            .put("availableAfter", app.getFilesDir().getUsableSpace()).put("injected", fault)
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
        try (InputStream stream = app.getContentResolver().openInputStream(uri)) {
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
