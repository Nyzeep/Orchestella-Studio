package io.github.nyzeep.orchestella;

import android.content.Context;
import io.github.nyzeep.orchestella.RuntimeProcessSupervisor.StopResult;
import io.github.nyzeep.orchestella.runtime.capability.AvfCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.BridgeControl;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.runtime.contract.SessionCapabilities;
import io.github.nyzeep.orchestella.runtime.engineavf.AvfEngineException;
import io.github.nyzeep.orchestella.runtime.engineavf.AvfHostFacts;
import io.github.nyzeep.orchestella.runtime.engineavf.AvfLaunchAdmission;
import io.github.nyzeep.orchestella.runtime.engineavf.AvfLaunchSpec;
import io.github.nyzeep.orchestella.runtime.engineavf.AvfLaunchTrace;
import io.github.nyzeep.orchestella.runtime.engineavf.AvfNetworkPlan;
import io.github.nyzeep.orchestella.runtime.engineavf.AvfStopResult;
import io.github.nyzeep.orchestella.runtime.engineavf.AvfVirtualMachineApi;
import io.github.nyzeep.orchestella.runtime.engineavf.AvfVirtualMachineEngine;
import io.github.nyzeep.orchestella.runtime.engineavf.ReflectiveAvfVirtualMachineApi;
import io.github.nyzeep.orchestella.runtime.engineqemu.RuntimeArtifactManifest;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Launches one instance through the AVF execution strategy. The verified
 * runtime assets (kernel Image, embedded-provision initramfs) and the raw
 * root volume are prepared by the exact same bootstrapper the QEMU strategy
 * uses — only the VM assembly differs (ADR-0001 asset interop). The AVF SDK
 * surface is driven reflectively inside {@code runtime:engine-avf}; the
 * session handed to the UX layer is the neutral {@link ExecutionSession}.
 */
public final class AvfInstanceLauncher {
    /** Bounded stop window for close/terminate and failed-registration cleanup. */
    private static final long CLOSE_GRACE_MS = 3000L;
    /** Stable user-facing reason: AVF v1 has no guest vsock-to-TCP relay. */
    static final String SERVICE_FORWARD_UNSUPPORTED =
            "AVF v1 不提供 guest vsock→TCP relay，本地服务转发不可用";
    private static final long TERMINATE_GRACE_MS = 3000L;
    static final long REGISTRATION_CLEANUP_GRACE_MS = 2000L;

    /** One bootstrap invocation, injected so the pre-bootstrap ordering is testable. */
    @FunctionalInterface
    interface BootstrapStep {
        QemuRuntimeBootstrapper.RuntimePaths run() throws IOException;
    }

    /** The admitted plan plus the shared asset paths it was allowed to assemble. */
    static final class PreparedSettings {
        final AvfLaunchAdmission.Plan plan;
        final QemuRuntimeBootstrapper.RuntimePaths paths;

        PreparedSettings(AvfLaunchAdmission.Plan plan, QemuRuntimeBootstrapper.RuntimePaths paths) {
            this.plan = plan;
            this.paths = paths;
        }
    }

    /**
     * Runs admission, then the one shared bootstrap. A rejection throws before
     * the bootstrap lambda is invoked, so the strategy chain can fall back to
     * QEMU without a second assembly and without an AVF side effect.
     */
    static PreparedSettings prepare(InstanceStrategyLauncher.LaunchParameters parameters,
            AvfHostFacts facts, BootstrapStep bootstrap) throws IOException {
        long rootVolumeBytes = -1L;
        try {
            rootVolumeBytes = java.nio.file.Files.size(Paths.get(parameters.instanceRootVolume));
        } catch (IOException | RuntimeException absentOnFirstBoot) {
            // First boot creates the raw volume during bootstrap; admission must
            // not require it to exist yet.
        }
        AvfLaunchAdmission.Result admission =
                AvfLaunchAdmission.evaluate(parameters.hardwareConfig, facts, rootVolumeBytes);
        if (!admission.accepted()) {
            AvfLaunchAdmission.Rejection rejection = admission.rejection();
            throw new AvfEngineException(rejection.reason(),
                    "AVF launch admission rejected field=" + rejection.field()
                            + " detail=" + rejection.detail());
        }
        return new PreparedSettings(admission.plan(), bootstrap.run());
    }

