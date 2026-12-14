package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.capability.AvfPlatformFacts;
import io.github.nyzeep.orchestella.runtime.fastlane.FastLaneException;

/** Isolated acceptance receipts only. No VM name, package path, pairing data or job bytes. */
final class PvmQaDiagnostics {
    private PvmQaDiagnostics() {}

    static void observation(AvfPlatformFacts facts) {
        if (!BuildConfig.IS_ISOLATED_QA_BUILD || facts == null) return;
        log("avf=" + facts.accessState() + " manage=" + facts.managePermission()
                + " custom=" + facts.customPermission() + " protected="
                + (facts.modeFacts() == null ? "UNKNOWN" : facts.modeFacts().protectedVm()));
    }

    static void startFailure(FastLaneException error) {
        if (!BuildConfig.IS_ISOLATED_QA_BUILD) return;
        String code = switch (error.reason()) {
            case FastLaneException.CONFIG_INVALID, FastLaneException.HIDDEN_API_BLOCKED,
                    FastLaneException.PERMISSION_DENIED, FastLaneException.PROTECTED_UNAVAILABLE,
                    FastLaneException.PAYLOAD_VERIFY_FAILED, FastLaneException.VM_CREATE_FAILED,
                    FastLaneException.VSOCK_FAILED, FastLaneException.STOP_UNCONFIRMED -> error.reason();
            default -> "UNKNOWN";
        };
        log("pvm-start=" + code);
    }

    static void handshake() {
        if (BuildConfig.IS_ISOLATED_QA_BUILD) log("pvm-job=AXP1_HANDSHAKE_OK");
    }

    private static void log(String receipt) {
        try {
            android.util.Log.i("OrchestellaAccelerator", receipt);
        } catch (RuntimeException ignored) {
            // Diagnostics must not change a launch, leak a channel or affect pure JVM tests.
        }
    }
}
