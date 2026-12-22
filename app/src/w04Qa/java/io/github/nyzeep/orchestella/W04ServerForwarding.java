package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import io.github.nyzeep.orchestella.runtime.contract.Protocol;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlNetworkProfile;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlPersistentGuestScripts;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/** QA only. LAN testing needs an explicit opt-in and a separate same-subnet client. */
final class W04ServerForwarding {
    private static final int TIMEOUT_MS = 8_000;
    private static final String RESPONDER = """
            import os, signal, socket, sys
            tcp = socket.socket()
            udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            tcp.bind(("127.0.0.1", 0))
            udp.bind(("127.0.0.1", 0))
            tcp.listen(1)
            if os.fork():
                print("W04_PORTS:%d:%d" % (tcp.getsockname()[1], udp.getsockname()[1]), flush=True)
                sys.exit(0)
            signal.alarm(30)
            conn, _ = tcp.accept()
            with conn, conn.makefile("rb") as reader:
                conn.sendall(b"TCP:" + reader.read(36))
            tcp.close()
            data, peer = udp.recvfrom(64)
            udp.sendto(b"UDP:" + data, peer)
            udp.close()
            """;

    private W04ServerForwarding() {}

    static void verifySsh(UmlInstanceLauncher.Session session, W04GuestShell shell, JSONObject result)
            throws Exception {
        // Observe the editor independently. A service receipt cannot prove WebView connectivity.
        result.put("editor", "unknown").put("editor_transport", "unsupported");
        try {
            var response = session.bridgeClient().feature("STATUS", "code-server");
            if (response.accepted()) {
                var state = io.github.nyzeep.orchestella.runtime.instance.features.GuestFeatureStatus
                        .parse(response.payload());
                if ("code-server".equals(state.profile())) {
                    result.put("editor", state.state()).put("editor_authenticated", state.authenticationConfigured());
                }
            }
        } catch (IllegalArgumentException | IOException unavailable) {
            // No managed editor on this disk. Do not bootstrap, start or expose it.
        }
        var installed = shell.run("test -x /usr/sbin/sshd", 5000);
        result.put("sshd_installed", installed.completed() && installed.exitCode() == 0);
        var active = shell.run("timeout 4 systemctl is-active --quiet ssh.service", 6000);
        result.put("ssh_unit_active", active.completed() && active.exitCode() == 0);
        var engine = session.portForwardingEngine();
        if (!(engine instanceof UmlPasstNetwork network) || !network.awaitReady(15_000L)) {
            throw new W04ServiceContinuity.Failure("server_relay_not_ready");
        }
        result.put("relay_ready", true);
        InetAddress local = InetAddress.getByName(PortForwardingRule.LOOPBACK_ADDRESS);
        PortForwardingRule rule;
        try (ServerSocket candidate = new ServerSocket(0, 1, local)) {
            rule = PortForwardingRule.defaultRule("qa-ssh-" + UUID.randomUUID(), Protocol.TCP,
                    candidate.getLocalPort(), 22);
        }
        engine.addRule(rule);
        try {
            result.put("loopback_bound", LocalSshCheck.listening(engine, rule));
            result.put("openssh_banner", LocalSshCheck.openSshBanner(engine, rule));
        } finally {
            engine.removeRule(rule);
        }
        try (ServerSocket released = new ServerSocket()) {
            released.setReuseAddress(true);
            released.bind(new InetSocketAddress(local, rule.hostPort()));
            result.put("revoked", !engine.isApplied(rule));
        }
        if (!result.getBoolean("openssh_banner")) {
            throw new W04ServiceContinuity.Failure(result.getBoolean("sshd_installed")
                    ? "guest_openssh_not_responding" : "guest_openssh_missing");
        }
    }