    /** Host facts with an unread mode passed through as UNKNOWN, never as a guess. */
    private static AvfHostFacts hostFacts(Context context) {
        try {
            AvfCapabilityEvaluator.AvfModeFacts modeFacts = AvfHostFactsProbe.probe(context).modeFacts();
            if (modeFacts == null) return AvfHostFacts.unknown();
            return switch (modeFacts.nonProtectedVm()) {
                case SUPPORTED -> AvfHostFacts.supported();
                case UNSUPPORTED -> AvfHostFacts.unsupported();
                case UNKNOWN -> AvfHostFacts.unknown();
            };
        } catch (RuntimeException | LinkageError unreadable) {
            return AvfHostFacts.unknown();
        }
    }

    /** Live AVF session exposing only the strategy-neutral surface. */
    public static class AvfSession implements ExecutionSession, RuntimeOwnedSession {
        private final AvfVirtualMachineEngine.AvfVmSession session;
        private BridgeClient bridgeClient;
        private volatile BridgeControl.Clipboard clipboardBridge;
        private final AtomicBoolean isBridgeServing = new AtomicBoolean(false);
        private final RfbDisplaySession display;
        private final LaunchTimeline timeline;
        /** Observation-only stage trace (ticket 27); no-op when diagnostics are off. */
        private final LaunchStageObserver stageObserver;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private volatile SessionCapabilities capabilities;
        private volatile String shareFailureReason;

        AvfSession(AvfVirtualMachineEngine.AvfVmSession session) { this(session, null, null); }

        /**
         * Test seam: construct with a pre-cached control client so the
         * recovery contract tests can observe the unsupported branch against a
         * non-empty cache without reflection. The unsupported recover/claim
         * behavior itself is unchanged.
         */
        AvfSession(AvfVirtualMachineEngine.AvfVmSession session, BridgeClient seededBridgeClient) {
            this(session, null, null);
            this.bridgeClient = seededBridgeClient;
        }

        AvfSession(AvfVirtualMachineEngine.AvfVmSession session, String token) {
            this(session, token, null);
        }

        AvfSession(AvfVirtualMachineEngine.AvfVmSession session, String token, LaunchTimeline timeline) {
            this(session, token, timeline, null);
        }

        AvfSession(AvfVirtualMachineEngine.AvfVmSession session, String token,
                LaunchTimeline timeline, LaunchStageObserver stageObserver) {
            this.session = session;
            this.timeline = timeline;
            this.stageObserver = stageObserver == null ? new LaunchStageObserver() {} : stageObserver;
            this.display = token == null ? null : new RfbDisplaySession(() -> {
                try {
                    AvfVirtualMachineApi.AvfVsockChannel channel = session.graphicsChannel();
                    return new io.github.nyzeep.orchestella.runtime.contract.display.RfbDisplayChannel.Streams(
                            channel.inputStream(), channel.outputStream(), channel);
                } catch (AvfEngineException failure) { throw new IOException("AVF display transport unavailable", failure); }
            }, token, this::bridgeClient, false, true, 15);
            this.capabilities = SessionCapabilities.builder(
                            FullLinuxContract.ExecutionStrategy.HARDWARE_VIRTUALIZATION)
                    .ownership(SessionCapabilities.Ownership.RUNTIME_OWNED)
                    .terminal(true)
                    .bridge(true)
                    .display(this.display == null
                            ? SessionCapabilities.DisplayTransport.NONE
                            : SessionCapabilities.DisplayTransport.RFB)
                    .hardwareAcceleration(true)
                    .build();
        }

        /** What this launch actually assembled; the only input to its matrix. */
        SessionCapabilities capabilities() {
            return capabilities;
        }

        /** Records a 9p server that is actually serving, or withdraws the claim. */
        void declareSharedDirectory(boolean serving) {
            this.capabilities = capabilities.withSharedDirectory(serving);
        }

