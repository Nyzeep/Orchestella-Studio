package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import io.github.nyzeep.orchestella.runtime.contract.Protocol;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One managed guest sshd and one unpersisted loopback lease. Never touches the
 * user's terminal, local sshd (:22), existing keys or saved forwarding rules.
 */
final class LanSshGuest implements Closeable {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String PREPARE = "exec /bin/sh -c 'stty -echo || exit; "
            + "printf \"\\n%s%s\\n\" ORCHSSH: PREPARED; "
            + "export ENV=/dev/null PS1= PS2=; exec /bin/sh -s 2>/dev/null'\r";

    private final ExecutionSession pty;
    private final PortForwardingEngine.Live engine;
    private final PortForwardingRule rule;
    private final ArrayBlockingQueue<String> events = new ArrayBlockingQueue<>(4);
    private final AtomicBoolean closed = new AtomicBoolean();
    private final CountDownLatch exited = new CountDownLatch(1);
    private final Runnable onExit;
    private volatile boolean owned;
    final String marker;
    private String hostFingerprint;

    private LanSshGuest(ExecutionSession pty, PortForwardingEngine.Live engine,
                        PortForwardingRule rule, String marker, Runnable onExit) {
        this.pty = pty;
        this.engine = engine;
        this.rule = rule;
        this.onExit = onExit;
        this.marker = marker;
    }

    static LanSshGuest open(ExecutionSession session, PortForwardingEngine.Live engine,
                            LanSshPolicy.Access access, String script, Runnable onExit)
            throws IOException, InterruptedException {
        String address;
        if (session instanceof QemuInstanceLauncher.Session) {
            address = NetworkGatewayDaemon.GUEST_IP;
        } else if (session instanceof UmlInstanceLauncher.Session) {
            address = PortForwardingRule.LOOPBACK_ADDRESS;
        } else throw new IOException("当前引擎没有已验证的 SSH 传输通道");
        TerminalPtyHub hub = session.secondaryTerminals();
        if (hub == null || !hub.available()) {
            throw new IOException("独立终端通道未就绪，请等待实例启动或关闭一个多余的终端标签");
        }
        // Give the engine an ephemeral, private port. It must confirm the
        // binding; a collision never adopts a persisted listener.
        int free;
        try (ServerSocket candidate = new ServerSocket(0, 1,
                InetAddress.getByName(PortForwardingRule.LOOPBACK_ADDRESS))) {
            free = candidate.getLocalPort();
        }
        int guestPort = 20000 + RANDOM.nextInt(40000);
        PortForwardingRule rule = PortForwardingRule.defaultRule(
                UUID.randomUUID().toString(), Protocol.TCP, free, guestPort);
        if (!engine.supportsRule(rule) || !engine.isRunning()) {
            throw new IOException("实例网络暂不支持受控 SSH 转发");
        }
        LanSshGuest guest = new LanSshGuest(hub.open(132, 32), engine, rule,
                UUID.randomUUID().toString().replace("-", ""), onExit);
        boolean success = false;
        try {
            guest.launch(access, address, script);
            synchronized (engine) {
                engine.refresh();
                if (engine.isApplied(rule)) throw new IOException("本机临时端口冲突，请重试");
                engine.addRule(rule);
                guest.owned = true;
                if (!engine.isApplied(rule)) throw new IOException("实例没有确认临时转发");
            }
            success = true;
            return guest;
        } finally {
            if (!success) guest.close();
        }
    }

    private void launch(LanSshPolicy.Access access, String address, String script)
            throws IOException, InterruptedException {
        Thread reader = new Thread(this::readEvents, "ssh-guest-control");
        reader.setDaemon(true);
        reader.start();
        // A CREATE ACK alone doesn't mean the login shell has configured its
        // terminal yet. Don't send key material until echo is off and the new
        // non-interactive /bin/sh has taken over this private PTY.
        send(PREPARE);
        if (!"PREPARED".equals(awaitEvent())) throw new IOException("独立终端握手失败");
        // Only the fixed APK asset and validated, strictly alphanumeric fields
        // are sent to this guest shell. No user-provided script or key options.
        String argsHeader = buildLaunchArgs(access, address, rule.guestPort(), marker);
        // Keep the UML serial input below its throttle threshold. Markers
        // only occur between complete shell statements in the packaged asset.
        String[] stages = (argsHeader + "\n" + script.replace("\r\n", "\n"))
                .split("\n# ORCHSSH_STAGE\n", -1);
        for (int i = 0; i < stages.length - 1; i++) {
            String ack = "STAGED:" + i;
            send(stages[i] + "\nprintf '\\nORCHSSH:" + ack + "\\n'\n");
            if (!ack.equals(awaitEvent())) throw new IOException("独立终端未确认 SSH 配置");
        }
        send(stages[stages.length - 1] + "\n");
        String event = awaitEvent();
        if (!event.matches("HOST:SHA256:[a-zA-Z0-9+/]{43}")) {
            throw new IOException("实例未返回有效的 SSH 主机指纹");
        }
        hostFingerprint = event.substring(5);
    }

