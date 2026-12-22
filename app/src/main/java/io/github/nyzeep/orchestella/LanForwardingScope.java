package io.github.nyzeep.orchestella;

import android.net.ConnectivityManager;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import io.github.nyzeep.orchestella.runtime.network.SocketPortForwarder.LanBinding;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** One non-persistent grant per live port engine, shared by its TCP and UDP listeners. */
final class LanForwardingScope {
    record Link(Object identity, Inet4Address address, Predicate<InetAddress> permits) {}
    interface Monitor {
        Link current();
        AutoCloseable observe(Consumer<Link> changed);
    }

    @FunctionalInterface
    interface Bind {
        void run(LanBinding binding) throws IOException;
    }

    private static final Executor CLEANUP = Executors.newSingleThreadExecutor(task -> {
        Thread worker = new Thread(task, "lan-forward-cleanup");
        worker.setDaemon(true);
        return worker;
    });

    static Monitor android(ConnectivityManager manager) {
        if (manager == null) return null;
        // Reuse SSH's Wi-Fi/Ethernet, non-VPN and RFC1918 subnet checks.
        LanSshServer.AndroidNetworkMonitor monitor = new LanSshServer.AndroidNetworkMonitor(manager);
        return new Monitor() {
            private Link link(LanSshServer.Link link) {
                return link == null ? null : new Link(link, link.getAddress(), link.getSubnet()::permits);
            }
            @Override public Link current() { return link(monitor.currentLink()); }
            @Override public AutoCloseable observe(Consumer<Link> changed) {
                return monitor.register(next -> changed.accept(link(next)));
            }
        };
    }

    private static final class Grant {
        final Object leaseOwner = new Object();
        final Link link;
        final LanBinding binding;
        volatile boolean revoked;
        AutoCloseable observer;

        Grant(Link link) {
            this.link = link;
            this.binding = new LanBinding(link.address(), peer -> !revoked && link.permits().test(peer));
        }

        boolean matches(Link next) {
            return !revoked && next != null && Objects.equals(link.identity(), next.identity())
                    && link.address().equals(next.address());
        }
    }

    private final Object engineLock;
    private final String instanceId;
    private final Monitor monitor;
    private final Consumer<PortForwardingRule> unbind;
    private final Map<String, PortForwardingRule> active = new HashMap<>();
    private Grant current;

    LanForwardingScope(Object engineLock, String instanceId, Monitor monitor, Consumer<PortForwardingRule> unbind) {
        this.engineLock = engineLock;
        this.instanceId = instanceId;
        this.monitor = monitor;
        this.unbind = unbind;
    }

    /** Mutations and address reads share the owning engine's lock. */
    void apply(PortForwardingRule rule, Bind bind) throws IOException {
        if (!rule.isLanExposed()) {
            bind.run(null);
            remove(rule.id());
            return;
        }
        try {
            Grant grant = requireGrant();
            bind.run(grant.binding);
            active.put(rule.id(), rule);
            if (grant.revoked) {
                revoke(grant);
                throw new IOException("网络已变化，请重新确认局域网转发");
            }
            ServerLeaseRegistry.getInstance().registerLanForwarding(rule.id(), instanceId, grant.leaseOwner);
        } finally {
            if (active.isEmpty()) close();
        }
    }

    private Grant requireGrant() throws IOException {
        try {
            Link link = monitor == null ? null : monitor.current();
            if (current != null && !current.matches(link)) revoke(current);
            if (link == null) throw new IOException("请连接使用私有 IPv4 地址的 Wi-Fi 或有线网络，并关闭 VPN");
            if (current == null) {
                Grant grant = new Grant(link);
                current = grant;
                grant.observer = monitor.observe(next -> {
                    if (!grant.matches(next)) invalidate(grant);
                });
                if (grant.observer == null || !grant.matches(monitor.current())) {
                    throw new IOException("网络已变化，请重新确认局域网转发");
                }
            }
            return current;
        } catch (RuntimeException unavailable) {
            if (current != null) revoke(current);
            throw new IOException("无法确认局域网状态，请检查网络权限", unavailable);
        }
    }

    /** The owning engine has independently detected a change of network or transport. */
    void invalidateCurrent() {
        if (current != null) invalidate(current);
    }

    private void invalidate(Grant grant) {
        // Stop admitting peers immediately. Unbinding can wait for a guest
        // handshake or gateway response, so keep it off Android's callback thread.
        if (grant.revoked) return;
        grant.revoked = true;
        CLEANUP.execute(() -> {
            synchronized (engineLock) {
                revoke(grant);
            }
        });
    }

    private void revoke(Grant grant) {
        if (current != grant) return;
        grant.revoked = true;
        for (PortForwardingRule rule : new ArrayList<>(active.values())) unbind.accept(rule);
        close();
    }

    String address(PortForwardingRule rule) {
        return current != null && !current.revoked && rule.equals(active.get(rule.id()))
                ? current.link.address().getHostAddress() : null;
    }

    void remove(String id) {
        if (active.remove(id) != null) {
            ServerLeaseRegistry.getInstance().unregisterLanForwarding(id, instanceId, current.leaseOwner);
        }
        if (active.isEmpty()) close();
    }

    void close() {
        if (current == null) return;
        current.revoked = true;
        AutoCloseable observer = current.observer;
        Object owner = current.leaseOwner;
        current = null;
        for (String id : active.keySet()) ServerLeaseRegistry.getInstance().unregisterLanForwarding(id, instanceId, owner);
        active.clear();
        if (observer != null) {
            try { observer.close(); } catch (Exception ignored) { /* Already revoked. */ }
        }
    }
}
