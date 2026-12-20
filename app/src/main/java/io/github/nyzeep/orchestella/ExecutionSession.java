package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Strategy-neutral handle over one running Full Linux instance session
 * (ADR-0002): the UX layer consumes exactly this interface and never sees
 * which execution strategy — hardware virtualization or software emulation —
 * is backing it. Implementations live in the launcher layer beside their
 * strategy-specific transports.
 *
 * <p>Stream direction convention: an <em>input</em> stream carries data into
 * the guest (the host writes), an <em>output</em> stream carries data out of
 * the guest (the host reads). The terminal pair is the raw console; the
 * control pair speaks the Bridge v1 protocol.
 */
public interface ExecutionSession {
    /** Optional, launch-scoped guest PTY mux. Absence is never a shared-console tab. */
    default TerminalPtyHub secondaryTerminals() { return null; }

    /** Snapshot for the workstation. Each operation must still open its own channel. */
    default boolean hasAvailableSecondaryTerminal() {
        TerminalPtyHub hub = secondaryTerminals();
        return hub != null && hub.available();
    }

    /** Optional strategy-owned launch generation token associated with this session. */
    default String launchGeneration() {
        return null;
    }

    /** Resolved UML payload profile for this launch, when applicable. */
    default String kernelProfile() {
        return null;
    }

    /** Blocks until the guest exits; returns its exit status. */
    int waitFor() throws InterruptedException;

    /**
     * The guest console's input stream — the host writes shell keystrokes
     * here. Connects (with bounded retries) while the guest boots.
     */
    OutputStream terminalInput() throws IOException;

    /**
     * The guest console's output stream — the host reads the console
     * transcript here. Connects (with bounded retries) while the guest boots.
     */
    InputStream terminalOutput() throws IOException;

    /**
     * The Bridge control channel's input stream — the host writes the
     * host-initiated protocol (HELLO, PING, RESIZE) here. Connects (with
     * bounded retries) while the guest boots.
     */
    OutputStream controlInput() throws IOException;

    /**
     * The Bridge control channel's output stream — the host reads protocol
     * replies and guest-initiated commands here. Connects (with bounded
     * retries) while the guest boots.
     */
    InputStream controlOutput() throws IOException;

    /**
     * Best-effort teardown of session-owned resources; never throws. A session
     * that owns a runtime process also stops it with a bounded wait; channel-only
     * implementations keep their previous behavior.
     */
    void close();

    /** Stops the VM itself after an explicit force-stop action. */
    default void terminate() throws IOException {
        throw new IOException("This session cannot be forcibly stopped");
    }

    /**
     * Pushes a terminal grid resize to a host-owned PTY transport when the
     * session is backed directly by one; false otherwise.
     */
    default boolean resizeTerminalHost(int columns, int rows) {
        return false;
    }

    /**
     * The terminal pump observed the first complete integrated shell prompt.
     * Engines can record this once per launch on their launch timeline.
     */
    default void markShellReady() {
    }

    /**
     * Optional strategy-neutral display control contract for graphics desktop mode.
     * Null when the session does not provide Wayland display negotiation.
     */
    default io.github.nyzeep.orchestella.runtime.contract.DisplayControl displayControl() {
        return null;
    }

    /**
     * Optional strategy-neutral display graphics and input channel.
     * Null when the session does not provide a graphical display stream.
     */
    default io.github.nyzeep.orchestella.runtime.contract.DisplayChannel displayChannel() {
        return null;
    }

    /**
     * Optional strategy-neutral abstract local socket name carrying this session's
     * host-side PCM stream. Null when audio streaming is not provided by this strategy.
     */
    default String audioConsumerSocketName() {
        return null;
    }

    /** Connects the separate display transport using capabilities established by the guest probe. */
    default boolean connectDisplay(boolean keyboard, boolean unicodeText, boolean pointer) { return false; }
    default boolean reconnectDisplay(boolean keyboard, boolean unicodeText, boolean pointer) {
        return connectDisplay(keyboard, unicodeText, pointer);
    }

    /** Notifies the display session of a verified 32-char lowercase hex guest generation. */
    default void onDisplayGenerationObserved(String generation) {}

    /** True if the display can apply the verified capture generation on its current stream. */
    default boolean canUpdateCaptureOnLiveStream() { return false; }

    /**
     * Stops a live non-SHM display stream before sending a resize request so the guest
     * compositor/encoder stops spending CPU on pre-resize frames during the resize.
     * Returns true when an active stream was disconnected and must be reconnected after resize.
     */
    default boolean quiesceDisplayStreamForResize() { return false; }

