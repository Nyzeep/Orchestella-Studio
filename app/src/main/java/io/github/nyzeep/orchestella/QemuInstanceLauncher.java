package io.github.nyzeep.orchestella;

import android.content.Context;
import android.net.LocalSocket;
import android.os.SystemClock;
import android.util.Log;
import io.github.nyzeep.orchestella.RuntimeProcessSupervisor.StopResult;
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.BridgeControl;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine;
import io.github.nyzeep.orchestella.runtime.contract.SessionCapabilities;
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig;
import io.github.nyzeep.orchestella.runtime.engineqemu.GpuAccelerationStatus;
import io.github.nyzeep.orchestella.runtime.engineqemu.QemuLaunchSpec;
import io.github.nyzeep.orchestella.runtime.engineqemu.QemuProcessLauncher;
import io.github.nyzeep.orchestella.runtime.engineqemu.QemuTuning;
import io.github.nyzeep.orchestella.runtime.engineqemu.RuntimeArtifactManifest;
import io.github.nyzeep.orchestella.runtime.engineqemu.VirglGpuLifecycle;
import io.github.nyzeep.orchestella.runtime.engineqemu.VirglJniBridge;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Starts one instance's packaged QEMU from {@code nativeLibraryDir} with the
 * fixed argument array (policy section 4: no shell, no writable-directory
 * execution), wires the exit watcher to the normal-guest-stop transition, and
 * registers the neutral session carrying both abstract-socket channels
 * (bridge control + terminal) for {@link TerminalActivity}.
 */
public final class QemuInstanceLauncher {
    /** Thrown when a potentially exposed host forward cannot be rolled back cleanly. */
    static final class UnconfirmedForwardRevocationException extends IOException {
        UnconfirmedForwardRevocationException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Live QEMU session exposing only the strategy-neutral surface. */
    public static final class Session implements ExecutionSession, RuntimeOwnedSession {
        private final String controlSocketName;
        private final String terminalSocketName;
        private final String instanceId;
        private final QemuProcessLauncher.ProcessHandle handle;
        private final RuntimeGateway gateway;
        private final RuntimeProcessSupervisor supervisor;
        private final LaunchTimeline timeline;
        /** Observation-only stage trace (ticket 27); null records nothing. */
        private final LaunchStageObserver stageObserver;
        private final BridgeConnector connector = new BridgeConnector();
        private final Object terminalLock = new Object();
        private LocalSocket terminalSocket;
        private volatile TerminalPtyHub secondary;

        @Override public TerminalPtyHub secondaryTerminals() { return secondary; }

        private void startSecondaryTransport(String privatePath) {
            Thread opener = new Thread(() -> {
                for (int attempt = 0; attempt < 60 && !closing; attempt++) {
                    LocalSocket socket = new LocalSocket();
                    try {
                        socket.connect(new android.net.LocalSocketAddress(privatePath,
                                android.net.LocalSocketAddress.Namespace.FILESYSTEM));
                        if (socket.getPeerCredentials().getUid() != android.os.Process.myUid()) {
                            closeQuietly(socket);
                            return;
                        }
                        TerminalPtyHub hub = new TerminalPtyHub(socket.getInputStream(),
                                socket.getOutputStream(), socket::close);
                        synchronized (terminalLock) {
                            if (closing) hub.close();
                            else secondary = hub;
                        }
                        return;
                    } catch (IOException | RuntimeException unavailable) {
                        closeQuietly(socket);
                        try { Thread.sleep(100); }
                        catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return; }
                    }
                }
            }, "qemu-pty-connect");
            opener.setDaemon(true);
            opener.start();
        }
        private volatile BridgeControl.Clipboard clipboardBridge;
        private final String proxySocketName;
        private LocalSocket proxySocket;
        private io.github.nyzeep.orchestella.runtime.network.BridgeProxyGateway proxyGateway;
        private final RfbDisplaySession displayChannel;
        /**
         * Named owner of the control-channel protocol (connect / recover /
         * claim / control-side retirement) and of the monitor that guards it.
         * The session keeps the shell: every public signature below is
         * unchanged and delegates to this collaborator.
         */
        private final ControlChannelLifecycle controlLifecycle;
        private final java.util.Set<SessionServiceForward> serviceForwards =
                new java.util.concurrent.CopyOnWriteArraySet<>();
        /**
         * G-05 engine-owned audio loop. Null unless the launcher wired it; closed with
         * the other channels. Audio playback itself stays UI-driven (see capabilityMatrix).
         */
        private volatile AudioHostRelay audioRelay;
        private volatile String audioConsumerSocketName;
        /**
         * G-06 GPU decision for this launch (enum single-source in engine-qemu).
         * Disabled until the launcher attaches the real gate outcome; G-07 reads
         * it through {@link #gpuAccelerationStatus()}.
         */
        private volatile GpuAccelerationStatus gpuAccelerationStatus = GpuAccelerationStatus.disabled();

        /**
         * One live forward. {@link #close()} keeps the API contract for a single
         * user-visible forward (it must unexpose); {@link #releaseForStop()} is the
         * stop fast path, where the gateway process exit closes the listener and a
         * remote round-trip per forward would only burn the stop deadline.
         */
        private final class SessionServiceForward implements ExecutionSession.ServiceForward {
            private final io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule rule;
            private final int hostPort;
            private final PortForwardingEngine.Live engine;
            private final AtomicBoolean active = new AtomicBoolean(true);

            SessionServiceForward(io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule rule,
                    int hostPort, PortForwardingEngine.Live engine) {
                this.rule = rule;
                this.hostPort = hostPort;
                this.engine = engine;
            }

            @Override public int hostPort() { return hostPort; }

            @Override public boolean isActive() {
                return active.get() && engine.isRunning() && engine.isApplied(rule);
            }

            @Override public void close() throws IOException {
                if (!active.get()) return;
                if (engine.isRunning()) engine.removeRule(rule);
                active.set(false);
                serviceForwards.remove(this);
            }

            /**
             * Stops tracking the forward without pretending it is released: the
             * listener remains owned by gvproxy until the gateway process exits.
             * {@link #isActive()} already checks gateway liveness, so an
             * UNCONFIRMED stop keeps reporting the truth instead of a false
             * "inactive" state.
             */
            void releaseForStop() {
                serviceForwards.remove(this);
            }
        }

        Session(String controlSocketName, String terminalSocketName,
                QemuProcessLauncher.ProcessHandle handle) {
            this(controlSocketName, terminalSocketName,
                    QemuLaunchSpec.defaultProxySocketName(controlSocketName), handle);
        }

        Session(String controlSocketName, String terminalSocketName, String proxySocketName,
                QemuProcessLauncher.ProcessHandle handle) {
            this(controlSocketName, terminalSocketName, proxySocketName, null, null, handle, null);
        }

        Session(String controlSocketName, String terminalSocketName,
                QemuProcessLauncher.ProcessHandle handle, String instanceId) {
            this(controlSocketName, terminalSocketName,
                    QemuLaunchSpec.defaultProxySocketName(controlSocketName), null, null, handle, instanceId);
        }

        Session(String controlSocketName, String terminalSocketName, String proxySocketName,
                QemuProcessLauncher.ProcessHandle handle, String instanceId) {
            this(controlSocketName, terminalSocketName, proxySocketName, null, null, handle, instanceId);
        }

        Session(String controlSocketName, String terminalSocketName, String proxySocketName,
                String displaySocketPath, String token, QemuProcessLauncher.ProcessHandle handle) {
            this(controlSocketName, terminalSocketName, proxySocketName, displaySocketPath, token, handle, null);
        }