    static String buildLaunchArgs(
            LanSshPolicy.Access access, String address, int guestPort, String marker) {
        String base = "set -- " + access.account + " " + access.encodedKey + " "
                + address + " " + guestPort + " " + marker;
        long idleSec = Math.max(
                LanSshPolicy.MIN_IDLE_TIMEOUT_MS / 1000L,
                Math.min(LanSshPolicy.MAX_IDLE_TIMEOUT_MS / 1000L, access.idleTimeoutMs / 1000L));
        boolean customIdle = idleSec != (LanSshPolicy.DEFAULT_IDLE_TIMEOUT_MS / 1000L);
        if (access.allowTcpForwarding && !access.permitOpenTargets.isEmpty()) {
            String withFwd = base + " yes " + String.join(",", access.permitOpenTargets);
            return customIdle ? (withFwd + " " + idleSec) : withFwd;
        }
        return customIdle ? (base + " " + idleSec) : base;
    }

    private void send(String content) throws IOException {
        pty.terminalInput().write(content.getBytes(StandardCharsets.US_ASCII));
        pty.terminalInput().flush();
    }

    static final class PrerequisiteException extends IOException {
        final String reason;
        PrerequisiteException(String reason, String message) {
            super(message);
            this.reason = reason;
        }
    }

    private String awaitEvent() throws IOException, InterruptedException {
        String event = events.poll(14, TimeUnit.SECONDS);
        if (event == null) throw new IOException("SSH 准备超时，请检查 OpenSSH 和实例初始化状态");
        if (event.startsWith("ERROR:")) {
            String reason = event.substring(6);
            switch (reason) {
                case "server":
                    throw new PrerequisiteException(reason, "实例内未找到 OpenSSH 服务端（sshd）");
                case "hostkey":
                    throw new PrerequisiteException(reason, "实例缺少可用的 Ed25519 主机密钥");
                case "service":
                    throw new PrerequisiteException(reason, "实例内 OpenSSH 未就绪，请检查服务端与主机密钥");
                case "docker":
                    throw new PrerequisiteException(reason, "无法排除该账号的 Docker 管理权限，请换用受限账号");
                default:
                    break;
            }
            throw new IOException(switch (reason) {
                case "account", "locked" -> "请使用实例里已有且可登录的普通账号（UID 1000–65533）";
                case "privileged" -> "该账号具有免密 sudo 权限，请改用权限受限的普通账号";
                case "policy" -> "无法确认账号权限，请检查实例的 sudo 配置";
                case "key" -> "实例拒绝该 Ed25519 公钥，请检查 .pub 文件";
                case "config" -> "实例的 OpenSSH 配置检查失败，请检查版本和 /run/sshd";
                case "request" -> "SSH 启动参数校验未通过，请检查端口与转发目标";
                default -> "实例 SSH 会话未启动，请检查网络、端口和 OpenSSH 服务";
            });
        }
        return event;
    }

    private void readEvents() {
        try {
            InputStream in = pty.terminalOutput();
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            // This stream is never exposed or logged. Bound initial profile
            // chatter and tear down on unexpected sustained output.
            for (int n = 0; n < 65536; n++) {
                int b = in.read();
                if (b < 0) break;
                if (b == '\n') {
                    String value = line.toString("US-ASCII");
                    if (value.startsWith("ORCHSSH:")) {
                        if (!events.offer(value.substring(8))) break;
                    }
                    line.reset();
                } else if (b != '\r' && line.size() < 256) line.write(b);
            }
        } catch (IOException ignored) {
            // A dead private channel never migrates to the primary session.
        } finally {
            exited.countDown();
            events.offer("ERROR:stopped");
            if (!closed.get()) onExit.run();
        }
    }

    int localPort() { return rule.hostPort(); }
    String fingerprint() { return hostFingerprint; }

    boolean renew() {
        if (closed.get() || exited.getCount() == 0) return false;
        try {
            send("ORCHSSH:ALIVE\n");
            return true;
        } catch (IOException unavailable) {
            return false;
        }
    }

    boolean alive() {
        return !closed.get() && exited.getCount() != 0 && owned
                && engine.isRunning() && engine.isApplied(rule);
    }

    @Override public void close() throws IOException {
        if (!closed.compareAndSet(false, true)) return;
        try {
            // Give the dedicated supervisor time to revoke its key and reap
            // its own child. A control character alone can leave wait blocked.
            if (hostFingerprint != null && exited.getCount() != 0) {
                try {
                    send("ORCHSSH:STOP\n");
                    exited.await(1200, TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (IOException ignored) {
                    // PTY hangup is also trapped by the wrapper.
                }
            }
        } finally {
            try {
                pty.close();
            } finally {
                if (owned && engine.isRunning()) engine.removeRule(rule);
            }
        }
    }
}
