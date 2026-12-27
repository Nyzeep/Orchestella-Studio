// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.litesession;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.RejectedExecutionException;

/** Deterministic lifecycle interleavings and local child process receipts. */
public final class SessionTaskTest {
    public static void main(String[] args) throws Exception {
        if (new java.io.File("/bin/sh").isFile()) {
            var cache = java.nio.file.Files.createTempDirectory("probe-test").toFile();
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