        Session(String controlSocketName, String terminalSocketName, String proxySocketName,
                String displaySocketPath, String token, QemuProcessLauncher.ProcessHandle handle,
                String instanceId, NetworkGatewayDaemon.Running gateway) {
            this(controlSocketName, terminalSocketName, proxySocketName, displaySocketPath, token,
                    handle, instanceId, (RuntimeGateway) gateway, null);
        }

        Session(String controlSocketName, String terminalSocketName, String proxySocketName,
                String displaySocketPath, String token, QemuProcessLauncher.ProcessHandle handle,
                String instanceId, NetworkGatewayDaemon.Running gateway, LaunchTimeline timeline) {
            this(controlSocketName, terminalSocketName, proxySocketName, displaySocketPath, token,
                    handle, instanceId, (RuntimeGateway) gateway, timeline);
        }

        private Session(String controlSocketName, String terminalSocketName, String proxySocketName,
                String displaySocketPath, String token, QemuProcessLauncher.ProcessHandle handle,
                String instanceId, RuntimeGateway gateway) {
            this(controlSocketName, terminalSocketName, proxySocketName, displaySocketPath, token,
                    handle, instanceId, gateway, null, null);
        }

        private Session(String controlSocketName, String terminalSocketName, String proxySocketName,
                String displaySocketPath, String token, QemuProcessLauncher.ProcessHandle handle,
                String instanceId, RuntimeGateway gateway, LaunchTimeline timeline) {
            this(controlSocketName, terminalSocketName, proxySocketName, displaySocketPath, token,
                    handle, instanceId, gateway, timeline, null);
        }

        private Session(String controlSocketName, String terminalSocketName, String proxySocketName,
                String displaySocketPath, String token, QemuProcessLauncher.ProcessHandle handle,
                String instanceId, RuntimeGateway gateway, LaunchTimeline timeline,
                LaunchStageObserver stageObserver) {
            this.controlSocketName = controlSocketName;
            this.terminalSocketName = terminalSocketName;
            this.instanceId = instanceId;
            this.proxySocketName = proxySocketName;
            this.handle = handle;
            this.gateway = gateway;
            this.timeline = timeline;
            this.stageObserver = timeline == null
                    ? stageObserver
                    : new TimelineBridgeStageObserver(stageObserver, timeline);
            this.supervisor = new RuntimeProcessSupervisor(handle, gateway, this::closeChannels,
                    this.stageObserver == null ? null : new SupervisorStopFacts());
            this.controlLifecycle = new ControlChannelLifecycle(controlSocketName, this::connect,
                    this::hasLiveTerminal);
            this.displayChannel = displaySocketPath == null ? null : new RfbDisplaySession(() ->
                    openDisplayStreams(displaySocketPath), token, this::bridgeClient, false, true, 15);
            startProxyGateway();
        }

        LaunchTimeline launchTimeline() {
            return timeline;
        }

        @Override
        public LaunchStageObserver launchStageObserver() {
            return stageObserver;
        }

        private static final class TimelineBridgeStageObserver implements LaunchStageObserver {
            private final LaunchStageObserver delegate;
            private final LaunchTimeline timeline;

            TimelineBridgeStageObserver(LaunchStageObserver delegate, LaunchTimeline timeline) {
                this.delegate = delegate;
                this.timeline = timeline;
            }

            @Override
            public void onGate(ProductionStageRecorder.Stage stage) {
                if (delegate != null) delegate.onGate(stage);
            }

            @Override
            public void onGateAuthenticated(ProductionStageRecorder.Stage stage) {
                if (delegate != null) delegate.onGateAuthenticated(stage);
                if (stage == ProductionStageRecorder.Stage.AGENT_AUTHENTICATED) {
                    timeline.mark(LaunchTimeline.Stage.BRIDGE_READY);
                }
            }

            @Override
            public void onFallback(ProductionStageRecorder.Failure failure) {
                if (delegate != null) delegate.onFallback(failure);
            }

            @Override
            public void onFailure(ProductionStageRecorder.Failure failure) {
                if (delegate != null) delegate.onFailure(failure);
            }

            @Override
            public void onStopFact(ProductionStageRecorder.StopFact fact) {
                if (delegate != null) delegate.onStopFact(fact);
            }

            @Override
            public void onFinish() {
                if (delegate != null) delegate.onFinish();
            }
        }

        /**
         * Maps the supervisor's stop facts onto the independent stop facts
         * (ticket 27): owner-verified VM exit, channels/FD release and gateway
         * release are each observed from the existing decision points, and the
         * resources fact is recorded only once both resource owners reported
         * success. The recorder deduplicates retries.
         */
        private final class SupervisorStopFacts implements RuntimeProcessSupervisor.StopObserver {
            private boolean channelsOk;
            private boolean gatewayOk;

            @Override public void onVmStoppedObserved() {
                stageObserver.onStopFact(ProductionStageRecorder.StopFact.OWNED_VM_STOPPED);
            }

            @Override public void onChannelsReleased(boolean released) {
                channelsOk = released;
                observeResourcesReleased();
            }

            @Override public void onGatewayReleased(boolean released) {
                gatewayOk = released;
                observeResourcesReleased();
            }

            private void observeResourcesReleased() {
                if (channelsOk && gatewayOk) {
                    stageObserver.onStopFact(
                            ProductionStageRecorder.StopFact.OWNED_RESOURCES_RELEASED);
                }
            }
        }

        private static final long DISPLAY_CONNECT_TIMEOUT_MS = 15_000L;
        private static final long CLOSE_GRACE_MS = 1000L;
        private static final long TERMINATE_GRACE_MS = 3000L;
        private static final long EXIT_GRACE_MS = 3000L;
        private static final java.util.concurrent.ExecutorService DISPLAY_CONNECT_EXECUTOR =
                new java.util.concurrent.ThreadPoolExecutor(0, 2, 30L, java.util.concurrent.TimeUnit.SECONDS,
                        new java.util.concurrent.SynchronousQueue<>(), runnable -> {
                            Thread thread = new Thread(runnable, "qemu-display-connect");
                            thread.setDaemon(true);
                            return thread;
                        });

        Session(String controlSocketName, String terminalSocketName, String proxySocketName,
                String displaySocketPath, String token, QemuProcessLauncher.ProcessHandle handle, String instanceId) {
            this(controlSocketName, terminalSocketName, proxySocketName, displaySocketPath, token,
                    handle, instanceId, (RuntimeGateway) null);
        }

        private static io.github.nyzeep.orchestella.runtime.contract.display.RfbDisplayChannel.Streams
                openDisplayStreams(String displaySocketPath) throws IOException {
            LocalSocket socket = new LocalSocket();
            InputStream input;
            OutputStream output;
            try {
                input = socket.getInputStream();
                output = socket.getOutputStream();
            } catch (IOException | RuntimeException failure) {
                closeQuietly(socket);
                throw failure;
            }
            return QemuInstanceLauncher.openDisplayStreams(new DisplaySocket() {
                @Override public void connect() throws IOException {
                    socket.connect(new android.net.LocalSocketAddress(displaySocketPath,
                            android.net.LocalSocketAddress.Namespace.FILESYSTEM));
                }
                @Override public InputStream input() { return input; }
                @Override public OutputStream output() { return output; }
                @Override public void close() throws IOException { socket.close(); }
            }, DISPLAY_CONNECT_EXECUTOR, DISPLAY_CONNECT_TIMEOUT_MS);
        }

        @Override public boolean connectDisplay(boolean keyboard, boolean unicodeText, boolean pointer) {
            return displayChannel != null && displayChannel.connect(
                    new io.github.nyzeep.orchestella.runtime.contract.display.RfbDisplayChannel.InputCapabilities(
                            keyboard, unicodeText, pointer));
        }