        /**
         * Starts the one read-only 9p server for this session. The engine
         * serializes the call, so a retry after an UNCONFIRMED stop cannot
         * create a second server.
         */
        void startShareServer() throws AvfEngineException {
            session.startShareServer();
        }

        boolean isShareServing() {
            return session != null && session.isShareServing();
        }

        /** Typed engine reason when the share could not start; null when it did or was absent. */
        String shareFailureReason() {
            return shareFailureReason;
        }

        void recordShareFailure(String reason) {
            this.shareFailureReason = reason;
        }

        @Override
        public ServiceForward openServiceForward(int guestPort) throws IOException {
            throw new IOException(SERVICE_FORWARD_UNSUPPORTED);
        }

        @Override public io.github.nyzeep.orchestella.runtime.contract.DisplayControl displayControl() { return display; }
        @Override public io.github.nyzeep.orchestella.runtime.contract.DisplayChannel displayChannel() { return display; }
        @Override public boolean connectDisplay(boolean keyboard, boolean unicodeText, boolean pointer) {
            return display != null && display.connect(new io.github.nyzeep.orchestella.runtime.contract.display.RfbDisplayChannel.InputCapabilities(
                    keyboard, unicodeText, pointer));
        }
        @Override public boolean reconnectDisplay(boolean keyboard, boolean unicodeText, boolean pointer) {
            return display != null && display.connect(new io.github.nyzeep.orchestella.runtime.contract.display.RfbDisplayChannel.InputCapabilities(
                    keyboard, unicodeText, pointer), true);
        }
        @Override public String displayStatus() { return display == null ? "AVF 显示未配置" : display.message(); }
        @Override public FullLinuxContract.CapabilityMatrix capabilityMatrix() {
            return FullLinuxContract.CapabilityMatrix.from(capabilities);
        }

        @Override
        public int waitFor() throws InterruptedException {
            return session.waitFor();
        }

        @Override
        public void terminate() throws IOException {
            if (stopRuntime(TERMINATE_GRACE_MS) == StopResult.UNCONFIRMED) {
                throw new IOException("AVF VM stop was not confirmed");
            }
        }

        /**
         * The single owner stop for close, terminate and the session pool.
         * The engine session serializes the platform request, so a repeated
         * call cannot create a second stop owner.
         */
        @Override
        public StopResult stopRuntime(long graceMs) {
            // Ticket 27: the stop intent is a fact of its own. The platform
            // stop is the only source for the VM-stopped fact; the channels
            // close inside the engine is best-effort, so no resources fact is
            // claimed for AVF v1 (no invented completion).
            stageObserver.onGate(ProductionStageRecorder.Stage.STOP_REQUESTED);
            AvfStopResult result = session.stopRuntime(graceMs);
            StopResult mapped = switch (result) {
                case CONFIRMED -> StopResult.CONFIRMED;
                case ALREADY_STOPPED -> StopResult.ALREADY_STOPPED;
                case UNCONFIRMED -> StopResult.UNCONFIRMED;
            };
            if (timeline != null) {
                if (mapped == StopResult.UNCONFIRMED) timeline.markStopUnconfirmed();
                else timeline.markStopConfirmed(mapped);
                timeline.finish();
            }
            // An UNCONFIRMED stop stays retryable, so the trace stays ACTIVE
            // (no invented failure, no fake completion); a later confirmed
            // retry of the same owner still records the facts.
            if (mapped != StopResult.UNCONFIRMED) {
                stageObserver.onStopFact(ProductionStageRecorder.StopFact.OWNED_VM_STOPPED);
                stageObserver.onFinish();
            }
            return mapped;
        }

        @Override
        public boolean isRuntimeAlive() {
            return session.isRuntimeAlive();
        }

        @Override
        public OutputStream terminalInput() throws IOException {
            return terminalChannel().outputStream();
        }

        @Override
        public InputStream terminalOutput() throws IOException {
            return terminalChannel().inputStream();
        }

        @Override
        public OutputStream controlInput() throws IOException {
            return controlChannel().outputStream();
        }

        @Override
        public InputStream controlOutput() throws IOException {
            return controlChannel().inputStream();
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            // close() is an owner stop, not a channel-only teardown (ADR-0021).
            stopRuntime(CLOSE_GRACE_MS);
            if (display != null) display.close();
        }

