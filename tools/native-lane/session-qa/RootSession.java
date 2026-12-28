// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.litesession;

import android.content.Context;
import android.content.res.AssetManager;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Only the second QA identity carries this APK-verified, offline pair. No user input. */
final class RootSession {
    static final String PACKAGE = "io.github.nyzeep.orchestella.qa.litepair";

    static boolean pending(File data) {
        File pair = new File(data, "pair");
        return new File(pair, ".alpine-running").exists() || new File(pair, ".debian-running").exists();
    }

    static String run(Context context) {
        if (pending(context.getNoBackupFilesDir())) return "previous supervision incomplete";
        File pair = new File(context.getNoBackupFilesDir(), "pair");
        File ready = new File(pair, ".ready");
        try {
            // Only the call that unpacks the pinned fixture may install. Missing
            // guest data on a later visit must fail verification, never trigger a repair.
            boolean fresh = !ready.isFile();
            if (fresh) {
                if (!pair.mkdir()) return "fixture=incomplete";
                unpack(context.getAssets(), pair, "pair.bin");
                if (!ready.createNewFile()) return "fixture=blocked";
            }
            // A failed or interrupted run cannot silently restart a package transaction.
            var report = new StringBuilder();
            boolean allowed = true;
            for (String program : new String[]{"alpine/bin/busybox", "debian/usr/bin/dash"}) {
                File shell = new File(pair, program);
                boolean executable = shell.isFile() && Os.access(shell.getPath(), OsConstants.X_OK);
                report.append(program).append(executable ? " access=ok\n" : " access=denied\n");
                allowed &= executable;
            }
            if (!allowed) return report + "shell and installation skipped";
            for (String id : new String[]{"alpine", "debian"}) {
                File running = new File(pair, "." + id + "-running");
                if (!running.createNewFile()) return report + id + " previously stopped";
                if (!check(context, pair, id, fresh, report)) {
                    // Keep the running marker. Never repeat an incomplete installation.
                    return report + "stopped";
                }
                if (!running.delete()) throw new IOException();
            }
            return report + "pair=ok";
        } catch (ErrnoException failure) {
            return "fixture=blocked errno=" + failure.errno;
        } catch (IOException | SecurityException failure) {
            return "fixture=blocked " + failure.getClass().getSimpleName();
        }
    }

    private static String readName(DataInputStream input, int length) throws IOException {
        if (length < 1 || length >= 4096) throw new IOException();
        byte[] name = new byte[length];
        input.readFully(name);
        return new String(name, StandardCharsets.UTF_8);
    }

    static void unpack(AssetManager assets, File pair, String asset) throws IOException, ErrnoException {
        byte[] buffer = new byte[65536];
        long remaining = 512L << 20;
        boolean links = false;
        try (var in = new DataInputStream(new BufferedInputStream(
                assets.open(asset, AssetManager.ACCESS_STREAMING), buffer.length))) {
            for (int i = 0; i < 50000; i++) {
                int kind = in.readUnsignedByte();
                if (kind == 0 && in.read() == -1) return;
                int length = in.readUnsignedShort();
                int size = in.readInt();
                String name = readName(in, length);
                File file = new File(pair, name);
                if (size < 0 || (remaining -= size) < 0 || name.startsWith("/") ||
                    !file.getCanonicalPath().startsWith(pair.getCanonicalPath() + "/")) throw new IOException();
                if (kind == 4) {
                    // Links are written after all regular entries. No following a guest link as a parent.
                    links = true;
                    Os.symlink(readName(in, size), file.getPath());
                } else if (links) {
                    throw new IOException();
                } else if (kind == 1) {
                    if (size != 0 || !file.mkdir()) throw new IOException();
                } else if (kind == 2 || kind == 3) {
                    if (!file.createNewFile()) throw new IOException();
                    try (var out = new FileOutputStream(file)) {
                        while (size > 0) {
                            int count = Math.min(size, buffer.length);
                            in.readFully(buffer, 0, count);
                            out.write(buffer, 0, count);
                            size -= count;
                        }
                    }
                    // Preserve only the owner's execute bit from the trusted distribution archive.
                    Os.chmod(file.getPath(), kind == 2 ? 0700 : 0600);
                } else throw new IOException();
            }
        }
        throw new IOException();
    }

    static boolean check(Context context, File pair, String id, boolean fresh, StringBuilder report)
            throws IOException {
        var binary = new File(context.getApplicationInfo().nativeLibraryDir, "libroots.so");
        if (!binary.canExecute() || binary.canWrite()) throw new IOException();
        var probe = ProbeResult.run(new ProcessBuilder(binary.getPath(), id, fresh ? "install" : "verify")
                .directory(pair), context.getCacheDir(), 135, 32768);
        report.append(id).append(" supervisor=").append(probe.code).append('\n').append(probe.text);
        String ok = " exit=0 signal=0 reaped=ok\n";
        String expected = fresh ? "install" + ok + "reentry" + ok : "persistence" + ok;
        if (probe.code == 0 && probe.text.equals("shell" + ok + expected)) return true;
        if (PACKAGE.equals(context.getPackageName()) && probe.diagnosable()) {
            var diag = ProbeResult.run(new ProcessBuilder(binary.getPath(), id, "diag").directory(pair),
                    context.getCacheDir(), 210, 32768);
            report.append(id).append(" diag_exit=").append(diag.code).append('\n').append(diag.text);
        }
        return false;
    }
}

/** Only for fixed, short-lived probes. A private regular file avoids both pipe
 * backpressure and waiting for EOF from a surviving grandchild. */
final class ProbeResult {
    final int code;
    final String text;

    private ProbeResult(int code, String text) {
        this.code = code;
        this.text = text;
    }

    boolean diagnosable() {
        // Only an ordinary, fully reaped shell failure. Never start another
        // command after a timeout, incomplete receipt or failed supervision.
        return code == 5 && text.matches("(?s)shell exit=-?\\d+ signal=\\d+ reaped=ok\\n.*")
                && !text.contains("timeout=") && !text.contains("supervision=")
                && !text.contains("reaped=blocked") && !text.contains("reaped=unknown");
    }

    static ProbeResult run(ProcessBuilder builder, File cache, int seconds, int limit) throws IOException {
        File output = File.createTempFile("probe-", ".log", cache);
        try {
            builder.environment().clear();
            Process process = builder.redirectErrorStream(true).redirectOutput(output).start();
            try (var stdout = process.getInputStream(); var stderr = process.getErrorStream()) {
                process.getOutputStream().close();
                if (!process.waitFor(seconds, TimeUnit.SECONDS)) {
                    return new ProbeResult(-1, "timeout=1 reaped=unknown\n");
                }
                try (var input = new DataInputStream(new FileInputStream(output))) {
                    long size = output.length();
                    if (size > limit) return new ProbeResult(-1, "report=oversized\n");
                    byte[] bytes = new byte[(int)size];
                    input.readFully(bytes);
                    if (input.read() != -1) return new ProbeResult(-1, "report=changed\n");
                    return new ProbeResult(process.exitValue(), new String(bytes, StandardCharsets.US_ASCII));
                }
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                    if (!process.waitFor(2, TimeUnit.SECONDS)) throw new IOException();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } finally {
            if (!output.delete()) throw new IOException();
        }
    }
}
