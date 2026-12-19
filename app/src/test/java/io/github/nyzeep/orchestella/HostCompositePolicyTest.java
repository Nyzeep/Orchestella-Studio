package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Pure-JVM tests for {@link HostCompositePolicy} 3-tier selection and runtime downgrade. */
public final class HostCompositePolicyTest {

    @Test
    public void selectsTier1WhenAllCompositePreconditionsHold() {
        HostCompositePolicy.Decision decision =
                HostCompositePolicy.selectInitialTier(
                        new HostCompositePolicy.SelectionInputs(
                                true, true, true, true, true, true));
        assertEquals(
                HostCompositePolicy.PresentationTier.HOST_COMPOSITE_ACTIVE, decision.tier());
        assertEquals(
                HostCompositePolicy.ReasonCode.HOST_COMPOSITE_ACTIVE, decision.reasonCode());
    }

    @Test
    public void selectsDeterministicTier2OrTier3WhenCompositePreconditionsFail() {
        HostCompositePolicy.Decision noEglToShm =
                HostCompositePolicy.selectInitialTier(
                        new HostCompositePolicy.SelectionInputs(
                                true, false, true, true, true, true));
        assertEquals(HostCompositePolicy.PresentationTier.FALLBACK_SHM, noEglToShm.tier());
        assertEquals(
                HostCompositePolicy.ReasonCode.HOST_COMPOSITE_EGL_UNSUPPORTED,
                noEglToShm.reasonCode());

        HostCompositePolicy.Decision noAuthToZrle =
                HostCompositePolicy.selectInitialTier(
                        new HostCompositePolicy.SelectionInputs(
                                true, true, true, false, false, false));
        assertEquals(HostCompositePolicy.PresentationTier.FALLBACK_ZRLE, noAuthToZrle.tier());
        assertEquals(
                HostCompositePolicy.ReasonCode.HOST_COMPOSITE_SOCKET_UNAUTHENTICATED,
                noAuthToZrle.reasonCode());

        HostCompositePolicy.Decision disabledToShm =
                HostCompositePolicy.selectInitialTier(
                        new HostCompositePolicy.SelectionInputs(
                                false, true, true, true, true, true));
        assertEquals(HostCompositePolicy.PresentationTier.FALLBACK_SHM, disabledToShm.tier());
        assertEquals(HostCompositePolicy.ReasonCode.SHM_ACTIVE, disabledToShm.reasonCode());
    }

    @Test
    public void runtimeDowngradePreservesDiagnosticsAndCascadesCleanly() {
        HostCompositePolicy.SessionState state =
                new HostCompositePolicy.SessionState(
                        HostCompositePolicy.selectInitialTier(
                                new HostCompositePolicy.SelectionInputs(
                                        true, true, true, true, true, true)));

        HostCompositePolicy.Decision afterAhbFail =
                state.downgrade(
                        HostCompositePolicy.ReasonCode.HOST_COMPOSITE_AHB_ALLOC_FAILED,
                        true,
                        true);
        assertEquals(HostCompositePolicy.PresentationTier.FALLBACK_SHM, afterAhbFail.tier());
        assertEquals(
                HostCompositePolicy.ReasonCode.HOST_COMPOSITE_AHB_ALLOC_FAILED,
                afterAhbFail.reasonCode());
        assertEquals(1, state.downgradeCount());
        assertEquals(
                HostCompositePolicy.ReasonCode.HOST_COMPOSITE_AHB_ALLOC_FAILED,
                state.lastFailureReason());

        HostCompositePolicy.Decision afterShmFail =
                state.downgrade(HostCompositePolicy.ReasonCode.SHM_UNAVAILABLE, true, false);
        assertEquals(HostCompositePolicy.PresentationTier.FALLBACK_ZRLE, afterShmFail.tier());
        assertEquals(HostCompositePolicy.ReasonCode.ZRLE_FALLBACK, afterShmFail.reasonCode());
        assertEquals(2, state.downgradeCount());
        assertTrue(afterShmFail.diagnosticDetail().contains("ZRLE"));
    }
}
