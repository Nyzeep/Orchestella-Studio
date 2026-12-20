package io.github.nyzeep.orchestella;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;

/** Simulates changing private networks on an isolated loopback interface. */
final class TestLanMonitor implements LanForwardingScope.Monitor {
    private final Inet4Address address;
    private volatile Object identity;
    private volatile Consumer<LanForwardingScope.Link> listener;
    final CountDownLatch unregistered = new CountDownLatch(1);

    TestLanMonitor(Object identity, String loopback) {
        this.identity = identity;
        try {
            address = (Inet4Address) InetAddress.getByName(loopback);
            if (!address.isLoopbackAddress()) throw new AssertionError("expected loopback");
        } catch (UnknownHostException impossible) {
            throw new AssertionError(impossible);
        }
    }

    @Override public LanForwardingScope.Link current() {
        return identity == null ? null : new LanForwardingScope.Link(
                identity, address, InetAddress::isLoopbackAddress);
    }

    @Override public AutoCloseable observe(Consumer<LanForwardingScope.Link> changed) {
        listener = changed;
        return () -> {
            listener = null;
            unregistered.countDown();
        };
    }

    void switchLink(Object next) {
        identity = next;
        Consumer<LanForwardingScope.Link> currentListener = listener;
        if (currentListener != null) currentListener.accept(current());
    }
}
