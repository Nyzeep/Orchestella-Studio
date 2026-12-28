// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.litesession;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.RejectedExecutionException;

/** Deterministic lifecycle interleavings and local child process receipts. */
public final class SessionTaskTest {
    public static void main(String[] args) throws Exception {
        var terminal = new TerminalText();
        for (String chunk : new String[]{"abc\r", "\nqa# \033[6", "n\rqa# \033", "[Jstty size\r\n",
                "\033]0;hidden", "\033", "\\32 96\r\n"}) {
            terminal.append(chunk.toCharArray(), chunk.length());
        }
        assert terminal.text.toString().equals("abc\nqa# stty size\n32 96\n");
        if (new java.io.File("/bin/sh").isFile()) {
            var cache = java.nio.file.Files.createTempDirectory("probe-test").toFile();
            var pair = new java.io.File(cache, "pair");
            assert pair.mkdir();
            var outer = new java.io.File(cache, ".probe-running");
            java.util.function.Supplier<String> forbidden = () -> {
                throw new AssertionError("libsession must not start before all markers are checked");
            };
            for (String root : new String[]{"alpine", "debian"}) {
                var marker = new java.io.File(pair, "." + root + "-running");
                assert marker.createNewFile() && RootSession.pending(cache);
                assert ProbeGate.run(cache, true, forbidden).equals("previous supervision incomplete");
                assert ProbeGate.run(cache, true, forbidden).equals("previous supervision incomplete");
                assert outer.delete();
                assert marker.delete() && !RootSession.pending(cache);
            }
            assert ProbeGate.run(cache, true, () -> {
                assert outer.isFile();
                assert ProbeGate.run(cache, true, forbidden).equals("previous supervision incomplete");
                return "control\npair=ok";
            }).endsWith("pair=ok");
            assert !outer.exists();
            var mark = new java.io.File(pair, ".ready");
            var sibling = new java.io.File(cache, "other");
            assert sibling.createNewFile();
            java.nio.file.Files.createSymbolicLink(mark.toPath(), sibling.toPath());
            assert !RootSession.ready(pair);
            assert mark.delete() && sibling.delete();
            assert mark.createNewFile() && RootSession.ready(pair);
            assert mark.delete();
            assert ProbeGate.run(cache, true, () -> "debian timeout=1 reaped=unknown").contains("timeout");
            assert outer.isFile();
            assert ProbeGate.run(cache, true, forbidden).equals("previous supervision incomplete");
            assert outer.delete();
            assert pair.delete();
            var oversized = ProbeResult.run(new ProcessBuilder("/bin/sh", "-c",
                    "head -c 1048576 /dev/zero >&2"), cache, 3, 32768);
            assert oversized.text.equals("report=oversized\n") && !oversized.diagnosable();
            var timeout = ProbeResult.run(new ProcessBuilder("/bin/sh", "-c", "exec sleep 10"), cache, 1, 128);
            assert timeout.text.contains("timeout=1") && !timeout.diagnosable();
            for (String suffix : new String[]{"", " timeout=1", " reaped=blocked", " reaped=unknown"}) {
                var failed = ProbeResult.run(new ProcessBuilder("/bin/sh", "-c",
                        "echo 'shell exit=255 signal=0 reaped=ok" + suffix + "'; exit 5"), cache, 2, 128);
                assert failed.diagnosable() == suffix.isEmpty();
            }
            assert cache.delete();
        }
        var task = new SessionTask();
        var worker = new ArrayDeque<Runnable>();
        var ui = new ArrayDeque<Runnable>();
        var old = new ArrayList<String>();
        var current = new ArrayList<String>();
        Runnable first = () -> old.add(task.message);
        Runnable second = () -> current.add(task.message);
        task.attach(first);
        task.start(worker::add, ui::add, () -> "receipt");
        task.detach(first);
        task.attach(second);
        assert task.running && current.get(0).equals("检查中…");
        task.start(worker::add, ui::add, () -> "duplicate");
        assert worker.size() == 1;
        worker.remove().run();
        assert task.running && ui.size() == 1;
        ui.remove().run();
        assert !task.running && old.size() == 2 && current.get(1).equals("receipt");
        task.start(worker::add, ui::add, () -> { throw new IllegalStateException(); });
        task.detach(second);
        worker.remove().run();
        ui.remove().run();
        assert !task.running && current.size() == 3;
        task.attach(second);
        assert current.get(3).equals("supervisor=blocked IllegalStateException");
        task.start(command -> { throw new RejectedExecutionException(); }, ui::add, () -> "never");
        assert !task.running && task.message.endsWith("RejectedExecutionException");
        task.start(Runnable::run, Runnable::run, () -> "retry");
        assert !task.running && task.message.equals("retry");
    }
}
