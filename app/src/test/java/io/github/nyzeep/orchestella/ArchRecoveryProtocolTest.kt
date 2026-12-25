package io.github.nyzeep.orchestella

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchRecoveryProtocolTest {
    private val instId = "393afc86-6632-446d-b54b-31937c5b39b3"
    private val gen = "gen-1"
    private val token = "a".repeat(32)
    private val opId = "11".repeat(16)
    private val ready = "login...\r\nOE_ARCH_REC:READY\r\n"

    private fun inspectBlock(lines: List<String>, rc: Int = 0): String =
        buildString {
            append("OE_ARCH_REC:BEGIN\r\n")
            for (l in lines) append("OE_ARCH_REC:KV ").append(l).append("\r\n")
            append("OE_ARCH_REC:END ").append(rc).append("\r\n")
        }

    private fun actionBlock(lines: List<String>, rc: Int = 0): String =
        buildString {
            append("OE_ARCH_REC:ACT_BEGIN\r\n")
            for (l in lines) append("OE_ARCH_REC:AKV ").append(l).append("\r\n")
            append("OE_ARCH_REC:ACT_END ").append(rc).append("\r\n")
        }

    @Test fun classifiesDownloadResumableIncludingVerifiedAbruptExit() {
        val wire = ByteArrayOutputStream()
        val reply = ready + inspectBlock(
            listOf(
                "SCRIPT_PRESENT=1",
                "STATE_FILE_PRESENT=1",
                "HOST_DF_AVAIL_KIB=9500000",
                "PLAN_LINE_COUNT=100",
                "META_RUN_TOKEN=$token",
                "META_MODE=https",
                "META_CACHE_DIGEST=none",
                "STATE_VALID=1",
                "OPERATION_ID=$opId",
                "UPGRADE_STATE_STAGE=DOWNLOAD",
                "UPGRADE_PHASE_CLASS=download",
                "INSTALL_STARTED=0",
                "INSTALL_EVER_STARTED=0",
                "INSTALL_COMPLETED=0",
                "DB_LOCK_PRESENT=0",
                "FAILURE_REASON=NONE",
                "ABRUPT_EXIT_VERIFIED=1",
                "INFERRED_FAILURE_REASON=ABRUPT_PROCESS_EXIT",
                "RETRY_SAFE=1",
                "RECOVERY_ACTION=RETRY_DOWNLOAD",
                "REMAINING_WORK=resume download safely",
                "VERIFIED_PACKAGES=0",
                "CACHED_PACKAGE_COUNT=12",
                "PLANNED_CACHED_PACKAGES=10",
                "PARTIAL_FILE_COUNT=2",
                "BACKUP_READY=0",
                "BACKUP_KIND=none",
            ),
        )
        val snap = ArchRecoveryProtocol.exchange(
            reply.byteInputStream(), wire, instId, gen, "inspect", null,
        ) { true }
        assertEquals(ArchRecoveryProtocol.Category.DOWNLOAD_RESUMABLE, snap.category)
        assertTrue(snap.qaOnly)
        assertTrue(snap.abruptExitVerified)
        assertEquals("ABRUPT_PROCESS_EXIT", snap.inferredFailureReason)
        assertEquals(100, snap.plannedPackages)
        assertEquals(10, snap.plannedCachedPackages)
        assertEquals(2, snap.partialFiles)
        assertEquals(9500000L, snap.freeSpaceKib)
        assertEquals(listOf("cleanup", "resume"), snap.allowedActions)
        assertNull(snap.refusalReason)
        assertTrue(wire.toString().contains("recover plan"))
        assertFalse(wire.toString().contains("recover execute"))
        assertFalse(wire.toString().contains("recover cleanup"))
    }

    @Test fun cleanupActionIsReversibleAndPreservesDownloadResumableState() {
        val preLines = listOf(
            "SCRIPT_PRESENT=1", "STATE_FILE_PRESENT=1", "PLAN_LINE_COUNT=100",
            "META_RUN_TOKEN=$token", "META_MODE=https", "META_CACHE_DIGEST=none",
            "STATE_VALID=1", "OPERATION_ID=$opId", "UPGRADE_STATE_STAGE=FAILED",
            "UPGRADE_PHASE_CLASS=download", "INSTALL_STARTED=0", "INSTALL_EVER_STARTED=0",
            "INSTALL_COMPLETED=0", "DB_LOCK_PRESENT=0", "FAILURE_REASON=DOWNLOAD_INTERRUPTED",
            "RETRY_SAFE=1", "PARTIAL_FILE_COUNT=4", "PLANNED_CACHED_PACKAGES=11", "BACKUP_READY=0",
        )
        val postLines = listOf(
            "SCRIPT_PRESENT=1", "STATE_FILE_PRESENT=1", "PLAN_LINE_COUNT=100",
            "META_RUN_TOKEN=$token", "META_MODE=https", "META_CACHE_DIGEST=none",
            "STATE_VALID=1", "OPERATION_ID=$opId", "UPGRADE_STATE_STAGE=FAILED",
            "UPGRADE_PHASE_CLASS=download", "INSTALL_STARTED=0", "INSTALL_EVER_STARTED=0",
            "INSTALL_COMPLETED=0", "DB_LOCK_PRESENT=0", "FAILURE_REASON=DOWNLOAD_INTERRUPTED",
            "RETRY_SAFE=1", "PARTIAL_FILE_COUNT=0", "PLANNED_CACHED_PACKAGES=11", "BACKUP_READY=0",
        )
        val wire = ByteArrayOutputStream()
        val fullReply = ready + inspectBlock(preLines) + actionBlock(
            listOf("CLEANED_PART_FILES=4", "PRESERVED_CACHE_PACKAGES=11"),
            rc = 0,
        ) + inspectBlock(postLines)
        val snap = ArchRecoveryProtocol.exchange(
            fullReply.byteInputStream(), wire, instId, gen, "cleanup", opId,
        ) { true }
        assertTrue(wire.toString().contains("recover cleanup"))
        assertFalse(wire.toString().contains("recover execute"))
        assertEquals(true, snap.lastActionSucceeded)
        assertEquals(ArchRecoveryProtocol.Category.DOWNLOAD_RESUMABLE, snap.category)
        assertEquals(0, snap.partialFiles)
        assertEquals(11, snap.plannedCachedPackages)
        assertEquals(listOf("resume"), snap.allowedActions)
        assertTrue(snap.lastActionSummary!!.contains("仅清理了 4 个残片文件"))
        assertTrue(snap.lastActionSummary!!.contains("保留 11 个完整缓存包"))
    }

    @Test fun classifiesInstallStartedDbLockCompletedAndUnsupported() {
        // 1. Install started with backup -> BACKUP_RESTORABLE, NEVER allows resume/cleanup
        val installWithBackup = ArchRecoveryProtocol.classifySnapshot(
            instId, gen, 0,
            mapOf(
                "SCRIPT_PRESENT" to "1",
                "STATE_FILE_PRESENT" to "1",
                "STATE_VALID" to "1",
                "OPERATION_ID" to opId,
                "UPGRADE_STATE_STAGE" to "INSTALL_UPGRADE",
                "UPGRADE_PHASE_CLASS" to "transaction",
                "INSTALL_STARTED" to "1",
                "INSTALL_EVER_STARTED" to "1",
                "INSTALL_COMPLETED" to "0",
                "DB_LOCK_PRESENT" to "0",
                "FAILURE_REASON" to "INTERRUPTED_TRANSACTION",
                "RETRY_SAFE" to "0",
                "BACKUP_READY" to "1",
                "BACKUP_KIND" to "config_and_metadata",
            ),
            null, null, null,
        )
        assertEquals(ArchRecoveryProtocol.Category.BACKUP_RESTORABLE, installWithBackup.category)
        assertEquals(listOf("verify_backup"), installWithBackup.allowedActions)
        assertNotNull(installWithBackup.refusalReason)

        // 2. db.lck present -> INSTALL_STATE_UNKNOWN, refuses resume/cleanup
        val locked = ArchRecoveryProtocol.classifySnapshot(
            instId, gen, 0,
            mapOf(
                "SCRIPT_PRESENT" to "1",
                "STATE_FILE_PRESENT" to "1",
                "STATE_VALID" to "1",
                "OPERATION_ID" to opId,
                "UPGRADE_STATE_STAGE" to "FAILED",
                "UPGRADE_PHASE_CLASS" to "download",
                "INSTALL_STARTED" to "0",
                "DB_LOCK_PRESENT" to "1",
                "FAILURE_REASON" to "DB_LOCK_ACTIVE",
                "RETRY_SAFE" to "0",
                "BACKUP_READY" to "0",
            ),
            null, null, null,
        )
        assertEquals(ArchRecoveryProtocol.Category.INSTALL_STATE_UNKNOWN, locked.category)
        assertTrue(locked.allowedActions.isEmpty())
        assertTrue(locked.refusalReason!!.contains("db.lck"))

        // 3. FINALIZED -> COMPLETED
        val done = ArchRecoveryProtocol.classifySnapshot(
            instId, gen, 0,
            mapOf(
                "SCRIPT_PRESENT" to "1",
                "STATE_FILE_PRESENT" to "1",
                "STATE_VALID" to "1",
                "OPERATION_ID" to opId,
                "UPGRADE_STATE_STAGE" to "FINALIZED",
                "UPGRADE_PHASE_CLASS" to "done",
                "INSTALL_STARTED" to "0",
                "INSTALL_EVER_STARTED" to "1",
                "INSTALL_COMPLETED" to "1",
                "DB_LOCK_PRESENT" to "0",
                "FAILURE_REASON" to "NONE",
                "RETRY_SAFE" to "0",
                "VERIFIED_PACKAGES" to "100",
                "BACKUP_READY" to "1",
                "BACKUP_KIND" to "config_and_metadata",
            ),
            null, null, null,
        )
        assertEquals(ArchRecoveryProtocol.Category.COMPLETED, done.category)
        assertEquals(listOf("verify_backup"), done.allowedActions)

        // 4. Script missing -> UNSUPPORTED
        val missing = ArchRecoveryProtocol.classifySnapshot(
            instId, gen, 0, mapOf("SCRIPT_PRESENT" to "0"), null, null, null,
        )
        assertEquals(ArchRecoveryProtocol.Category.UNSUPPORTED, missing.category)
        assertTrue(missing.allowedActions.isEmpty())
    }

    @Test fun resumeRevalidatesOpIdBeforeMutatingAndReportsRealReuseSummary() {
        val preLines = listOf(
            "SCRIPT_PRESENT=1", "STATE_FILE_PRESENT=1", "PLAN_LINE_COUNT=100",
            "META_RUN_TOKEN=$token", "META_MODE=https", "META_CACHE_DIGEST=none",
            "STATE_VALID=1", "OPERATION_ID=$opId", "UPGRADE_STATE_STAGE=FAILED",
            "UPGRADE_PHASE_CLASS=download", "INSTALL_STARTED=0", "INSTALL_EVER_STARTED=0",
            "INSTALL_COMPLETED=0", "DB_LOCK_PRESENT=0", "FAILURE_REASON=PROCESS_KILLED",
            "RETRY_SAFE=1", "PARTIAL_FILE_COUNT=3", "PLANNED_CACHED_PACKAGES=15", "BACKUP_READY=0",
        )
        // Stale operationId must be rejected BEFORE sending recover execute.
        val staleWire = ByteArrayOutputStream()
        val staleSnap = ArchRecoveryProtocol.exchange(
            (ready + inspectBlock(preLines)).byteInputStream(),
            staleWire, instId, gen, "resume", "22".repeat(16),
        ) { true }
        assertEquals(false, staleSnap.lastActionSucceeded)
        assertFalse(staleWire.toString().contains("recover execute"))

        // Matching operationId executes real `recover execute` and re-reads FINALIZED state.
        val postLines = listOf(
            "SCRIPT_PRESENT=1", "STATE_FILE_PRESENT=1", "PLAN_LINE_COUNT=100",
            "META_RUN_TOKEN=$token", "META_MODE=https", "META_CACHE_DIGEST=none",
            "STATE_VALID=1", "OPERATION_ID=$opId", "UPGRADE_STATE_STAGE=FINALIZED",
            "UPGRADE_PHASE_CLASS=done", "INSTALL_STARTED=0", "INSTALL_EVER_STARTED=1",
            "INSTALL_COMPLETED=1", "DB_LOCK_PRESENT=0", "FAILURE_REASON=NONE",
            "RETRY_SAFE=0", "VERIFIED_PACKAGES=100", "BACKUP_READY=1", "BACKUP_KIND=config_and_metadata",
        )
        val okWire = ByteArrayOutputStream()
        val fullReply = ready + inspectBlock(preLines) + actionBlock(
            listOf(
                "DOWNLOAD_REUSED_CACHED_PACKAGES=15",
                "DOWNLOAD_ADDED_PACKAGES=85",
                "VERIFIED_PACKAGES=100",
            ),
            rc = 0,
        ) + inspectBlock(postLines)
        val okSnap = ArchRecoveryProtocol.exchange(
            fullReply.byteInputStream(), okWire, instId, gen, "resume", opId,
        ) { true }
        assertTrue(okWire.toString().contains("recover execute"))
        assertEquals(true, okSnap.lastActionSucceeded)
        assertEquals(ArchRecoveryProtocol.Category.COMPLETED, okSnap.category)
        assertTrue(okSnap.lastActionSummary!!.contains("复用完整包 15 个"))
        assertTrue(okSnap.lastActionSummary!!.contains("新下载 85 个"))
    }

    @Test fun invalidActionOrOpIdIsRejectedBeforeWritingToPty() {
        val wire = ByteArrayOutputStream()
        assertThrows(IllegalArgumentException::class.java) {
            ArchRecoveryProtocol.exchange("".byteInputStream(), wire, instId, gen, "rm_lock", null) { true }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ArchRecoveryProtocol.exchange("".byteInputStream(), wire, instId, gen, "resume", "bad;id") { true }
        }
        assertEquals(0, wire.size())
    }
}
