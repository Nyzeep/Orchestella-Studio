package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator;
import java.util.Set;

/**
 * Current repository release-evidence snapshot consumed by {@link ExecutionStrategyAdmissionEvaluator}.
 *
 * <p>Strictly honest and fail-closed per host page-size bucket:
 * <ul>
 *   <li>4 KB host-page bucket ({@code 4096}): Phase 1 (R-00..R-04), 4 KB device matrix,
 *       paired 30-sample cold/warm benchmarks (>80% faster than QEMU, zero timeouts),
 *       ACR-20261123 Option B + 4 KB bucket addendum, fullpkg payload gate, and NOTICE.UML
 *       attribution / corresponding-source closure are all verified green.</li>
 *   <li>16 KB host-page bucket ({@code 16384}): {@code host16kMatrixPassed} remains {@code false}
 *       and {@code 16384} stays absent from {@code verifiedHostPageSizes}, keeping physical 16 KB
 *       devices strictly fail-closed on QEMU until real 16 KB hardware validation closes.</li>
 * </ul>
 */
public final class UmlReleaseEvidenceCatalog {
    public static final String ACR_REFERENCE = "ACR-20261123";

    private UmlReleaseEvidenceCatalog() {}

    /**
     * Returns the current honest release-gate evidence snapshot.
     * Updated only with real, reproducible device and release-gate facts.
     */
    public static ExecutionStrategyAdmissionEvaluator.PromotionEvidence current() {
        ExecutionStrategyAdmissionEvaluator.PairedPerformanceBucket cold4k =
                new ExecutionStrategyAdmissionEvaluator.PairedPerformanceBucket(
                        "device-4k-cold-provisioned",
                        30,
                        2285L,
                        2424L,
                        14380L,
                        14456L,
                        0,
                        0,
                        0);
        ExecutionStrategyAdmissionEvaluator.PairedPerformanceBucket warm4k =
                new ExecutionStrategyAdmissionEvaluator.PairedPerformanceBucket(
                        "device-4k-warm-restart",
                        30,
                        2383L,
                        2543L,
                        14372L,
                        14432L,
                        0,
                        0,
                        0);
        return new ExecutionStrategyAdmissionEvaluator.PromotionEvidence(
                /* phase1SignedOff */ true,
                /* host4kMatrixPassed */ true,
                /* host16kMatrixPassed */ false,
                /* acrApproved */ true,
                /* acrReference */ ACR_REFERENCE,
                /* fullPkgPayloadGatePassed */ true,
                /* noticeAttributionClosed */ true,
                /* verifiedHostPageSizes */ Set.of(4096),
                /* coldProvisioned */ cold4k,
                /* warmBoot */ warm4k);
    }
}