    /** Only upgrade recognized, unmodified copies on a disposable W04 Debian disk. */
    static boolean refreshLegacyRelay(W04GuestShell shell) throws Exception {
        boolean setup = refreshScript(shell, "/usr/lib/orchestella/setup-creds.sh",
                "9a1e73ea4431ca31efab7199f70a26d6b19f7d4fe2a37098899084c091175348",
                UmlPersistentGuestScripts.debianCredsSetupScript());
        boolean relay = refreshScript(shell, "/etc/orchestella/forward-connection.sh",
                "90128725d9706801fb829ee5599a2ecd4fa3282ae44d7d2ab7535c6445f0600a",
                UmlPersistentGuestScripts.debianForwardConnectionScript(
                        UmlNetworkProfile.DEFAULT_MAX_FORWARD_SLOTS, UmlNetworkProfile.DEFAULT_TCP_IDLE_SECONDS));
        if (setup) checked(shell, "/usr/lib/orchestella/setup-creds.sh >/dev/null 2>&1");
        checked(shell, "test -x /run/orchestella/udp-relay && grep -q U1 /etc/orchestella/forward-connection.sh");
        return setup || relay;
    }

    private static String checked(W04GuestShell shell, String command) throws Exception {
        var result = shell.run(command, 15_000L);
        if (!result.completed() || result.exitCode() != 0) throw new IOException("relay_upgrade_failed");
        return result.output().trim();
    }

    private static boolean refreshScript(W04GuestShell shell, String path, String legacy, String content)
            throws Exception {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        String expected = W04ProcSampler.sha256Hex(bytes);
        String current = checked(shell, "test ! -L " + path + " && sha256sum " + path + " | cut -d' ' -f1");
        if (!legacy.equals(current)) return false;
        String staging = path + ".w04-" + UUID.randomUUID();
        String encoded = Base64.getEncoder().encodeToString(bytes);
        try {
            checked(shell, "(umask 077; set -C; : > " + staging + ")");
            for (int offset = 0; offset < encoded.length(); offset += 1500) {
                String chunk = encoded.substring(offset, Math.min(encoded.length(), offset + 1500));
                checked(shell, "printf %s '" + chunk + "' | base64 -d >> " + staging);
            }
            checked(shell, "test \"$(sha256sum " + staging + " | cut -d' ' -f1)\" = " + expected
                    + " && test \"$(sha256sum " + path + " | cut -d' ' -f1)\" = " + legacy
                    + " && chmod 0755 " + staging + " && mv -f " + staging + " " + path);
        } finally {
            shell.run("rm -f " + staging, 5_000L);
        }
        return true;
    }

    private static int[] startResponder(W04GuestShell guestShell) throws Exception {
        String program = Base64.getEncoder().encodeToString(RESPONDER.getBytes(StandardCharsets.UTF_8));
        var launched = guestShell.run(
                "python3 -c 'import base64; exec(base64.b64decode(\"" + program + "\"))'", 12_000L);
        Matcher ports = Pattern.compile("W04_PORTS:([0-9]{1,5}):([0-9]{1,5})").matcher(launched.output());
        if (!launched.completed() || launched.exitCode() != 0 || !ports.find()) {
            throw new IOException("server_guest_echo_unavailable");
        }
        return new int[]{Integer.parseInt(ports.group(1)), Integer.parseInt(ports.group(2))};
    }