        @Override
        public synchronized BridgeClient bridgeClient() {
            if (bridgeClient == null) {
                try {
                    bridgeClient = new BridgeClient(controlOutput(), controlInput());
                } catch (IOException e) {
                    return null;
                }
            }
            return bridgeClient;
        }

        @Override
        public boolean recoverControlChannel() {
            // AvfVmSession has no control-only cache invalidation API. Its
            // closeChannels() also closes the live terminal and data channels.
            return false;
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
            return isBridgeServing.compareAndSet(false, true);
        }

        @Override
        public LaunchStageObserver launchStageObserver() {
            return stageObserver;
        }


        private AvfVirtualMachineApi.AvfVsockChannel terminalChannel() throws IOException {
            try {
                return session.terminalChannel();
            } catch (AvfEngineException failure) {
                throw new IOException(
                        "terminal channel unavailable: " + failure.getMessage(), failure);
            }
        }

        private AvfVirtualMachineApi.AvfVsockChannel controlChannel() throws IOException {
            try {
                return session.controlChannel();
            } catch (AvfEngineException failure) {
                throw new IOException(
                        "control channel unavailable: " + failure.getMessage(), failure);
            }
        }
    }

    private final Context context;

    public AvfInstanceLauncher(Context context) {
        this.context = context.getApplicationContext();
    }

    /** Blocking bootstrap+launch; call on a worker thread. */
    public ExecutionSession launch(InstanceStrategyLauncher.LaunchParameters parameters)
            throws IOException {
        // Ticket 27: observation-only stage trace, bound to this launch's real
        // identity; disabled recording changes nothing on this path. An
        // AvfEngineException escaping this method is exactly the strategy
        // chain's fallback trigger, so it records the fallback with its real
        // mapped reason.
        LaunchStageObserver stageTrace = StageTraceProvider.observerForLaunch(context,
                parameters.instanceId, InstanceLaunchGuard.generation(parameters.instanceId),
                "avf");
        stageTrace.onGate(ProductionStageRecorder.Stage.LAUNCH_REQUESTED);
        stageTrace.onGate(ProductionStageRecorder.Stage.PREFLIGHT_BEGIN);
        RuntimeArtifactManifest manifest;
        try (InputStream in = PackagedAssetStreams.openAsset(context, RuntimeArtifactManifest.SCHEMA_FILE_NAME)) {
            manifest = RuntimeArtifactManifest.parse(in);
        } catch (IOException | RuntimeException failure) {
            stageTrace.onFailure(ProductionStageRecorder.Failure.CREATE_FAILED);
            throw failure;
        }
        // The timeline needs the admitted plan, so it only exists after prepare(). Degradations
        // raised by the bootstrap are captured here and replayed into it below.
        java.util.List<String> degradations = new java.util.ArrayList<>();
        java.util.function.Consumer<String> degradationSink = degradations::add;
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
                degradationSink);
        PreparedSettings prepared;
        try {
            prepared = prepare(parameters, hostFacts(context),
                    () -> {
                        stageTrace.onGate(ProductionStageRecorder.Stage.INPUTS_BEGIN);
                        QemuRuntimeBootstrapper.RuntimePaths bootstrapped =
                                bootstrapper.bootstrap(parameters.rootfsFileName,
                                        parameters.bridgeToken, parameters.guestPassword,
                                        Paths.get(parameters.instanceRootVolume),
                                        parameters.mirrorConfigFileName,
                                        parameters.mirrorConfigFileContent,
                                        parameters.firstBootScript,
                                        parameters.hostname, parameters.guestUser,
                                        parameters.hasSudo);
                        stageTrace.onGate(ProductionStageRecorder.Stage.INPUTS_VERIFIED);
                        return bootstrapped;
                    });
            stageTrace.onGate(ProductionStageRecorder.Stage.PREFLIGHT_END);
        } catch (AvfEngineException failure) {
            // Admission or capability rejection: the strategy chain will fall
            // back to QEMU with this exact reason, so the trace records the
            // fallback with its real mapped cause.
            stageTrace.onFallback(mapFailure(failure.reason()));
            throw failure;
        } catch (IOException | RuntimeException failure) {
            // Shared-input failures degrade nothing — they would fail the QEMU
            // path identically — so the trace keeps a real failure, not a
            // fallback.
            stageTrace.onFailure(ProductionStageRecorder.Failure.CREATE_FAILED);
            throw failure;
        }
        QemuRuntimeBootstrapper.RuntimePaths paths = prepared.paths;

