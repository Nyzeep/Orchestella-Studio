package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.fastlane.FastLaneSession;
import io.github.nyzeep.orchestella.runtime.fastlane.FastLaneStopResult;
import io.github.nyzeep.orchestella.runtime.fastlane.distcc.Axp1DistccChannelFactory;
import io.github.nyzeep.orchestella.runtime.fastlane.distcc.axp1.Axp1Capabilities;
import io.github.nyzeep.orchestella.runtime.fastlane.distcc.axp1.Axp1Limits;
import io.github.nyzeep.orchestella.runtime.instance.duallane.LaneId;
import io.github.nyzeep.orchestella.runtime.instance.duallane.LaneRuntime;
import io.github.nyzeep.orchestella.runtime.instance.duallane.LaneStopOutcome;
import java.util.Objects;

/**
 * Accelerator lane adapter. FastLaneSession remains the one owner stop for a
 * protected Fast Lane handle; no Microdroid handle enters
 * RuntimeProcessSupervisor.
 */
public final class ProtectedLaneRuntime implements LaneRuntime {
    private final FastLaneSession session;

    private final Axp1DistccChannelFactory compiler;

    public ProtectedLaneRuntime(FastLaneSession session) {
        this(session, null, "");
    }

    ProtectedLaneRuntime(FastLaneSession session, String pairingMarker, String triple) {
        this.session = Objects.requireNonNull(session, "session");
        // Same frame/window envelope as the device-validated AXP1 bridge.
        int frame = 1 << 20;
        compiler = pairingMarker == null ? null : new Axp1DistccChannelFactory(
                () -> session.openChannel(session.spec().distccPort()), pairingMarker,
                Axp1Capabilities.builder().distcc(true).compilerTriple(triple).maxFrame(frame).build(),
                triple, new Axp1Limits(3_000L, 4 * frame, frame));
    }

    // Borrow only the already-accounted session. A second worker pool would
    // double-spend the single accelerator reservation. Each job opens its own
    // stream; the session closes all outstanding streams on stop.
    FabricOrchestrator.FaceWorker compileWorker(DualLaneCoordinator owner) {
        if (compiler == null) return null;
        return (face, width, item) -> {
            if (face != FabricWidthDecision.Face.HOST_NATIVE || width != 1
                    || !owner.awaitAcceleratorReady(AcceleratorLaunchDispatcher.PAYLOAD_READY_TIMEOUT_MS)) {
                throw new FabricOrchestrator.FaceException("PVM_NOT_READY");
            }
            try {
                UmlChannels.pumpDistcc(() -> {
                    var verified = compiler.open();
                    PvmQaDiagnostics.handshake();
                    return verified;
                }, item);
            } catch (UmlChannel.UmlChannelException failure) {
                throw new FabricOrchestrator.FaceException("PVM_CHANNEL_FAILED", failure);
            }
        };
    }

    @Override
    public LaneId laneId() {
        return LaneId.ACCEL;
    }

    @Override
    public boolean isAlive() {
        return session.isAlive();
    }

    @Override
    public boolean isReady() {
        return session.payloadReady();
    }

    @Override
    public LaneStopOutcome stop(long graceMs) {
        FastLaneStopResult result = session.stopRuntime(graceMs);
        return switch (result) {
            case CONFIRMED -> LaneStopOutcome.CONFIRMED;
            case ALREADY_STOPPED -> LaneStopOutcome.ALREADY_STOPPED;
            case UNCONFIRMED -> LaneStopOutcome.UNCONFIRMED;
        };
    }
}