    static void verify(UmlInstanceLauncher.Session session, W04GuestShell guestShell, JSONObject result) throws Exception {
        var engine = session.portForwardingEngine();
        if (!(engine instanceof UmlPasstNetwork network) || !network.awaitReady(15_000L)) {
            throw new IOException("server_relay_not_ready");
        }
        int[] ports = startResponder(guestShell);
        InetAddress local = InetAddress.getByName(PortForwardingRule.LOOPBACK_ADDRESS);
        int port;
        try (ServerSocket candidate = new ServerSocket(0, 1, local);
                DatagramSocket available = new DatagramSocket(candidate.getLocalPort(), local)) {
            port = available.getLocalPort();
        }
        String nonce = UUID.randomUUID().toString();
        byte[] request = nonce.getBytes(StandardCharsets.US_ASCII);
        var tcp = PortForwardingRule.defaultRule("qa-tcp-" + nonce, Protocol.TCP, port,
                ports[0]);
        var udp = PortForwardingRule.defaultRule("qa-udp-" + nonce, Protocol.UDP, port,
                ports[1]);
        InetSocketAddress endpoint = new InetSocketAddress(local, port);
        engine.addRule(tcp);
        try {
            engine.addRule(udp);
            try (Socket stream = new Socket(); DatagramSocket datagrams = new DatagramSocket(0, local)) {
                stream.connect(endpoint, TIMEOUT_MS);
                stream.setSoTimeout(TIMEOUT_MS);
                stream.getOutputStream().write(request);
                byte[] response = new byte[request.length + 4];
                new DataInputStream(stream.getInputStream()).readFully(response);
                if (!Arrays.equals(response, ("TCP:" + nonce).getBytes(StandardCharsets.US_ASCII))) {
                    throw new IOException("server_tcp_response_mismatch");
                }
                result.put("tcp_round_trip", true);
                datagrams.connect(endpoint);
                datagrams.setSoTimeout(TIMEOUT_MS);
                datagrams.send(new DatagramPacket(request, request.length, endpoint));
                DatagramPacket reply = new DatagramPacket(new byte[64], 64);
                datagrams.receive(reply);
                if (!("UDP:" + nonce).equals(new String(reply.getData(), reply.getOffset(),
                        reply.getLength(), StandardCharsets.US_ASCII))) {
                    throw new IOException("server_udp_response_mismatch");
                }
            } finally {
                engine.removeRule(udp);
            }
        } finally {
            engine.removeRule(tcp);
        }
        if (engine.isApplied(tcp) || engine.isApplied(udp)) throw new IOException("server_rule_still_live");
        // Prove that the OS released both endpoints, independent of the engine's rule list.
        try (ServerSocket stream = new ServerSocket(); DatagramSocket datagrams = new DatagramSocket(null)) {
            stream.setReuseAddress(true);
            stream.bind(endpoint);
            datagrams.bind(endpoint);
        }
        result.put("udp_round_trip", true)
                .put("same_host_port", true).put("listeners_revoked", true).put("scope", "loopback");
    }

    static void verifyLan(UmlInstanceLauncher.Session session, W04GuestShell shell, Path cache, String token)
            throws Exception {
        var engine = session.portForwardingEngine();
        int[] ports = startResponder(shell);
        int host = 49152 + new java.security.SecureRandom().nextInt(16384);
        var tcp = PortForwardingRule.builder().protocol(Protocol.TCP).hostPort(host).guestPort(ports[0])
                .bindAddress(PortForwardingRule.LAN_EXPOSED_ADDRESS).allowLanExposure(true).build();
        var udp = PortForwardingRule.builder().protocol(Protocol.UDP).hostPort(host).guestPort(ports[1])
                .bindAddress(PortForwardingRule.LAN_EXPOSED_ADDRESS).allowLanExposure(true).build();
        engine.addRule(tcp);
        try {
            engine.addRule(udp);
            try {
                if (engine.boundAddress(tcp) == null || !engine.boundAddress(tcp).equals(engine.boundAddress(udp))) {
                    throw new IOException("lan_binding_unavailable");
                }
                waitForHost(cache, token, host);
            } finally {
                engine.removeRule(udp);
            }
        } finally {
            engine.removeRule(tcp);
        }
        if (engine.isApplied(tcp) || engine.isApplied(udp)) throw new IOException("lan_listener_still_active");
    }

    static void waitForHost(Path cache, String token, int host) throws Exception {
        Path ready = cache.resolve("w04-lan-" + token);
        Path ack = cache.resolve("w04-ack-" + token);
        Path pending = cache.resolve("w04-pending-" + token);
        try {
            Files.write(pending, Integer.toString(host).getBytes(StandardCharsets.US_ASCII),
                    java.nio.file.StandardOpenOption.CREATE_NEW);
            Files.move(pending, ready, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            for (int i = 0; i < 200 && !Files.isRegularFile(ack); ++i) Thread.sleep(100);
            if (!Files.isRegularFile(ack)) throw new IOException("lan_client_timeout");
        } finally {
            Files.deleteIfExists(pending);
            Files.deleteIfExists(ready);
            Files.deleteIfExists(ack);
        }
    }
}