        LaunchTimeline timeline = LaunchTimeline.open(Paths.get(parameters.runtimeDirectory),
                parameters.instanceId, "unknown", (int) prepared.plan.memoryMb(),
                prepared.plan.cpuCount(), android.os.SystemClock::elapsedRealtimeNanos);
        timeline.mark(LaunchTimeline.Stage.LAUNCH_START);
        for (String degradation : degradations) {
            timeline.noteDegradation(degradation);
        }
        AvfLaunchTrace trace = stage -> markStage(timeline, stageTrace, stage);

        AvfLaunchSpec.Builder specBuilder = AvfLaunchSpec.builder(
                        parameters.instanceId,
                        paths.kernel.toString(),
                        paths.initramfs.toString(),
                        parameters.instanceRootVolume);
        specBuilder.memoryMb(prepared.plan.memoryMb());
        specBuilder.cpuCount(prepared.plan.cpuCount());
        specBuilder.extraKernelArguments(prepared.plan.extraKernelArguments());
        String dns = NetworkGatewayDaemon.guestDnsFor(context);
        AvfNetworkPlan networkPlan = prepared.plan.networkIntent()
                == AvfLaunchAdmission.NetworkIntent.NONE
                ? AvfNetworkPlan.none(dns)
                : AvfNetworkPlan.nativeTapDhcp(dns, true);
        specBuilder.networkPlan(networkPlan);
        specBuilder.networkSpec(io.github.nyzeep.orchestella.runtime.contract.NetworkContract.OutboundNetworkSpec
                .withDns(dns));
        specBuilder.sharedDirectory(parameters.sharedDirectory);
        AvfLaunchSpec spec = specBuilder.build();