        @Override public boolean reconnectDisplay(boolean keyboard, boolean unicodeText, boolean pointer) {
            return displayChannel != null && displayChannel.connect(
                    new io.github.nyzeep.orchestella.runtime.contract.display.RfbDisplayChannel.InputCapabilities(
                            keyboard, unicodeText, pointer), true);
        }

        @Override public String displayStatus() {
            return displayChannel == null ? "显示数据面未配置" : displayChannel.message();
        }

        private volatile boolean closing;

        @Override public PortForwardingEngine.Live portForwardingEngine() {
            return closing || gateway == null ? null : gateway.forwardingEngine();
        }

        private static final int MAX_SERVICE_FORWARD_PORT_ATTEMPTS = 16;

        interface PortCandidate extends java.io.Closeable {
            int localPort();
            @Override void close() throws IOException;
        }

        @FunctionalInterface
        interface PortOpener {
            PortCandidate open() throws IOException;
        }

        @Override public synchronized ServiceForward openServiceForward(int guestPort) throws IOException {
            return openServiceForward(guestPort, () -> {
                java.net.ServerSocket candidate = new java.net.ServerSocket(0, 1,
                        java.net.InetAddress.getByName("127.0.0.1"));
                return new PortCandidate() {
                    @Override public int localPort() { return candidate.getLocalPort(); }
                    @Override public void close() throws IOException { candidate.close(); }
                };
            });
        }

        synchronized ServiceForward openServiceForward(int guestPort, PortOpener portOpener) throws IOException {
            if (closing) throw new IOException("session is closing");
            if (guestPort != 18080) throw new IOException("service port is not approved");
            if (instanceId == null) throw new IOException("service owner is unavailable");
            PortForwardingEngine.Live engine = portForwardingEngine();
            if (engine == null || !engine.isRunning()) throw new IOException("gateway forwarding is unavailable");
            int port = allocateServiceForwardHostPort(portOpener);
            io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule rule =
                    io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule.defaultRule(
                            java.util.UUID.randomUUID().toString(),
                            io.github.nyzeep.orchestella.runtime.contract.Protocol.TCP, port, guestPort);
            if (!engine.supportsRule(rule)) {
                throw new IOException("service forwarding rule is not supported");
            }
            SessionServiceForward forward = new SessionServiceForward(rule, port, engine);
            try {
                engine.addRule(rule);
                if (!engine.isApplied(rule)) throw new IOException("service forwarding was not confirmed");
                serviceForwards.add(forward);
                return forward;
            } catch (IOException failure) {
                // Retain tracking only if rolling back a potentially exposed rule fails;
                // pre-exposure rejections (reserved ports / unsupported rules) are never added.
                try {
                    engine.removeRule(rule);
                } catch (IOException removal) {
                    failure.addSuppressed(removal);
                    serviceForwards.add(forward);
                    throw new UnconfirmedForwardRevocationException("本地转发撤销未确认，请停止实例以关闭监听", failure);
                }
                throw failure;
            }
        }

        private static int allocateServiceForwardHostPort(PortOpener portOpener) throws IOException {
            java.util.List<PortCandidate> skipped = new java.util.ArrayList<>();
            try {
                for (int attempt = 0; attempt < MAX_SERVICE_FORWARD_PORT_ATTEMPTS; attempt++) {
                    PortCandidate candidate = portOpener.open();
                    int port = candidate.localPort();
                    if (!io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule.isReservedHostPort(port)) {
                        candidate.close();
                        return port;
                    }
                    skipped.add(candidate);
                }
                throw new IOException("no unreserved loopback port available for service forwarding");
            } finally {
                for (PortCandidate socket : skipped) {
                    try { socket.close(); } catch (IOException ignored) { /* best-effort cleanup */ }
                }
            }
        }

        /** Package-visible for stop-path tests: forwards still tracked by this session. */
        int trackedServiceForwardCount() {
            return serviceForwards.size();
        }

        private void startProxyGateway() {
            if (proxySocketName == null) return;
            Thread proxyThread = new Thread(() -> {
                try {
                    LocalSocket socket = connect(proxySocketName);
                    synchronized (Session.this) {
                        if (closing) {
                            closeQuietly(socket);
                            return;
                        }
                        this.proxySocket = socket;
                        this.proxyGateway = new io.github.nyzeep.orchestella.runtime.network.BridgeProxyGateway(
                                socket.getInputStream(), socket.getOutputStream());
                        this.proxyGateway.startAsync();
                    }
                    Log.i("OrchestellaQemu", "Virtio-serial netproxy gateway active on " + proxySocketName);
                } catch (Exception e) {
                    Log.w("OrchestellaQemu", "Could not connect to netproxy socket: " + e.getMessage());
                }
            }, "orchestella-proxy-gateway-" + controlSocketName);
            proxyThread.setDaemon(true);
            proxyThread.start();
        }

        @Override
        public int waitFor() throws InterruptedException {
            return handle.waitFor();
        }

        @Override
        public void terminate() throws IOException {
            if (stopRuntime(TERMINATE_GRACE_MS) == StopResult.UNCONFIRMED) {
                throw new IOException("virtual machine stop was not confirmed");
            }
        }

        @Override
        public StopResult stopRuntime(long graceMs) {
            synchronized (this) { closing = true; }
            if (timeline != null) timeline.mark(LaunchTimeline.Stage.STOP_REQUESTED);
            if (stageObserver != null) {
                stageObserver.onGate(ProductionStageRecorder.Stage.STOP_REQUESTED);
            }
            StopResult stop;
            try {
                stop = supervisor.stop(graceMs);
            } catch (RuntimeException | Error failure) {
                if (timeline != null) timeline.finish();
                if (stageObserver != null) {
                    stageObserver.onFailure(ProductionStageRecorder.Failure.STOP_FAILED);
                }
                throw failure;
            }
            if (timeline != null) {
                timeline.markStopConfirmed(stop);
                timeline.finish();
            }
            if (stageObserver != null && stop != StopResult.UNCONFIRMED) {
                stageObserver.onFinish();
            }
            if (stop == StopResult.UNCONFIRMED) {
                RuntimeProcessSupervisor.Diagnostics diagnostics = supervisor.diagnostics();
                Log.w(TAG, "runtime-stop-unconfirmed stage=" + diagnostics.stage()
                        + " pid=" + diagnostics.pid() + " forced=" + diagnostics.forced()
                        + " graceMs=" + diagnostics.graceMs()
                        + " exitCode=" + diagnostics.exitCode());
            }
            return stop;
        }

        @Override
        public boolean isRuntimeAlive() {
            return supervisor.isRuntimeAlive();
        }

        /**
         * W1-04 (R-08): the terminal pump observed the guest shell handover
         * prompt; close the launch timeline's T0 → SHELL_READY chain. Idempotent
         * at the recorder and a no-op when this session carries no timeline.
         */
        @Override
        public void markShellReady() {
            if (timeline != null) {
                timeline.mark(LaunchTimeline.Stage.SHELL_READY);
            }
        }

        /** The watcher and every pool path use the same idempotent supervisor stop. */
        StopResult confirmRuntimeStopped() {
            return stopRuntime(EXIT_GRACE_MS);
        }

        @Override
        public OutputStream terminalInput() throws IOException {
            return terminal().getOutputStream();
        }

        @Override
        public InputStream terminalOutput() throws IOException {
            return terminal().getInputStream();
        }

        @Override
        public OutputStream controlInput() throws IOException {
            return controlLifecycle.controlInput();
        }

        @Override
        public InputStream controlOutput() throws IOException {
            return controlLifecycle.controlOutput();
        }

