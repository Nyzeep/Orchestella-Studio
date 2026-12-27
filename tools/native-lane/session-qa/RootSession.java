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
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Only the second QA identity carries this APK-verified, offline pair. No user input. */
final class RootSession {
    static final String PACKAGE = "io.github.nyzeep.orchestella.qa.litepair";

    static String run(Context context) {
        File pair = new File(context.getNoBackupFilesDir(), "pair");
        File ready = new File(pair, ".ready");
        try {
            // Only the call that unpacks the pinned fixture may install. Missing
            // guest data on a later visit must fail verification, never trigger a repair.
            boolean fresh = !ready.isFile();
            if (fresh) {
                if (!pair.mkdir()) return "fixture=incomplete";
                unpack(context.getAssets(), pair);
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
                    // On failure, run strictly read-only diagnostics without retrying install/verify.
                    diagnose(context, pair, id, report);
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

    private static void unpack(AssetManager assets, File pair) throws IOException, ErrnoException {
        byte[] buffer = new byte[65536];
        long remaining = 512L << 20;
        boolean links = false;
        try (var in = new DataInputStream(new BufferedInputStream(
                assets.open("pair.bin", AssetManager.ACCESS_STREAMING), buffer.length))) {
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

    private static boolean check(Context context, File pair, String id, boolean fresh, StringBuilder report)
            throws IOException {
        StringBuilder captured = new StringBuilder();
        int code = runProbe(context, pair, id, fresh ? "install" : "verify", report, captured, true);
        if (code == Integer.MIN_VALUE) return false;
        String stages = captured.toString();
        String ok = " exit=0 signal=0 reaped=ok\n";
        String expected = fresh ? "install" + ok + "reentry" + ok : "persistence" + ok;
        return code == 0 && stages.equals("shell" + ok + expected);
    }

    private static void diagnose(Context context, File pair, String id, StringBuilder report) {
        try {
            report.append(id).append(" diag_start\n");
            int code = runProbe(context, pair, id, "diag", report, null, false);
            if (code != Integer.MIN_VALUE) {
                report.append(id).append(" diag_exit=").append(code).append('\n');
            }
        } catch (IOException | RuntimeException failure) {
            report.append(id).append(" diag_error=").append(failure.getClass().getSimpleName()).append('\n');
        }
    }

    private static int runProbe(Context context, File pair, String id, String mode, StringBuilder report,
                                StringBuilder captured, boolean header) throws IOException {
        var binary = new File(context.getApplicationInfo().nativeLibraryDir, "libroots.so");
        if (!binary.canExecute() || binary.canWrite()) throw new IOException();
        var builder = new ProcessBuilder(binary.getPath(), id, mode)
                .directory(pair).redirectErrorStream(true);
        builder.environment().clear();
        Process process = builder.start();
        try (var input = new DataInputStream(process.getInputStream());
             var error = process.getErrorStream()) {
            process.getOutputStream().close();
            if (!process.waitFor(135, TimeUnit.SECONDS)) {
                report.append(id).append(header ? " supervisor=timeout reaped=unknown\n" : " diag=timeout reaped=unknown\n");
                return Integer.MIN_VALUE;
            }
            byte[] bytes = new byte[32768];
            int length = 0;
            boolean truncated = false;
            while (true) {
                int n = input.read(bytes, length, bytes.length - length);
                if (n < 0) break;
                length += n;
                if (length == bytes.length) {
                    truncated = true;
                    break;
                }
            }
            String stages = new String(bytes, 0, length, StandardCharsets.US_ASCII);
            if (truncated) stages += "\n...[truncated]\n";
            if (header) {
                report.append(id).append(" supervisor=").append(process.exitValue()).append("\n");
            }
            if (captured != null && !truncated) captured.append(stages);
            report.append(stages);
            return process.exitValue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                try {
                    if (!process.waitFor(2, TimeUnit.SECONDS)) throw new IOException();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
        }
    }
}
