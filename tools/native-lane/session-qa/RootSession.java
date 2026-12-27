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
                if (!check(context, pair, id, fresh, report)) return report + "stopped";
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
        var binary = new File(context.getApplicationInfo().nativeLibraryDir, "libroots.so");
        if (!binary.canExecute() || binary.canWrite()) throw new IOException();
        var builder = new ProcessBuilder(binary.getPath(), id, fresh ? "install" : "verify")
                .directory(pair).redirectErrorStream(true);
        builder.environment().clear();
        Process process = builder.start();
        try {
            process.getOutputStream().close();
            if (!process.waitFor(135, TimeUnit.SECONDS)) {
                report.append(id).append(" supervisor=timeout reaped=unknown\n");
                return false;
            }
            try (var input = new DataInputStream(process.getInputStream())) {
                byte[] bytes = new byte[4096];
                int length = 0;
                while (length < bytes.length) {
                    int n = input.read(bytes, length, bytes.length - length);
                    if (n < 0) break;
                    length += n;
                }
                if (length == bytes.length) throw new IOException();
                String stages = new String(bytes, 0, length, StandardCharsets.US_ASCII);
                report.append(id).append(" supervisor=").append(process.exitValue()).append("\n").append(stages);
                String ok = " exit=0 signal=0 reaped=ok\n";
                String expected = fresh ? "install" + ok + "reentry" + ok : "persistence" + ok;
                return process.exitValue() == 0 && stages.equals("shell" + ok + expected);
            }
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