        @Override
        public void close() {
            stopRuntime(CLOSE_GRACE_MS);
        }

        /** Closes host channels exactly once; the supervisor owns when this runs. */
        private void closeChannels() {
            closing = true;
            // Stop fast path: release forwards locally. The gvproxy process is stopped
            // immediately afterwards and its exit closes every listener; issuing
            // refresh/unexpose/refresh per forward here would cost up to 4.5 s each.
            for (SessionServiceForward forward : serviceForwards) {
                forward.releaseForStop();
            }
            serviceForwards.clear();
            AudioHostRelay relay = audioRelay;
            if (relay != null) {
                relay.close();
                audioRelay = null;
            }
            audioConsumerSocketName = null;
            if (displayChannel != null) {
                displayChannel.close();
            }
            if (proxyGateway != null) {
                proxyGateway.close();
                proxyGateway = null;
            }
            if (proxySocket != null) {
                closeQuietly(proxySocket);
                proxySocket = null;
            }
            controlLifecycle.retireControlChannel();
            synchronized (terminalLock) {
                if (secondary != null) {
                    secondary.close();
                    secondary = null;
                }
                if (terminalSocket != null) {
                    closeQuietly(terminalSocket);
                    terminalSocket = null;
                }
            }
        }

        /**
         * G-05: installs the engine-owned audio relay started by the launcher. The
         * relay owns the per-instance abstract listener; this session only
         * carries its lifetime. Never called by tests with a real listener.
         */
        void attachAudioRelay(AudioHostRelay relay) {
            attachAudioRelay(relay, null);
        }

        void attachAudioRelay(AudioHostRelay relay, String consumerSocketName) {
            this.audioRelay = relay;
            this.audioConsumerSocketName = consumerSocketName;
        }

        @Override
        public String audioConsumerSocketName() {
            return audioConsumerSocketName;
        }

        /** Package-visible for stop-path tests: the wired audio relay, or null. */
        AudioHostRelay audioRelayForTest() {
            return audioRelay;
        }

        /**
         * G-06: attaches the launch's GPU gate outcome (ACTIVE / explicit
         * fallback with reason code / flag-off DISABLED). Best-effort wiring,
         * same shape as {@link #attachAudioRelay(AudioHostRelay)}; never null.
         */
        void attachGpuStatus(GpuAccelerationStatus status) {
            this.gpuAccelerationStatus = status == null ? GpuAccelerationStatus.disabled() : status;
        }

        /** G-07 consumption point: the launch's GPU decision (never null). */
        public GpuAccelerationStatus gpuAccelerationStatus() {
            return gpuAccelerationStatus;
        }

        @Override
        public io.github.nyzeep.orchestella.runtime.contract.DisplayControl displayControl() {
            return displayChannel;
        }

        @Override
        public io.github.nyzeep.orchestella.runtime.contract.DisplayChannel displayChannel() {
            return displayChannel;
        }

        /**
         * Ticket 04: the QEMU matrix is projected from the display and forwards
         * this session actually constructed. It is never the software baseline
         * (which would read a live RFB desktop as having no graphics).
         *
         * <p>Ticket 10 boundary: audio playback, clipboard bridging and Android
         * pointer capture are driven by {@code DesktopActivity}/UI, not by this
         * session, so they stay absent here until a session-owned adapter exists.
         */
        @Override
        public FullLinuxContract.CapabilityMatrix capabilityMatrix() {
            return FullLinuxContract.CapabilityMatrix.from(
                    SessionCapabilities.builder(
                                    FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION)
                            .ownership(SessionCapabilities.Ownership.RUNTIME_OWNED)
                            .terminal(true)
                            .bridge(true)
                            .display(displayChannel == null
                                    ? SessionCapabilities.DisplayTransport.NONE
                                    : SessionCapabilities.DisplayTransport.RFB)
                            .serviceForward(!serviceForwards.isEmpty())
                            .portForwarding(portForwardingEngine() != null)
                            .build());
        }

        @Override
        public BridgeClient bridgeClient() {
            return controlLifecycle.bridgeClient();
        }

        @Override
        public boolean recoverControlChannel() {
            return controlLifecycle.recoverControlChannel();
        }

        /**
         * Contract tests hold this monitor to prove that retirement and
         * recovery never require terminal-lock ownership (a caller or the
         * holder's pump may own the monitor while the control protocol runs)
         * and to keep a registered holder's pump alive without entering
         * Android socket code. The control protocol itself never takes it.
         */
        Object terminalMonitorForTest() {
            return terminalLock;
        }

        /**
         * Test seam: install a cached control client directly, reaching the
         * intermediate states the public API cannot produce (a failed
         * transport whose reader has not exited, a client mid-handshake).
         * Delegates to the lifecycle's own seam; never called by production.
         */
        void installControlClientForTest(BridgeClient client) {
            controlLifecycle.installClientForTest(client);
        }

        /** Test seam: attach a secondary PTY hub directly to verify teardown under lock contention. */
        void installSecondaryForTest(TerminalPtyHub hub) {
            synchronized (terminalLock) {
                secondary = hub;
            }
        }

        /**
         * Test seam: the raw cached control client without lazy creation, so
         * tests can assert that a rejected recovery keeps the cache instead of
         * triggering a new connect.
         */
        BridgeClient cachedControlClientForTest() {
            return controlLifecycle.cachedClientForTest();
        }

        private volatile Context networkContext;
        private volatile String launchGuestDns;

        void attachNetworkContext(Context context, String guestDns) {
            this.networkContext = context != null ? context.getApplicationContext() : null;
            this.launchGuestDns = guestDns;
        }

        @Override
        public String networkStatusHint() {
            if (gateway instanceof QemuGateway managed && managed.isRecovering()) {
                return "网络网关已断开，正在重新连接。恢复后请重试网络命令。";
            }
            if (gateway != null && !gateway.isAlive()) {
                return "网络网关已退出。请保存工作并重启实例以恢复联网。";
            }
            String initialDns = this.launchGuestDns;
            Context ctx = this.networkContext;
            if (initialDns != null && ctx != null) {
                String currentDns = NetworkGatewayDaemon.guestDnsFor(ctx);
                if (!initialDns.equals(currentDns)) {
                    return "QEMU 经 gvproxy 联网（宿主网络或 DNS 启动后已变更，若访客解析失败请重启实例刷新）";
                }
            }
            return "QEMU 经 gvproxy 联网（支持完整 TCP/HTTPS 与容器网络）";
        }

        private boolean hasLiveTerminal() {
            PersistentTerminalSessionPool.SessionHolder holder =
                    PersistentTerminalSessionPool.getInstance().getHolder(instanceId);
            return holder != null && holder.rawSession() == this && holder.isAlive();
        }

        @Override
        public void registerClipboardBridge(BridgeControl.Clipboard clipboard) {
            this.clipboardBridge = clipboard;
        }

        @Override
        public BridgeControl.Clipboard clipboardBridge() {
            return this.clipboardBridge;
        }

        @Override
        public boolean markBridgeServing() {
            return controlLifecycle.markBridgeServing();
        }

        private LocalSocket terminal() throws IOException {
            synchronized (terminalLock) {
                if (terminalSocket == null) {
                    terminalSocket = connect(terminalSocketName);
                }
                return terminalSocket;
            }
        }

        private LocalSocket connect(String socketName) throws IOException {
            try {
                return connector.connectTerminal(socketName);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while connecting " + socketName, interrupted);
            }
        }