        ReflectiveAvfVirtualMachineApi api = new ReflectiveAvfVirtualMachineApi(
                context, context.getClass().getClassLoader(), AvfHiddenApiExemption::installOnce);
        AvfVirtualMachineEngine engine = new AvfVirtualMachineEngine(api);
        stageTrace.onGate(ProductionStageRecorder.Stage.MANAGER_BEGIN);
        AvfSession session;
        try {
            session = new AvfSession(engine.launch(spec, trace), parameters.bridgeToken,
                    timeline, stageTrace);
        } catch (AvfEngineException failure) {
            stageTrace.onFallback(mapFailure(failure.reason()));
            throw failure;
        }
        startShareIfConfigured(session, parameters.sharedDirectory);
        try {
            ExecutionSessionRegistry.register(parameters.instanceId, session);
        } catch (IOException registrationFailure) {
            cleanupFailedRegistration(session, registrationFailure);
        } catch (RuntimeException registrationFailure) {
            cleanupFailedRegistration(session,
                    new IOException("session registration failed", registrationFailure));
        }
        timeline.mark(LaunchTimeline.Stage.SESSION_REGISTERED);
        return session;
    }

    /** Maps the typed AVF engine reason onto the bounded trace failure vocabulary. */
    static ProductionStageRecorder.Failure mapFailure(String avfReason) {
        if (avfReason == null) return ProductionStageRecorder.Failure.UNKNOWN;
        return switch (avfReason) {
            case AvfEngineException.PERMISSION_DENIED -> ProductionStageRecorder.Failure.PERMISSION_DENIED;
            case AvfEngineException.VM_CREATE_FAILED -> ProductionStageRecorder.Failure.CREATE_FAILED;
            case AvfEngineException.VSOCK_CONNECT_FAILED -> ProductionStageRecorder.Failure.READINESS_FAILED;
            case AvfEngineException.VM_STOP_UNCONFIRMED -> ProductionStageRecorder.Failure.STOP_FAILED;
            case AvfEngineException.HARDWARE_UNSUPPORTED,
                    AvfEngineException.REFLECTION_UNAVAILABLE,
                    AvfEngineException.VM_MANAGER_UNAVAILABLE,
                    AvfEngineException.CONFIG_MISMATCH,
                    AvfEngineException.INVALID_LAUNCH_CONFIG,
                    AvfEngineException.NETWORK_BACKEND_UNAVAILABLE ->
                    ProductionStageRecorder.Failure.API_BLOCKED;
            default -> ProductionStageRecorder.Failure.UNKNOWN;
        };
    }

    /**
     * Starts the 9p data plane only when a share is configured, and never fails
     * the launch because of it: terminal/display stay usable and the user sees
     * "共享不可用" with a typed reason instead of a dead VM.
     */
    static void startShareIfConfigured(AvfSession session,
            io.github.nyzeep.orchestella.runtime.contract.SharedDirectoryContract.SharedDirectorySpec share) {
        if (share == null) {
            return;
        }
        try {
            session.startShareServer();
            session.declareSharedDirectory(true);
        } catch (AvfEngineException failure) {
            session.declareSharedDirectory(false);
            session.recordShareFailure(failure.reason());
        } catch (RuntimeException failure) {
            // A malformed export path or a local filesystem failure is still a
            // share-only degradation, never a dead terminal/display launch.
            session.declareSharedDirectory(false);
            session.recordShareFailure(AvfEngineException.INVALID_LAUNCH_CONFIG);
        }
    }

    /**
     * Stops a VM whose session could not be registered and fails the launch.
     * A confirmed stop is reported as a clean launch failure; an UNCONFIRMED
     * stop keeps its own diagnostic so callers never mistake a possibly-live
     * VM for an orphan-free failure.
     */
    static void cleanupFailedRegistration(RuntimeOwnedSession session, IOException failure)
            throws IOException {
        LaunchStageObserver trace = session.launchStageObserver();
        if (trace != null) {
            // The launch itself failed; record the real terminal reason before
            // the owner stop retires the trace (the stop outcome stays
            // authoritative in the LaunchTimeline). The bounded trace
            // vocabulary has no registration code, so the honest
            // classification stays UNKNOWN rather than inventing a precise one.
            trace.onFailure(ProductionStageRecorder.Failure.UNKNOWN);
        }
        StopResult result;
        try {
            result = session.stopRuntime(REGISTRATION_CLEANUP_GRACE_MS);
        } catch (RuntimeException stopFailure) {
            failure.addSuppressed(stopFailure);
            result = StopResult.UNCONFIRMED;
        }
        if (result == StopResult.UNCONFIRMED) {
            throw new IOException(
                    "session registration failed; AVF VM stop unconfirmed", failure);
        }
        throw new IOException(
                "session registration failed; AVF VM stop confirmed", failure);
    }

    /** Maps engine lifecycle stages onto the App's append-only launch record. */
    private static void markStage(LaunchTimeline timeline, LaunchStageObserver stageTrace,
            AvfLaunchTrace.Stage stage) {
        switch (stage) {
            case LAUNCH_REQUESTED -> timeline.mark(LaunchTimeline.Stage.LAUNCH_START);
            case VM_CREATED -> {
                timeline.mark(LaunchTimeline.Stage.VM_CREATED);
                if (stageTrace != null) {
                    stageTrace.onGate(ProductionStageRecorder.Stage.VM_CREATED);
                }
            }
            case RUN_RETURNED -> {
                timeline.mark(LaunchTimeline.Stage.RUN_RETURNED);
                if (stageTrace != null) {
                    stageTrace.onGate(ProductionStageRecorder.Stage.RUN_RETURNED);
                }
            }
            case STOP_REQUESTED -> timeline.mark(LaunchTimeline.Stage.STOP_REQUESTED);
            case STOP_CONFIRMED -> { /* recorded with its typed result by stopRuntime */ }
            case STOP_UNCONFIRMED -> { /* recorded with its typed result by stopRuntime */ }
            case EXIT_OBSERVED -> timeline.mark(LaunchTimeline.Stage.EXIT_OBSERVED);
        }
    }
}
