// No browser, network or device required. The only target is a fresh child process group.
"use strict";
const { spawn } = require("node:child_process");
const { once } = require("node:events");
const assert = require("node:assert/strict");
const { test } = require("node:test");
const { stopService } = require("./uml_daily_editor.cjs");

for (const ignoreTerm of [false, true]) {
    test(ignoreTerm ? "timeout fails and reaps the service" : "normal service shutdown",
        { skip: process.platform !== "linux", timeout: 20000 }, async t => {
            const child = spawn(process.execPath, ["-e",
                (ignoreTerm ? 'process.on("SIGTERM", () => {});' : "")
                + 'setInterval(() => {}, 1000); process.send("ready");'],
            { detached: true, stdio: ["ignore", "ignore", "ignore", "ipc"] });
            t.after(() => {
                if (child.exitCode === null && !child.signalCode) child.kill("SIGKILL");
            });
            await once(child, "message");
            if (ignoreTerm) {
                await assert.rejects(stopService(child, 100));
                assert.equal(child.signalCode, "SIGKILL");
            } else {
                await stopService(child);
                assert.equal(child.signalCode, "SIGTERM");
            }
            assert.throws(() => process.kill(-child.pid, 0), { code: "ESRCH" });
        });
}
