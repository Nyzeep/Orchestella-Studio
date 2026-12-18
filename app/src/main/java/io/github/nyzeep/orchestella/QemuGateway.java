package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/** The supervisor owns one gateway for the VM, even if Android reaps its native child. */
final class QemuGateway implements RuntimeGateway {
    @FunctionalInterface interface Starter {
        NetworkGatewayDaemon.Running start() throws IOException;
    }

    private static final int MAX_RESTARTS = 3;
    private final Starter starter;
    private final ReentrantLock lifecycle = new ReentrantLock();
    private volatile NetworkGatewayDaemon.Running child;
    private volatile boolean stopping;
    private volatile boolean exhausted;
    private int restarts;
    private boolean cleanupUnknown;

    QemuGateway(Starter starter) throws IOException {
        this.starter = starter;
        this.child = starter.start();
    }

    void monitor(BooleanSupplier vmAlive) {
        Thread worker = new Thread(() -> {
            try {
                while (!stopping) {
                    // Block on process exit, without polling a healthy gateway on battery.
                    child.process.waitFor();
                    if (stopping || !vmAlive.getAsBoolean()) return;
                    Thread.sleep(1000);
                    if (!check(vmAlive)) return;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                exhausted = true;
            }
        }, "qemu-gateway-monitor");
        worker.setDaemon(true);
        worker.start();
    }

    /** Reuse only this VM's private frame socket. Reacquire the lease and reload saved forwards. */
    boolean check(BooleanSupplier vmAlive) {
        lifecycle.lock();
        try {
            if (stopping || exhausted || !vmAlive.getAsBoolean()) return false;
            if (child.isAlive()) return true;
            if (restarts >= MAX_RESTARTS || !child.stop(0)) {
                exhausted = true;
                return false;
            }
            if (stopping || !vmAlive.getAsBoolean()) return false;
            restarts++;
            try {
                child = starter.start();
            } catch (NetworkGatewayDaemon.UnconfirmedStartCleanup failure) {
                if (failure.unreleased != null) child = failure.unreleased;
                else cleanupUnknown = true;
                exhausted = true;
            } catch (IOException | RuntimeException unavailable) {
                exhausted = restarts >= MAX_RESTARTS;
            }
            // Stop may have timed out while the replacement was starting.
            if (stopping || !vmAlive.getAsBoolean()) {
                child.stop(0);
                return false;
            }
            return !exhausted;
        } finally {
            lifecycle.unlock();
        }
    }

    boolean isRecovering() {
        return !stopping && !exhausted && !child.isAlive();
    }

    @Override public boolean isAlive() {
        return child.isAlive();
    }

    @Override public PortForwardingEngine.Live forwardingEngine() {
        return stopping || exhausted ? null : child.forwardingEngine();
    }

    @Override public boolean stop(long graceMs) {
        stopping = true;
        try {
            if (!lifecycle.tryLock(Math.max(0, graceMs), TimeUnit.MILLISECONDS)) return false;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        try {
            return !cleanupUnknown && child.stop(graceMs);
        } finally {
            lifecycle.unlock();
        }
    }
}