    /** True if the transport binds each frame to trusted guest capture evidence. */
    default boolean requiresVerifiedCaptureGeneration() { return false; }

    /** Nonzero identity of the currently authenticated local transport, if available. */
    default long desktopTransportEpoch() { return 0L; }

    default String displayStatus() { return "显示数据面不可用"; }

    /** Records whether the guest desktop feature profile is installed/ready for this session. */
    default void markDesktopFeatureReady(boolean ready) {}

    /** Applies verified guest audio relay readiness to the per-instance relay. */
    default void observeDesktopAudioRelay(boolean ready) {}

    interface ServiceForward extends AutoCloseable {
        int hostPort();
        boolean isActive();
        @Override void close() throws IOException;
    }

    default ServiceForward openServiceForward(int guestPort) throws IOException {
        throw new IOException("本地服务转发在当前执行策略尚未验证");
    }

    /** The live adapter for this session's explicit user rules, or null when unavailable. */
    default PortForwardingEngine.Live portForwardingEngine() {
        return null;
    }

    /** Sanitized session network diagnostic code, or null when ready/not reported. */
    default String networkDiagnostic() {
        return null;
    }

    /** Human-readable runtime network status & capability hint, or null if unspecified. */
    default String networkStatusHint() {
        return null;
    }

    default io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.CapabilityMatrix capabilityMatrix() {
        return io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.CapabilityMatrix.softwareVirtualizationBaseline();
    }

    /**
     * Optional strategy-neutral BridgeClient for host-initiated control commands (such as clipboard sync).
     * Null when the session does not provide a control channel.
     */
    default io.github.nyzeep.orchestella.runtime.contract.BridgeClient bridgeClient() {
        return null;
    }

    /**
     * Retires a failed control transport after its reader has ended, without
     * affecting the VM or terminal. Call once on a worker thread for an explicit
     * UI re-entry. True means a fresh control client can be obtained and must
     * authenticate again; it does not mean control is ready. Unsupported, live,
     * or unsafe-to-retire channels return false without resetting their caches.
     */
    default boolean recoverControlChannel() {
        return false;
    }

    /**
     * Registers a strategy-neutral BridgeControl.Clipboard callback for guest-initiated clipboard sync.
     */
    default void registerClipboardBridge(io.github.nyzeep.orchestella.runtime.contract.BridgeControl.Clipboard clipboard) {
    }

    /**
     * Returns the active clipboard bridge registered on this session.
     */
    default io.github.nyzeep.orchestella.runtime.contract.BridgeControl.Clipboard clipboardBridge() {
        return null;
    }

    /**
     * Atomically marks that a bridge serving thread has started for this session.
     * Returns true if successfully marked (caller should run the loop), or false if already running.
     */
    default boolean markBridgeServing() {
        return false;
    }

    /**
     * Observation-only launch stage trace for this session (ticket 27), or
     * null when the session records nothing. Implementations keep it strictly
     * passive: observing must never change control flow, and the observer is
     * consulted by existing routes (bridge serving, stop path) without any
     * second reader or extra authentication.
     */
    default LaunchStageObserver launchStageObserver() {
        return null;
    }

    /**
     * G-06: the launch's GPU acceleration decision (enum single-source in
     * engine-qemu: {@code ACTIVE} keeps the gl-device arguments, {@code FALLBACK}
     * carries a grep-able {@code GpuFallbackReason}, {@code DISABLED} means the
     * acceleration flag was off). Never null; strategies without a GPU gate
     * report {@code DISABLED}. Honesty note: {@code ACTIVE} is wired-but-未验证
     * on real devices (G-08 owns the benchmark).
     */
    default io.github.nyzeep.orchestella.runtime.engineqemu.GpuAccelerationStatus gpuAccelerationStatus() {
        return io.github.nyzeep.orchestella.runtime.engineqemu.GpuAccelerationStatus.disabled();
    }

    /**
     * W04-08: live/session UML GPU hardware acceleration verdict (honest three-tier projection),
     * or {@code null} for non-UML strategies or before a UML verdict is available.
     */
    default io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator.RuntimeVerdict
            umlGpuRuntimeVerdict() {
        return null;
    }

    /** Updates the live UML GPU runtime receipt parsed from Guest desktop status, when applicable. */
    default void updateUmlGpuRuntimeReceipt(
            io.github.nyzeep.orchestella.runtime.capability.UmlGpuRuntimeReceipt receipt) {
    }
}

