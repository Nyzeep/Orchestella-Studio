// Run only inside a disposable Linux namespace with loopback as its only interface.
// Usage: node uml_daily_editor.cjs /path/to/bin/code-server /path/to/chromium
"use strict";
const { spawn, execFileSync } = require("node:child_process");
const { randomBytes } = require("node:crypto");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { setTimeout: delay } = require("node:timers/promises");

const host = "127.0.0.1";
const port = 8080;
const origin = "http://" + host + ":" + port;
const report = { status: "failed", stage: "preflight", arch: process.arch };

function check(ok) {
    if (!ok) throw new Error(report.stage);
}

function loopbackOnly() {
    const interfaces = Object.values(os.networkInterfaces()).flat();
    return interfaces.some(i => i.address === host) && interfaces.every(i => i.internal);
}

function listeners() {
    return ["/proc/net/tcp", "/proc/net/tcp6"].flatMap(table =>
        fs.readFileSync(table, "utf8").trim().split("\n").slice(1)
            .map(line => line.trim().split(/\s+/)).filter(fields => fields[3] === "0A")
            .map(fields => fields[1]));
}

function editorReady() {
    const all = listeners();
    check(loopbackOnly() && all.every(address => address === "0100007F:" + port.toString(16).toUpperCase()));
    return all.length === 1;
}

function signalGroup(service, signal) {
    if (!service?.pid) return false;
    try {
        process.kill(-service.pid, signal);
        return true;
    } catch (error) {
        if (error.code === "ESRCH") return false;
        throw error;
    }
}

async function stopService(service, graceMs = 10000) {
    try {
        signalGroup(service, "SIGTERM");
        await until(() => !signalGroup(service, 0), graceMs);
    } catch (error) {
        // Only the detached group created by this run. Forced cleanup never passes the test.
        signalGroup(service, "SIGKILL");
        await until(() => !signalGroup(service, 0), 10000);
        throw error;
    }
}

async function release(service, project, file) {
    const cleanup = report.isolationCleanup = { permissionAction: "test_chmod_000" };
    try {
        await stopService(service);
    } finally {
        fs.chmodSync(project, 0);
        cleanup.projectReadDenied = false;
        try { fs.readFileSync(file); } catch (e) { cleanup.projectReadDenied = e.code === "EACCES"; }
        cleanup.processGroupClosed = !signalGroup(service, 0);
        cleanup.listenerClosed = listeners().length === 0;
    }
    check(cleanup.projectReadDenied && cleanup.processGroupClosed && cleanup.listenerClosed);
}

async function until(condition, timeout = 90000) {
    const end = performance.now() + timeout;
    while (!condition()) {
        check(performance.now() < end);
        await delay(200);
    }
}

