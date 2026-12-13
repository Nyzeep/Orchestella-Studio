package io.github.nyzeep.orchestella.ui.screens.wizard

import io.github.nyzeep.orchestella.DistroCreatabilityProjection.VerificationState
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import org.junit.Assert.*
import org.junit.Test

class WizardDecisionTest {
    @Test fun admissionIsIndependentFromLocalInputAndResourceFailures() {
        fun tier(strategy: ExecutionStrategy?, seed: VerificationState?, space: Boolean?, verified: Boolean = true) =
            availabilityFor(strategy, verified, seed, space, null).tier
        val uml = ExecutionStrategy.USER_MODE_KERNEL
        val qemu = ExecutionStrategy.SOFTWARE_VIRTUALIZATION
        val ready = VerificationState.VERIFIED_READY
        assertEquals(AvailabilityTier.Unavailable, tier(null, ready, false))
        assertEquals(AvailabilityTier.Unavailable, tier(uml, ready, true, false))
        assertEquals(AvailabilityTier.Unavailable, tier(uml, null, true))
        assertEquals(AvailabilityTier.Unavailable, tier(uml, ready, null))
        assertEquals(AvailabilityTier.Missing, tier(uml, VerificationState.NOT_STAGED, true))
        assertEquals(AvailabilityTier.Missing, tier(qemu, ready, false))
        assertEquals(AvailabilityTier.Compatibility, tier(qemu, ready, true))
        assertEquals(AvailabilityTier.Verified, tier(uml, ready, true))
    }

    @Test fun deploymentReceiptSurvivesRecreationWithoutDispatchingAgain() {
        val first = WizardSubmissionReceipt()
        assertTrue(first.tryAcquire())
        assertFalse(first.tryAcquire())
        val restored = WizardSubmissionReceipt(first.token)
        assertFalse(restored.tryAcquire())
        assertEquals(first.token, restored.token)
    }

    private class MemoryStore : WizardReceiptStore {
        val rows = mutableMapOf<String, String>()
        var failWrite = false
        override fun read(id: String) = rows[id]
        override fun write(id: String, phase: String): Boolean {
            if (failWrite) return false
            rows[id] = phase
            return true
        }
    }

    @Test fun allReplayedControllersShareOneDurableClaim() {
        val db = MemoryStore()
        val admitted = java.util.concurrent.atomic.AtomicInteger()
        val start = java.util.concurrent.CountDownLatch(1)
        val workers = List(5) { Thread {
            start.await()
            if (WizardSubmissionReceipt.reserve("same-draft", db) == ClaimResult.Acquired) admitted.incrementAndGet()
        }.apply { start() } }
        start.countDown()
        workers.forEach { it.join() }
        assertEquals(1, admitted.get())
        assertFalse(WizardSubmissionReceipt.reserve("same-draft", db) == ClaimResult.Acquired)
        assertTrue(WizardSubmissionReceipt.reserve("new-draft", db) == ClaimResult.Acquired)
        assertEquals(setOf("same-draft", "new-draft"), db.rows.keys)
    }

    @Test fun receiptFailureDoesNotDispatchAndConfirmedPreMutationFailureCanRetry() {
        val db = MemoryStore()
        var launches = 0
        fun submit(id: String) {
            if (WizardSubmissionReceipt.reserve(id, db) == ClaimResult.Acquired) launches++
        }
        db.failWrite = true
        submit("io-failed")
        assertEquals(0, launches)
        db.failWrite = false
        submit("io-failed")
        assertEquals(0, launches)
        submit("safe-failure")
        assertEquals(1, launches)
        assertTrue(WizardSubmissionReceipt.finish("safe-failure", db, "safe"))
        submit("safe-failure")
        assertEquals(2, launches)
    }

    @Test fun staleOwnerCannotNavigateOrDetachReplacement() {
        val old = Any()
        val replacement = Any()
        WizardSubmissionReceipt.attach("draft", old)
        WizardSubmissionReceipt.attach("draft", replacement)
        WizardSubmissionReceipt.detach("draft", old)
        assertFalse(WizardSubmissionReceipt.isOwner("draft", old))
        assertTrue(WizardSubmissionReceipt.isOwner("draft", replacement))
        WizardSubmissionReceipt.detach("draft", replacement)
    }

    @Test fun storageRepairFitsActualCommitmentsAndNeverSuggestsAnImpossiblePreset() {
        val model = WizardQualifiedQaFixture.model()
        model.setCustomDiskSizeGb(16)
        val facts = WizardQualifiedQaFixture.facts.copy(availableBytes = 9L shl 30, existingCommittedBytes = 2L shl 30)
        val first = WizardUiState.of(model, facts)
        assertEquals(4, first.storage.recoveryDiskGb)
        val gap = first.storage.gate as StorageGate.InsufficientSpace
        assertEquals(11.0, gap.requiredGb - gap.availableGb, 0.0001)
        model.selectDiskPresetGb(requireNotNull(first.storage.recoveryDiskGb))
        assertEquals(StorageGate.Ready, WizardUiState.of(model, facts).storage.gate)
        assertNull(WizardUiState.of(model, facts.copy(availableBytes = 1L shl 30)).storage.recoveryDiskGb)
    }

    @Test fun aMissingHostFloorCannotBeReplacedByTheEvaluatorsPreviewFloor() {
        val model = WizardQualifiedQaFixture.model()
        val manifest = requireNotNull(io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry.getInstance().get(model.distroId))
        val state = WizardUiState.of(model, WizardQualifiedQaFixture.facts.copy(
            deviceFloor = null, storageKnown = true,
            inputs = mapOf(manifest.rootfsFileName() to VerificationState.VERIFIED_READY),
        ))
        assertEquals(AvailabilityTier.Unavailable, state.availability.tier)
    }
}