        private static void closeQuietly(LocalSocket socket) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // channel cleanup is best-effort at teardown
            }
        }
    }

    private static final long INSTANCE_MEMORY_MB = 512;
    private static final String TAG = "OrchestellaQemu";
    /** W1-04: bounded join for the concurrent gateway start on the success path. */
    private static final long GATEWAY_START_JOIN_TIMEOUT_MS = 30_000L;
    /** W1-04: bounded join while stopping a possibly-started gateway after failure. */
    private static final long GATEWAY_CLEANUP_JOIN_TIMEOUT_MS = 10_000L;
    /**
     * Cleanup outcome of the most recent failed launch for an instance. The
     * caller needs it to separate "definitely gone" from "stop unconfirmed"
     * before releasing RUNNING metadata (ADR-0020). Consumed once by
     * {@link #takeLastCleanupResult(String)} and cleared at the next launch.
     */
    private static final java.util.concurrent.ConcurrentMap<String, StopResult> LAST_FAILED_CLEANUP =
            new java.util.concurrent.ConcurrentHashMap<>();

    private final Context context;
    private final java.util.List<io.github.nyzeep.orchestella.runtime.distro.DistroManifest> extraDistroManifests;
    private final java.nio.file.Path instancesDirectoryOverride;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    public QemuInstanceLauncher(Context context) {
        this(context, java.util.List.of(), null);
    }

    /** Isolated QA/benchmark constructor accepting extra pinned manifests (e.g. Alpine 3.22.2) and instance store dir. */
    QemuInstanceLauncher(
            Context context,
            java.util.List<io.github.nyzeep.orchestella.runtime.distro.DistroManifest> extraDistroManifests,
            java.nio.file.Path instancesDirectoryOverride) {
        this.context = context.getApplicationContext();
        this.extraDistroManifests = extraDistroManifests == null
                ? java.util.List.of()
                : java.util.List.copyOf(extraDistroManifests);
        this.instancesDirectoryOverride = instancesDirectoryOverride;
    }

    /**
     * Consumes the cleanup outcome of the last failed launch for this instance,
     * or null when there was no runtime or gateway cleanup to report.
     */
    public static StopResult takeLastCleanupResult(String instanceId) {
        return instanceId == null ? null : LAST_FAILED_CLEANUP.remove(instanceId);
    }

    /** Blocking bootstrap+launch; call on a worker thread. */
    public ExecutionSession launch(InstanceStrategyLauncher.LaunchParameters parameters)
            throws IOException, InterruptedException {
        LAST_FAILED_CLEANUP.remove(parameters.instanceId);
        VmHardwareConfig config = parameters.hardwareConfig != null
                ? parameters.hardwareConfig
                : VmHardwareConfig.defaultConfig();
        LaunchTimeline timeline = LaunchTimeline.open(Paths.get(parameters.runtimeDirectory),
                parameters.instanceId, QemuLaunchEvidence.resolveDistroId(parameters.rootfsFileName, extraDistroManifests),
                config.ramMegabytes(), config.cpuCores(), SystemClock::elapsedRealtimeNanos);
        timeline.mark(LaunchTimeline.Stage.LAUNCH_START);
        // Ticket 27: observation-only stage trace, bound to this launch's real
        // identity; disabled recording changes nothing on this path.
        String launchGeneration = InstanceLaunchGuard.generation(parameters.instanceId);
        LaunchStageObserver stageTrace = StageTraceProvider.observerForLaunch(context,
                parameters.instanceId, launchGeneration,
                "qemu");
        stageTrace.onGate(ProductionStageRecorder.Stage.LAUNCH_REQUESTED);

        RuntimeArtifactManifest manifest;
        try (InputStream in = PackagedAssetStreams.openAsset(context, RuntimeArtifactManifest.SCHEMA_FILE_NAME)) {
            manifest = RuntimeArtifactManifest.parse(in);
        } catch (IOException | RuntimeException | Error failure) {
            // A launch attempt that cannot even read its manifest must still leave
            // one honest record; it never reaches asset verification.
            stageTrace.onFailure(ProductionStageRecorder.Failure.CREATE_FAILED);
            timeline.finish();
            throw failure;
        }

        java.util.function.Consumer<String> degradations = timeline::noteDegradation;
        java.util.List<io.github.nyzeep.orchestella.runtime.distro.DistroManifest> effectiveManifests =
                new java.util.ArrayList<>(
                        io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry.createDefault().listAll());
        effectiveManifests.addAll(extraDistroManifests);
        QemuRuntimeBootstrapper bootstrapper = new QemuRuntimeBootstrapper(manifest,
                name -> {
                    try {
                        return PackagedAssetStreams.openAsset(context, name);
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                },
                name -> {
                    try {
                        return PackagedAssetStreams.openResource(context, name);
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                },
                Paths.get(parameters.runtimeDirectory),
                Paths.get(parameters.distroInputsDirectory),
                effectiveManifests,
                java.nio.file.Files::newInputStream,
                degradations);
        byte[] terminalProgram = GuestTerminalPayload.load(context);
        if (terminalProgram != null) bootstrapper.includeTerminalProgram(terminalProgram);
        else degradations.accept("terminal-pty-unavailable");
        // Consume persisted guest evidence, not an in-memory instance: the caller may
        // hold a stale snapshot, and only the store's current record may unlock the
        // credentials-only path. Missing/ambiguous evidence stays on the full path.
        // W1-04 (R-08): the hit/miss reason is recorded on the timeline so the
        // fast-path and full-path distributions stay distinguishable per launch.
        java.nio.file.Path instancesDir = instancesDirectoryOverride != null
                ? instancesDirectoryOverride
                : context.getFilesDir().toPath().resolve("instances");
        LaunchTimeline.CredentialsOnlyOutcome credentialsOutcome = QemuLaunchEvidence
                .credentialsOnlyOutcome(
                        instancesDir,
                        parameters.instanceId, parameters.rootfsFileName, extraDistroManifests);
        boolean credentialsOnly = credentialsOutcome == LaunchTimeline.CredentialsOnlyOutcome.HIT;
        timeline.markCredentialsOnly(credentialsOutcome);
        Log.i(TAG, "credentials-only-launch outcome=" + credentialsOutcome.name()
                + " fastPath=" + credentialsOnly);
        // Starting gvproxy and staging the guest assets can overlap. The same
        // worker owns failure cleanup until the launcher takes the gateway.
        // A reconnecting TCP client could attach to a different process after a gateway exit.
        // Give each VM launch a fresh endpoint inside the private application directory.
        Path frameSocket = context.getFilesDir().getCanonicalFile().toPath().resolve("net-api")
                .resolve("vm-" + java.util.UUID.randomUUID().toString().substring(0, 16));
        QemuTuning network = QemuTuning.builder().passtUnixSocketPath(frameSocket.toString()).build();
        Context appContext = context.getApplicationContext();
        String gatewayId = parameters.instanceId;
        java.io.File gatewayDirectory = Paths.get(parameters.runtimeDirectory).toFile();
        ExecutorService gatewayExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "qemu-gateway-" + parameters.instanceId);
            thread.setDaemon(true);
            return thread;
        });
        QemuRuntimeBootstrapper.RuntimePaths paths;
        QemuGateway gateway;
        Future<QemuGateway> gatewayFuture = gatewayExecutor.submit(() -> new QemuGateway(
                () -> NetworkGatewayDaemon.start(appContext, gatewayId, gatewayDirectory, frameSocket)));
        boolean assetsReady = false;
        try {
            stageTrace.onGate(ProductionStageRecorder.Stage.INPUTS_BEGIN);
            paths = bootstrapper.bootstrap(parameters.rootfsFileName, parameters.bridgeToken,
                    parameters.guestPassword,
                    Paths.get(parameters.instanceRootVolume),
                    parameters.mirrorConfigFileName,
                    parameters.mirrorConfigFileContent,
                    parameters.firstBootScript,
                    parameters.hostname, parameters.guestUser, parameters.hasSudo, timeline,
                    credentialsOnly);
            stageTrace.onGate(ProductionStageRecorder.Stage.INPUTS_VERIFIED);
            assetsReady = true;
            try {
                gateway = gatewayFuture.get(GATEWAY_START_JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                throw new IOException("gateway-start-unconfirmed-timeout", timeout);
            } catch (ExecutionException failed) {
                if (failed.getCause() instanceof IOException) throw (IOException) failed.getCause();
                throw new IOException("gateway-start-failed", failed.getCause());
            }
        } catch (IOException | InterruptedException | RuntimeException | Error failure) {
            StopResult cleanup = cleanUpGatewayStart(gatewayExecutor, gatewayFuture,
                    GATEWAY_CLEANUP_JOIN_TIMEOUT_MS);
            LAST_FAILED_CLEANUP.put(parameters.instanceId, cleanup);
            stageTrace.onFailure(assetsReady ? ProductionStageRecorder.Failure.READINESS_FAILED
                    : ProductionStageRecorder.Failure.CREATE_FAILED);
            if (cleanup == StopResult.UNCONFIRMED) {
                timeline.markStopUnconfirmed();
                Log.w(TAG, "gateway-cleanup-unconfirmed");
            }
            timeline.finish();
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw failure;
        } finally {
            gatewayExecutor.shutdown();
        }

        String controlSocket = "droidlayer-control-" + parameters.instanceId;
        String terminalSocket = "droidlayer-terminal-" + parameters.instanceId;

        // Rootless network plane: gvproxy bridges the guest onto the host stack (the
        // packaged QEMU has no slirp; passt is blocked by Android SELinux). Guest
        // addressing rides the kernel command line so distros without a DHCP client
        // still come up deterministically.
        timeline.mark(LaunchTimeline.Stage.GATEWAY_READY);
        java.util.concurrent.atomic.AtomicReference<QemuProcessLauncher.ProcessHandle> startingHandle =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<Session> startingSession =
                new java.util.concurrent.atomic.AtomicReference<>();
        return completeLaunch(() -> {
        stageTrace.onGate(ProductionStageRecorder.Stage.RUN_BEGIN);
        // DW-01: materialize the packaged QEMU binary before the GPU gate. The
        // gate now probes that exact binary for the virtio-gpu-gl-device model,
        // so the exec path must be resolved first (NativeExecutableStore.ensure
        // is idempotent; the buildWithPasst call below reuses this path).
        String qemuExecutablePath = NativeExecutableStore.ensure(context, "libdroidlayer_qemu.so");
        // G-06: first production caller of the VirGL lifecycle gate. activate() is
        // best-effort and isolated (never throws); a non-ACTIVE outcome downgrades
        // the spec to the 2D device below with a structured reason code instead of
        // the old silent rebind. DW-01 adds the QEMU device-model probe: a binary
        // without virtio-gpu-gl-device now yields an explicit
        // QEMU_DEVICE_MODEL_UNSUPPORTED fallback instead of a false ACTIVE that
        // QEMU exited 1 on. The probe runs here on the launcher's worker thread
        // and is cached process-wide. Cleanup keeps the pre-G-06 sequencing
        // (exit-watcher finally); the G-05 audio relay wiring further below is
        // untouched by it.
        GpuAccelerationStatus gpuStatus = VirglGpuLifecycle.activate(
                config.gpuAccelerationEnabled(), config.ramMegabytes(), qemuExecutablePath);
        Log.i(TAG, gpuStatus.structuredLogLine());
        String launchGuestDns = NetworkGatewayDaemon.guestDnsFor(context);
        boolean umlFullMigration = QemuLaunchEvidence.isPendingUmlFullMigration(
                instancesDir, parameters.instanceId);
        String guestKernelArgs = "orchestella.guest_ip=" + NetworkGatewayDaemon.GUEST_IP
                + " orchestella.guest_gw=" + NetworkGatewayDaemon.GUEST_GATEWAY
                + " orchestella.guest_mask=" + NetworkGatewayDaemon.GUEST_NETMASK
                + " orchestella.guest_dns=" + launchGuestDns
                + " orchestella.proxy_enabled=0"
                + (umlFullMigration ? " orchestella.uml_migration=1" : "");

        // W1-03/G-00: name the device the gate actually placed on the spec instead of
        // asserting the 2D renderer unconditionally — the structured line above carries
        // the authoritative reason code, so this line must not contradict gpuStatus.
        Log.i(TAG, "Packaged renderer: " + gpuStatus.deviceArg() + "; "
                + (gpuStatus.gpuDeviceActive()
                        ? "VirGL context wired, real-device rendering unverified"
                        : "guest GPU acceleration off or unavailable (reason=" + gpuStatus.reason()
                                + "), using the 2D device"));
        java.nio.file.Path displayDirectory = context.getFilesDir().toPath().resolve("display");
        java.nio.file.Files.createDirectories(displayDirectory);
        String displaySocketPath = displayDirectory.resolve(
                java.util.UUID.nameUUIDFromBytes(parameters.instanceId.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .toString().substring(0, 16) + ".sock").toString();
        // G-05: per-instance audio chardev socket, same UUID derivation as the display socket.
        java.nio.file.Path audioDirectory = context.getFilesDir().toPath().resolve("audio");
        java.nio.file.Files.createDirectories(audioDirectory);
        String audioSocketPath = audioDirectory.resolve(
                java.util.UUID.nameUUIDFromBytes(parameters.instanceId.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .toString().substring(0, 16) + ".sock").toString();

        String[] spec = QemuLaunchSpec.buildWithPasst(
                // DW-01: same materialized binary the GPU gate probed above.
                qemuExecutablePath,
                paths.kernel.toString(),
                paths.initramfs.toString(),
                parameters.instanceRootVolume,
                controlSocket,
                terminalSocket,
                config,
                String.valueOf(NetworkGatewayDaemon.listenPortFor(gatewayId)),
                guestKernelArgs, network);

        // G-06: the GPU decision (not the hardcoded downgrade) owns the gl-device →
        // 2D rebind; with an ACTIVE gate the gl-device arguments pass through.
        String[] sanitizedSpec = QemuLaunchSpec.withDisplayChannel(
                sanitizeSpecForTargetBinary(spec, gpuStatus.gpuDeviceActive()), displaySocketPath);
        String[] audioWiredSpec = QemuLaunchSpec.withAudioChannel(sanitizedSpec, audioSocketPath);
        // A fresh file name prevents a stale reader from attaching to a later launch.
        String privatePtyPath = context.getFilesDir().toPath().resolve("pty-"
                + java.util.UUID.randomUUID().toString().substring(0, 16)).toString();
        String[] wiredSpec = terminalProgram == null ? audioWiredSpec
                : QemuLaunchSpec.withTerminalChannel(audioWiredSpec, privatePtyPath);
        Log.i(TAG, "Launching QEMU process with sanitized arguments");

        QemuProcessLauncher.ProcessFactory factory = currentSpec -> {
            Process process = new ProcessBuilder(currentSpec).redirectErrorStream(true).start();
            Thread logger = new Thread(() -> {
                try (java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(process.getInputStream()))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        Log.d("OrchestellaQemu", line);
                    }
                } catch (IOException ignored) {
                    // The log pump dies with the QEMU process: readLine failing here is the
                    // expected teardown, same as the gvproxy log pump.
                }
            }, "qemu-log-" + parameters.instanceId);
            logger.setDaemon(true);
            logger.start();

            return new QemuProcessLauncher.ProcessHandle() {
                @Override
                public int waitFor() throws InterruptedException {
                    return process.waitFor();
                }

                @Override
                public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
                    return process.waitFor(timeout, unit);
                }

                @Override
                public void destroy() {
                    process.destroy();
                }

                @Override
                public void destroyForcibly() {
                    process.destroyForcibly();
                }

                @Override
                public boolean isAlive() {
                    return process.isAlive();
                }

                @Override
                public long pid() {
                    // android.jar's java.lang.Process does not expose pid(); diagnostics stay optional.
                    return -1L;
                }
            };
        };

        QemuProcessLauncher launcher = new QemuProcessLauncher(factory);
        QemuProcessLauncher.Launched launched = launcher.launch(wiredSpec);
        timeline.mark(LaunchTimeline.Stage.QEMU_STARTED);
        stageTrace.onGate(ProductionStageRecorder.Stage.VM_CREATED);
        QemuProcessLauncher.ProcessHandle handle = launched.handle();
        startingHandle.set(handle);
        Session session = new Session(controlSocket, terminalSocket,
                QemuLaunchSpec.defaultProxySocketName(controlSocket), displaySocketPath,
                parameters.bridgeToken, handle, parameters.instanceId, gateway, timeline,
                stageTrace);
        startingSession.set(session);
        gateway.monitor(handle::isAlive);
        if (terminalProgram != null) session.startSecondaryTransport(privatePtyPath);
        // G-06: carry the launch's GPU gate outcome for the UI layer (G-07 reads it
        // through ExecutionSession). Attach is best-effort and never null.
        session.attachGpuStatus(gpuStatus);
        session.attachNetworkContext(context, launchGuestDns);
        // G-05: the engine assembly layer owns the per-instance abstract audio listener
        // (never the Activity). The relay keeps listening across guest startup and desktop
        // entry transitions; failure stays isolated from the VM launch.
        try {
            String audioGeneration = (launchGeneration != null && !launchGeneration.isBlank())
                    ? launchGeneration
                    : java.util.UUID.randomUUID().toString();
            String consumerSocketName = audioConsumerSocketName(parameters.instanceId, audioGeneration);
            AudioHostRelay audioRelay = AudioHostRelay.forLocalSockets(
                    consumerSocketName, audioSocketPath, parameters.bridgeToken,
                    (event, detail) -> Log.i(TAG, "audio-relay " + event + " " + detail));
            if (audioRelay.isListening()) {
                audioRelay.start();
                session.attachAudioRelay(audioRelay, consumerSocketName);
            } else {
                audioRelay.close();
                Log.w(TAG, "audio-relay-unavailable listener-not-bound");
            }
        } catch (RuntimeException | Error unavailable) {
            Log.w(TAG, "audio-relay-unavailable " + unavailable.getClass().getSimpleName());
        }
        Thread watcher = new Thread(() -> {
            try {
                handle.waitFor();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                VirglJniBridge.cleanup();
                session.confirmRuntimeStopped();
            }
        }, "qemu-exit-" + parameters.instanceId);
        watcher.setDaemon(true);
        watcher.start();
        ExecutionSessionRegistry.register(parameters.instanceId, session,
                createProvisioningRecorder(parameters.instanceId, parameters.rootfsFileName));
        timeline.mark(LaunchTimeline.Stage.SESSION_REGISTERED);
        stageTrace.onGate(ProductionStageRecorder.Stage.RUN_RETURNED);
        return session;
        }, () -> {
            // Record the real terminal reason first: a later stop facts
            // observation on the retired trace is a no-op, and the stop outcome
            // stays authoritative in the LaunchTimeline and supervisor
            // diagnostics.
            stageTrace.onFailure(ProductionStageRecorder.Failure.RUN_FAILED);
            StopResult cleanupResult = cleanupFailedLaunch(
                    startingSession.get(), startingHandle.get(), gateway);
            LAST_FAILED_CLEANUP.put(parameters.instanceId, cleanupResult);
            // G-06: a launch that died after the GPU gate activated must not leak the
            // native context (the exit watcher owning the normal cleanup never ran).
            // Best-effort and isolated from the stop/gateway cleanup above.
            try {
                VirglJniBridge.cleanup();
            } catch (RuntimeException | Error gpuCleanupFailure) {
                Log.w(TAG, "gpu-acceleration-cleanup-failed "
                        + gpuCleanupFailure.getClass().getSimpleName());
            }
            timeline.finish();
        });
    }

    /** Non-secret distro id for telemetry; unknown or ambiguous filenames stay honest. */
    static String resolveDistroId(String rootfsFileName) {
        return QemuLaunchEvidence.resolveDistroId(rootfsFileName);
    }

    static String shortAudioInstanceId(String instanceId) {
        String normalized = normalizeAsciiAlnum(instanceId);
        if (normalized.isEmpty()) {
            return "unknown";
        }
        return normalized.substring(0, Math.min(12, normalized.length()));
    }

    static String audioConsumerSocketPrefix(String instanceId) {
        return "orchestella-audio-" + shortAudioInstanceId(instanceId);
    }

    static String audioConsumerSocketName(String instanceId, String launchGeneration) {
        String prefix = audioConsumerSocketPrefix(instanceId);
        String gen = normalizeAsciiAlnum(launchGeneration);
        if (gen.isEmpty()) {
            return prefix;
        }
        return prefix + "-" + gen.substring(0, Math.min(8, gen.length()));
    }

    private static String normalizeAsciiAlnum(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                sb.append((char) (c + ('a' - 'A')));
            } else if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * Queues cleanup on the gateway worker, behind the start. A timeout limits
     * the caller's wait while the worker retains ownership of any late result.
     */
    static StopResult cleanUpGatewayStart(ExecutorService gatewayWorker,
            Future<? extends RuntimeGateway> start, long timeoutMs) {
        Future<StopResult> cleanup = gatewayWorker.submit(() -> {
            try {
                return cleanupFailedLaunch(null, null, start.get());
            } catch (ExecutionException failed) {
                // The gateway starter handles cleanup before handing back a handle.
                return failed.getCause() instanceof NetworkGatewayDaemon.UnconfirmedStartCleanup
                        ? StopResult.UNCONFIRMED : StopResult.ALREADY_STOPPED;
            }
        });
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return cleanup.get(Math.max(0L, deadline - System.nanoTime()),
                            TimeUnit.NANOSECONDS);
                } catch (InterruptedException retry) {
                    interrupted = true;
                }
            }
        } catch (TimeoutException | ExecutionException unconfirmed) {
            return StopResult.UNCONFIRMED;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /**
     * Failure cleanup shared by launch bootstrap, Session construction and
     * registration. Returns the bounded outcome so the caller can keep RUNNING
     * metadata when the runtime could not be confirmed stopped.
     */
    static StopResult cleanupFailedLaunch(RuntimeOwnedSession session,
            QemuProcessLauncher.ProcessHandle handle, RuntimeGateway gateway) {
        if (session != null) {
            try {
                StopResult result = session.stopRuntime(2000L);
                if (result == StopResult.UNCONFIRMED) {
                    Log.w(TAG, "launch-cleanup-stop-unconfirmed");
                }
                return result;
            } catch (RuntimeException failure) {
                // A throwing stop is not evidence that the process exited.
                Log.w(TAG, "launch-cleanup-stop-failed");
                return StopResult.UNCONFIRMED;
            }
        }
        boolean processStopped;
        try {
            processStopped = stopProcessBounded(handle);
        } catch (RuntimeException failure) {
            processStopped = false;
        }
        boolean gatewayStopped;
        try {
            gatewayStopped = gateway == null || gateway.stop(2000L);
        } catch (RuntimeException failure) {
            gatewayStopped = false;
        }
        if (!processStopped || !gatewayStopped) {
            Log.w(TAG, "launch-cleanup-unconfirmed process=" + processStopped
                    + " gateway=" + gatewayStopped);
            return StopResult.UNCONFIRMED;
        }
        return StopResult.CONFIRMED;
    }

    /** Bounded fallback for a launch that failed before a Session existed. */
    private static boolean stopProcessBounded(QemuProcessLauncher.ProcessHandle handle) {
        if (handle == null) return true;
        try {
            if (!handle.isAlive()) return true;
            handle.destroy();
            if (!handle.waitFor(1000L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                handle.destroyForcibly();
                return handle.waitFor(2000L, java.util.concurrent.TimeUnit.MILLISECONDS)
                        || !handle.isAlive();
            }
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return !handle.isAlive();
        }
    }

    /**
     * Resolves the pinned distro rootfs digest from the catalog by exact file name.
     *
     * <p>Unknown or ambiguous names resolve to {@code null}; the caller must then skip recording
     * rather than guess a digest.
     */
    static String resolveRootfsSha256(String rootfsFileName) {
        return QemuLaunchEvidence.resolveRootfsSha256(rootfsFileName);
    }

    /**
     * Whether the freshly loaded instance record proves provisioning from exactly the
     * catalog's current digest. Any load/parse failure is a conservative false.
     */
    static boolean isProvisionedForInstance(
            java.nio.file.Path instancesDirectory, String instanceId, String rootfsSha256) {
        return QemuLaunchEvidence.isProvisionedForInstance(instancesDirectory, instanceId, rootfsSha256);
    }

    /**
     * Builds the best-effort evidence recorder for one instance.
     *
     * <p>Returns {@code null} when the digest or controller is unavailable, which keeps the
     * instance on the conservative "not provisioned" reading.
     */
    static PersistentTerminalSessionPool.ProvisioningListener provisioningRecorder(
            InstanceLifecycle.Controller controller, String instanceId, String rootfsSha256) {
        return QemuLaunchEvidence.provisioningRecorder(controller, instanceId, rootfsSha256);
    }

    private PersistentTerminalSessionPool.ProvisioningListener createProvisioningRecorder(
            String instanceId, String rootfsFileName) {
        String rootfsSha256 = QemuLaunchEvidence.resolveRootfsSha256(rootfsFileName, extraDistroManifests);
        if (rootfsSha256 == null) {
            Log.w(TAG, "provisioning-evidence-skipped reason=unresolved-rootfs");
            return null;
        }
        try {
            java.nio.file.Path instancesDir = instancesDirectoryOverride != null
                    ? instancesDirectoryOverride
                    : context.getFilesDir().toPath().resolve("instances");
            InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(instancesDir);
            return provisioningRecorder(
                    new InstanceLifecycle.Controller(store, Clock.systemUTC()),
                    instanceId, rootfsSha256);
        } catch (IOException unavailable) {
            Log.w(TAG, "provisioning-evidence-skipped reason=store-unavailable");
            return null;
        }
    }

    interface DisplaySocket extends AutoCloseable {
        void connect() throws IOException;
        InputStream input() throws IOException;
        OutputStream output() throws IOException;
        @Override void close() throws IOException;
    }

    static io.github.nyzeep.orchestella.runtime.contract.display.RfbDisplayChannel.Streams
            openDisplayStreams(DisplaySocket socket, ExecutorService connections, long timeoutMs)
            throws IOException {
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicBoolean closed = new AtomicBoolean();
        Runnable closeOwned = () -> {
            if (closed.compareAndSet(false, true)) {
                try { socket.close(); } catch (IOException ignored) {
                    // Cancellation-path close is best-effort: the closed CAS guarantees exactly
                    // one close, and every caller either rethrows a real connection error or
                    // receives this handle as the Streams close hook, so nothing is hidden.
                }
            }
        };
        java.util.concurrent.Future<?> connection;
        try {
            connection = connections.submit(() -> {
                try {
                    if (cancelled.get()) throw new IOException("display connection cancelled");
                    socket.connect();
                    if (cancelled.get()) throw new IOException("display connection cancelled");
                    return null;
                } catch (IOException | RuntimeException | Error failure) {
                    closeOwned.run();
                    throw failure;
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException unavailable) {
            closeOwned.run();
            throw new IOException("display connection capacity unavailable", unavailable);
        }
        try {
            connection.get(Math.max(1L, Math.min(15_000L, timeoutMs)), java.util.concurrent.TimeUnit.MILLISECONDS);
            return new io.github.nyzeep.orchestella.runtime.contract.display.RfbDisplayChannel.Streams(
                    socket.input(), socket.output(), closeOwned::run);
        } catch (java.util.concurrent.TimeoutException timeout) {
            cancelled.set(true);
            closeOwned.run();
            connection.cancel(true);
            throw new IOException("display connection timed out", timeout);
        } catch (InterruptedException interrupted) {
            cancelled.set(true);
            closeOwned.run();
            connection.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("display connection interrupted", interrupted);
        } catch (java.util.concurrent.ExecutionException failure) {
            closeOwned.run();
            Throwable cause = failure.getCause();
            if (cause instanceof IOException) throw (IOException) cause;
            throw new IOException("display connection failed", cause);
        } catch (IOException | RuntimeException | Error failure) {
            closeOwned.run();
            throw failure;
        }
    }

    interface LaunchOperation<T> {
        T run() throws IOException, InterruptedException;
    }

    static <T> T completeLaunch(LaunchOperation<T> operation, Runnable cleanup)
            throws IOException, InterruptedException {
        try {
            return operation.run();
        } catch (IOException | InterruptedException | RuntimeException | Error failure) {
            try { cleanup.run(); } catch (RuntimeException | Error cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    /**
     * Adapts abstract hypervisor arguments to the physical arm64 QEMU binary packaged in APK:
     * virtio-gpu-gl-device is bound to virtio-gpu-device in this binary build. The passt
     * -netdev/-device pair is no longer stripped: the passt stream backend is the network plane.
     *
     * <p>G-06 compatibility overload: the legacy signature keeps the
     * unconditional downgrade byte-for-byte (golden reference for the no-native
     * lock tests). Production must call the decision-aware overload below.
     */
    static String[] sanitizeSpecForTargetBinary(String[] spec) {
        return sanitizeSpecForTargetBinary(spec, false);
    }

    /**
     * G-06 decision-aware overload: {@code gpuAccelerationActive} is the
     * {@link GpuAccelerationStatus#gpuDeviceActive()} outcome of the launch's GPU
     * gate. {@code true} keeps the {@code virtio-gpu-gl-device} arguments
     * (gate reached ACTIVE); {@code false} reproduces the legacy downgrade for
     * flag-off, native-missing (NATIVE_UNAVAILABLE), device-model-unsupported
     * (QEMU_DEVICE_MODEL_UNSUPPORTED, DW-01) and init-failure (INIT_FAILED)
     * launches byte-for-byte.
     */
    static String[] sanitizeSpecForTargetBinary(String[] spec, boolean gpuAccelerationActive) {
        if (spec == null) {
            return new String[0];
        }
        if (gpuAccelerationActive) {
            return spec.clone();
        }
        java.util.List<String> list = new java.util.ArrayList<>();
        for (int i = 0; i < spec.length; i++) {
            String arg = spec[i];
            if ("virtio-gpu-gl-device".equals(arg)) {
                // In packaged arm64 binary, virgl acceleration is bound to virtio-gpu-device
                list.add("virtio-gpu-device");
                continue;
            }
            list.add(arg);
        }
        return list.toArray(new String[0]);
    }
}