async function run() {
    check(process.platform === "linux" && process.getuid() !== 0 && process.geteuid() !== 0);
    check(loopbackOnly() && listeners().length === 0);
    const { chromium } = require("playwright-core");
    const launcher = fs.realpathSync(process.argv[2]);
    const executablePath = fs.realpathSync(process.argv[3]);
    process.umask(0o077);
    const home = fs.mkdtempSync(path.join(os.tmpdir(), "daily-editor-"));
    const env = { HOME: home, TMPDIR: home, XDG_RUNTIME_DIR: home, PATH: "/usr/bin:/bin", LANG: "C.UTF-8" };
    const project = path.join(home, "orders");
    const file = path.join(project, "daily.txt");
    fs.mkdirSync(project, { mode: 0o700 });
    fs.writeFileSync(file, "start", { flag: "wx" });
    const config = path.join(home, "config.yaml");
    fs.writeFileSync(config, "bind-addr: " + host + ":" + port + "\nauth: password\ncert: false\n", { flag: "wx" });
    const password = randomBytes(32).toString("hex");
    const suffix = randomBytes(8).toString("hex");
    const cookie = "code-server-session-" + suffix;
    let service, browser;
    const emergencyStop = () => signalGroup(service, "SIGKILL");
    process.once("exit", emergencyStop);
    try {
        report.stage = "verify-version";
        const version = execFileSync(launcher, ["--version", "--config", config],
            { env, cwd: home, timeout: 60000, stdio: ["ignore", "pipe", "ignore"] }).toString();
        check(/\b4\.141\.0\b/.test(version) && version.includes("8b41915d25547e2edd553bab03ea4cbd621f98c5"));
        report.version = "4.141.0";
        report.stage = "listen";
        service = spawn(launcher, ["--config", config, "--cookie-suffix", suffix, "--disable-proxy",
            "--disable-telemetry", "--disable-update-check", project],
            { cwd: home, detached: true, stdio: "ignore", env: { ...env, PASSWORD: password } });
        service.on("error", () => { report.spawnError = true; });
        await until(() => {
            check(!report.spawnError && service.exitCode === null && !service.signalCode);
            return editorReady();
        });
        report.loopbackOnly = true;
        report.stage = "browser";
        browser = await chromium.launch({ executablePath, env, chromiumSandbox: true, headless: true,
            args: ["--no-proxy-server", "--disable-background-networking", "--disable-dev-shm-usage"] });
        report.browser = browser.version();
        const context = await browser.newContext({ serviceWorkers: "block" });
        context.setDefaultTimeout(60000);
        await context.route("**/*", route => {
            const url = new URL(route.request().url());
            return url.origin === origin ? route.continue() : route.abort();
        });
        const loggedIn = async () => (await context.cookies(origin)).some(c => c.name === cookie);
        const open = async () => {
            const tab = await context.newPage();
            let connected = false;
            tab.on("websocket", socket => {
                if (new URL(socket.url()).host === host + ":" + port) connected = true;
            });
            await tab.goto(origin);
            return { tab, connected: () => connected };
        };
        report.stage = "anonymous";
        let session = await open();
        const login = session.tab.locator('input[type="password"]');
        await login.waitFor();
        check(!await loggedIn());
        report.anonymousDenied = true;
        report.stage = "login";
        await login.fill(password);
        await login.press("Enter");
        await session.tab.locator(".monaco-workbench").waitFor();
        check(await loggedIn());
        report.login = true;

        async function save(session, previous, text) {
            const { tab, connected } = session;
            await tab.locator(".monaco-workbench").waitFor();
            await until(connected);
            // Leave the scratch folder in Restricted Mode if the trust dialog appears.
            const deny = tab.getByRole("button", { name: /No, I don't trust/i });
            const entry = tab.locator(".explorer-viewlet").getByText("daily.txt", { exact: true }).first();
            await deny.or(entry).first().waitFor();
            if (await deny.isVisible()) await deny.click();
            await entry.click();
            const lines = tab.locator(".editor-instance .monaco-editor .view-lines").filter({ hasText: previous }).first();
            await lines.click();
            await tab.keyboard.press("Control+a");
            await tab.keyboard.insertText(text);
            await tab.keyboard.press("Control+s");
            await until(() => fs.readFileSync(file, "utf8").trimEnd() === text, 30000);
            check(editorReady());
        }

        report.stage = "edit-save";
        await save(session, "start", "saved-first");
        report.firstSaved = true;
        report.stage = "disconnect";
        await session.tab.close();
        await context.setOffline(true);
        const probe = await context.newPage();
        const disconnected = await probe.goto(origin).then(() => false,
            error => error.message.includes("ERR_INTERNET_DISCONNECTED"));
        await probe.close();
        check(disconnected);
        report.disconnected = true;
        await context.setOffline(false);
        report.stage = "reconnect-save";
        session = await open();
        await save(session, "saved-first", "saved-again");
        report.reconnectedAndSaved = true;
        report.stage = "logout";
        await session.tab.goto(origin + "/logout");
        await session.tab.locator('input[type="password"]').waitFor();
        check(!await loggedIn());
        await session.tab.close();
        const after = await open();
        await after.tab.locator('input[type="password"]').waitFor();
        check(!after.connected() && !await loggedIn() && editorReady());
        report.browserLogout = { cookieCleared: true, loginRequiredOnNewPage: true, serviceStillListening: true };
        report.stage = "release";
    } finally {
        try {
            await release(service, project, file);
            process.off("exit", emergencyStop);
        } finally {
            if (browser) await browser.close();
        }
    }
    report.status = "passed";
    report.stage = "complete";
}

if (require.main === module) {
    run().catch(error => {
        // Never log URLs, credentials, cookies, browser traces, process arguments or project paths.
        report.error = error.name;
        process.exitCode = 1;
    }).finally(() => console.log(JSON.stringify(report)));
}

module.exports = { stopService };
