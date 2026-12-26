package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Read-only diagnostic of a selected local mapping. Never sends a user, key or password. */
final class LocalSshCheck {
    private LocalSshCheck() {}

    static boolean local(PortForwardingRule rule) {
        return rule.guestPort() == 22 && PortForwardingEngine.Live.supportsIpv4LoopbackTcp(rule);
    }

    static boolean listening(PortForwardingEngine.Live engine, PortForwardingRule rule) {
        return local(rule) && engine != null && engine.isRunning() && engine.isTransportReady() && engine.isApplied(rule)
                && PortForwardingRule.LOOPBACK_ADDRESS.equals(engine.boundAddress(rule));
    }

    static PortForwardingRule select(List<PortForwardingRule> rules, PortForwardingEngine.Live engine) {
        return rules.stream().filter(rule -> listening(engine, rule))
                .min(Comparator.comparingInt(PortForwardingRule::hostPort).thenComparing(PortForwardingRule::id))
                .orElse(null);
    }

    static String unavailable(List<PortForwardingRule> rules, PortForwardingEngine.Live engine) {
        if (rules.stream().noneMatch(LocalSshCheck::local)) {
            return "如需连接，请在实例详情添加本机 TCP 转发到实例端口 22。";
        }
        if (!engine.isTransportReady()) return "转发通道尚未就绪，请刷新网络后复查。";
        for (PortForwardingRule rule : rules) {
            if (!local(rule)) continue;
            if (engine.inactiveReason(rule) == PortForwardingEngine.Live.InactiveReason.PORT_UNAVAILABLE) {
                return "本机端口 " + rule.hostPort() + " 绑定失败，请释放端口后重新开启或编辑规则。";
            }
        }
        return "已有转发规则，请在实例详情检查并开启本机监听。";
    }

    static boolean openSshBanner(PortForwardingEngine.Live engine, PortForwardingRule rule) {
        if (!listening(engine, rule)) return false;
        try (Socket client = new Socket()) {
            client.connect(new InetSocketAddress(PortForwardingRule.LOOPBACK_ADDRESS, rule.hostPort()), 1500);
            var input = client.getInputStream();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            byte[] line = new byte[255];
            for (int i = 0; i < line.length; ++i) {
                long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (left <= 0) return false;
                client.setSoTimeout((int) left);
                int ch = input.read();
                if (ch == '\n' && i > 0 && line[i - 1] == '\r') {
                    String id = new String(line, 0, i - 1, StandardCharsets.US_ASCII);
                    return id.matches("SSH-2\\.0-OpenSSH_[0-9][!-~]*( [ -~]*)?") && listening(engine, rule);
                }
                if (ch != '\r' && (ch < 32 || ch > 126)) return false;
                line[i] = (byte) ch;
            }
        } catch (IOException unavailable) {
            return false;
        }
        return false;
    }
}
