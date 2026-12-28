// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.litesession;

import android.content.Context;
import android.content.res.AssetManager;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Only the second QA identity carries this APK-verified, offline pair. No user input. */
final class RootSession {
    static final String PACKAGE = "io.github.nyzeep.orchestella.qa.litepair";

    static boolean pending(File data) {
        File pair = new File(data, "pair");
        return Files.isSymbolicLink(pair.toPath()) || exists(new File(pair, ".alpine-running")) ||
                exists(new File(pair, ".debian-running"));
    }

    static String run(Context context) {
        if (pending(context.getNoBackupFilesDir())) return "previous supervision incomplete";
        File pair = new File(context.getNoBackupFilesDir(), "pair");
        File ready = new File(pair, ".ready");
        try {
            // Only the call that unpacks the pinned fixture may install. Missing
            // guest data on a later visit must fail verification, never trigger a repair.
            boolean fresh = !exists(pair);
            if (fresh) {
                unpack(context, pair);
                if (!ready.createNewFile()) return "fixture=blocked";
            } else if (!ready(pair)) return "fixture=incomplete";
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

    static boolean exists(File file) {
        return Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    static boolean ready(File dir) {
        return Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS) &&
               Files.isRegularFile(new File(dir, ".ready").toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    static void stop(Process process) throws IOException {
        if (!process.isAlive()) return;
        process.destroyForcibly();
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) throw new IOException("reaped=unknown");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    // The installed library is the only writer. It pins each parent, checks
    // its writes and publishes a sibling with RENAME_NOREPLACE only after the
    // final confirmation byte. An old root or unfinished transaction blocks it.
    static void unpack(Context context, File dir) throws IOException {
        boolean single = dir.getName().equals("terminal");
        File base = context.getNoBackupFilesDir();
        if (!dir.getParentFile().equals(base) || exists(dir) ||
            !Files.isDirectory(base.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            (!single && !dir.getName().equals("pair"))) throw new IOException();
        var binary = new File(context.getApplicationInfo().nativeLibraryDir, "libroots.so");
        if (!binary.canExecute() || binary.canWrite()) throw new IOException();
        var builder = new ProcessBuilder(binary.getPath(), "unpack", dir.getName()).directory(base);
        builder.environment().clear();
        Process process = builder.start();
        var feed = new FutureTask<Void>(() -> {
            String pin = single ? "dc1a6391fb5daa50bfa936e8a1ffb55240bd69a5134f1e1fd5e47c25d56b3d30"
                                : "5a52532500389cfa5ddd666754d23a99e108b3c6b64946438bc7cc482e192497";
            var sha = MessageDigest.getInstance("SHA-256");
            try (var out = process.getOutputStream();
                 var input = new DigestInputStream(context.getAssets().open(
                         single ? "alpine.bin" : "pair.bin", AssetManager.ACCESS_STREAMING), sha)) {
                byte[] buffer = new byte[65536];
                int count;
                while ((count = input.read(buffer)) > 0) out.write(buffer, 0, count);
                if (count != -1 || !new java.math.BigInteger(pin, 16).equals(
                        new java.math.BigInteger(1, sha.digest()))) throw new IOException();
                out.write('!');
            }
            return null;
        });
        new Thread(feed, "fixture-feed").start();
        try {
            if (!process.waitFor(180, TimeUnit.SECONDS) || process.exitValue() != 0) throw new IOException();
            feed.get(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            throw new IOException(e);
        } finally {
            feed.cancel(true);
            stop(process);
        }
    }

    static boolean check(Context context, File pair, String id, boolean fresh, StringBuilder report)
            throws IOException {
        if (!Files.isDirectory(pair.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            !Files.isDirectory(new File(pair, id).toPath(), LinkOption.NOFOLLOW_LINKS)) throw new IOException();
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

/** Drain concurrently with a bounded receipt. No replaceable cache file. */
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
        if (!Files.isDirectory(cache.toPath(), LinkOption.NOFOLLOW_LINKS)) throw new IOException();
        builder.environment().clear();
        Process process = builder.redirectErrorStream(true).start();
        var drain = new FutureTask<String>(() -> {
            try (var input = process.getInputStream()) {
                byte[] buffer = new byte[8192], receipt = new byte[limit];
                int used = 0;
                boolean overflow = false;
                for (int n; (n = input.read(buffer)) >= 0;) {
                    if (n == 0) throw new IOException();
                    if (overflow || n > limit - used) {
                        overflow = true;
                        continue;
                    }
                    System.arraycopy(buffer, 0, receipt, used, n);
                    used += n;
                }
                return overflow ? "report=oversized\n" : new String(receipt, 0, used, StandardCharsets.US_ASCII);
            }
        });
        var reader = new Thread(drain, "probe-report");
        reader.setDaemon(true);
        reader.start();
        try {
            process.getOutputStream().close();
            if (!process.waitFor(seconds, TimeUnit.SECONDS)) return new ProbeResult(-1, "timeout=1 reaped=unknown\n");
            return new ProbeResult(process.exitValue(), drain.get(2, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            throw new IOException(e);
        } finally {
            drain.cancel(true);
            RootSession.stop(process);
            process.getInputStream().close();
        }
    }
}
