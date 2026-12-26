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

    @Test fun distinguishesLiveRunnerFromOrphanLockAndLostInstall() {
        val fields = mapOf(
            "STATE_VALID" to "1", "OPERATION_ID" to opId, "DB_LOCK_PRESENT" to "1",
            "UPGRADE_STATE_STAGE" to "INSTALL_UPGRADE", "UPGRADE_PHASE_CLASS" to "transaction",
            "INSTALL_STARTED" to "1", "INSTALL_EVER_STARTED" to "1", "INSTALL_COMPLETED" to "0",
            "RETRY_SAFE" to "0", "RUNNER_STATUS" to "ACTIVE", "PACMAN_ACTIVE" to "1",
            "BACKUP_READY" to "1", "BACKUP_KIND" to "config_and_metadata",
            "FAILURE_REASON" to "UPGRADE_PROCESS_ACTIVE",
        )
        fun inspect(change: Map<String, String>) = ArchRecoveryProtocol.classifySnapshot(
            instId, gen, 1, fields + change, null, null, null,
        )
        val active = inspect(emptyMap())
        assertEquals("RUNNING", active.category.name)
        assertTrue(active.inFlight)
        assertFalse(active.cancellable)
        assertTrue(active.allowedActions.isEmpty())
        val download = inspect(mapOf(
            "UPGRADE_STATE_STAGE" to "SYNC", "UPGRADE_PHASE_CLASS" to "download",
            "INSTALL_STARTED" to "0", "INSTALL_EVER_STARTED" to "0",
        ))
        assertTrue(download.inFlight)
        assertFalse(download.cancellable)
        assertTrue(download.allowedActions.isEmpty())
        val orphan = inspect(mapOf(
            "RUNNER_STATUS" to "STALE", "PACMAN_ACTIVE" to "0", "FAILURE_REASON" to "DB_LOCK_ACTIVE",
        ))
        assertFalse(orphan.inFlight)
        assertTrue(orphan.refusalReason!!.contains("失联"))
        assertTrue(orphan.allowedActions.isEmpty())
        val ambiguous = inspect(mapOf("RUNNER_STATUS" to "UNVERIFIED", "DB_LOCK_PRESENT" to "0"))
        assertFalse(ambiguous.inFlight)
        assertTrue(ambiguous.allowedActions.isEmpty())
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

    @Test fun previouslyAllowedDownloadCannotAuthorizeAnInstallStageOrAnInsufficientDisk() {
        val fields = mapOf(
            "STATE_VALID" to "1", "OPERATION_ID" to opId, "UPGRADE_STATE_STAGE" to "DOWNLOAD",
            "UPGRADE_PHASE_CLASS" to "download", "DB_LOCK_PRESENT" to "0", "RETRY_SAFE" to "1",
            "INSTALL_STARTED" to "0", "INSTALL_EVER_STARTED" to "0", "INSTALL_COMPLETED" to "0",
            "FAILURE_REASON" to "DOWNLOAD_INTERRUPTED", "PARTIAL_FILE_COUNT" to "3",
        )
        for (change in listOf(
            mapOf("UPGRADE_STATE_STAGE" to "INSTALL_UPGRADE"),
            mapOf("UPGRADE_STATE_STAGE" to "INSTALL_PROBE"),
            mapOf("UPGRADE_STATE_STAGE" to "FINALIZED"),
            mapOf("FREE_SPACE_AVAILABLE_KIB" to "25", "FREE_SPACE_REQUIRED_KIB" to "26"),
            mapOf("RECOVERY_ACTION" to "REFRESH_AND_REPLAN"),
            mapOf("RECOVERY_ACTION" to "CHECK_MIRROR_OR_TLS"),
        )) {
            val snap = ArchRecoveryProtocol.classifySnapshot(instId, gen, 0, fields + change, null, null, null)
            assertTrue(change.toString(), snap.allowedActions.isEmpty())
        }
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
            listOf("CLEANED_PART_FILES=4", "PRESERVED_CACHE_PACKAGES=11", "OPERATION_ID=$opId",
                "RECOVERY_RESULT=CLEANUP_ONLY_OK", "REMAINING_PART_FILES=0"),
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
        // The guest only has metadata. A host-side, independent copy must match as well.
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
        assertEquals(ArchRecoveryProtocol.Category.METADATA_ONLY, installWithBackup.category)
        val dir = java.nio.file.Files.createTempDirectory("arch-cold").toFile()
        try {
            val root = dir.resolve("test.raw").apply { writeText("bad") }.toPath()
            val cold = dir.resolve("test.raw.$opId.cold")
            val hash = dir.resolve("${cold.name}.sha256")
            fun checked() = ArchRecoveryProtocol.checkColdCopy(installWithBackup, root)
            assertEquals(installWithBackup, checked())
            cold.writeText("abc")
            hash.writeText("0".repeat(64))
            assertEquals(installWithBackup, checked())
            hash.writeText("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
            assertEquals(ArchRecoveryProtocol.Category.BACKUP_RESTORABLE, checked().category)
            assertEquals(listOf("verify_backup"), checked().allowedActions)
        } finally {
            dir.deleteRecursively()
        }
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
        assertTrue(done.allowedActions.isEmpty())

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

        val inspection = ArchRecoveryProtocol.exchange(
            (ready + inspectBlock(preLines)).byteInputStream(),
            ByteArrayOutputStream(), instId, gen, "inspect", null,
        ) { true }
        for (expired in listOf(
            inspection.copy(partialFiles = 4), inspection.copy(plannedCachedPackages = 2),
            inspection.copy(stateUpdatedAtUtc = "previous"), inspection.copy(sessionGeneration = "other"),
            inspection.copy(staleSnapshot = true), inspection.copy(installEverStarted = true),
        )) {
            val rejected = ByteArrayOutputStream()
            val result = ArchRecoveryProtocol.exchange(
                (ready + inspectBlock(preLines)).byteInputStream(), rejected, instId, gen, "resume", opId,
                confirmedSnapshot = expired,
            ) { true }
            assertEquals(false, result.lastActionSucceeded)
            assertTrue(result.allowedActions.isEmpty())
            assertFalse(rejected.toString().contains("recover execute"))
        }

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
                "OPERATION_ID=$opId",
                "UPGRADE_FINAL_STAGE=FINALIZED",
                "DOWNLOAD_REUSED_CACHED_PACKAGES=15",
                "DOWNLOAD_ADDED_PACKAGES=85",
                "VERIFIED_PACKAGES=100",
            ),
            rc = 0,
        ) + inspectBlock(postLines)
        val okSnap = ArchRecoveryProtocol.exchange(
            fullReply.byteInputStream(), okWire, instId, gen, "resume", opId, confirmedSnapshot = inspection,
        ) { true }
        assertTrue(okWire.toString().contains("recover execute"))
        assertTrue(okWire.toString().contains("W0207_EXPECTED_OP_ID='$opId'"))
        assertEquals(true, okSnap.lastActionSucceeded)
        assertEquals(ArchRecoveryProtocol.Category.COMPLETED, okSnap.category)
        assertTrue(okSnap.lastActionSummary!!.contains("复用完整包 15 个"))
        assertTrue(okSnap.lastActionSummary!!.contains("新下载 85 个"))
        assertTrue(okSnap.lastActionSummary!!.contains("未确认 待核实"))
        val replay = ArchRecoveryProtocol.summarizeActionResult("resume", 0, mapOf(
            "DOWNLOAD_REUSED_CACHED_PACKAGES" to "1", "DOWNLOAD_ADDED_PACKAGES" to "99",
            "DOWNLOAD_UNCONFIRMED_PACKAGES" to "0", "DOWNLOAD_SIGNATURE_ONLY" to "0",
        ))
        assertEquals("复用完整包 1 个，新下载 99 个，仅补签名 0 个，未确认 0 个。", replay)
        for (bad in listOf(
            fullReply.replaceFirst("OE_ARCH_REC:END 0", "OE_ARCH_REC:END 1"),
            fullReply.dropLast(3) + "1\r\n",
            fullReply.replace("UPGRADE_STATE_STAGE=FINALIZED", "UPGRADE_STATE_STAGE=DOWNLOAD"),
            fullReply.replace("UPGRADE_FINAL_STAGE=FINALIZED", "UPGRADE_FINAL_STAGE=FAILED"),
            fullReply.replace("INSTALL_EVER_STARTED=1", "INSTALL_EVER_STARTED=0"),
            fullReply.replace("FAILURE_REASON=NONE", "FAILURE_REASON=INTERRUPTED_TRANSACTION"),
            fullReply.replace("OE_ARCH_REC:KV DB_LOCK_PRESENT=0", "OE_ARCH_REC:KV UNKNOWN_LOCK=0"),
            fullReply.replace("DB_LOCK_PRESENT=0", "DB_LOCK_PRESENT=1"),
            fullReply.substringBeforeLast("OPERATION_ID=") + "OPERATION_ID=" + "3".repeat(32) +
                fullReply.substringAfterLast("OPERATION_ID=$opId"),
        )) {
            val captured = ByteArrayOutputStream()
            val snap = ArchRecoveryProtocol.exchange(
                bad.byteInputStream(), captured, instId, gen, "resume", opId,
            ) { true }
            assertEquals(false, snap.lastActionSucceeded)
            assertTrue(snap.allowedActions.isEmpty())
            if (bad.startsWith(ready + inspectBlock(preLines, 1))) {
                assertFalse(captured.toString().contains("recover execute"))
            }
        }
    }

    @Test fun metadataNeedsExplicitProofAndLockOverridesFinalized() {
        val pre = listOf("STATE_VALID=1", "OPERATION_ID=$opId", "UPGRADE_STATE_STAGE=FAILED",
            "UPGRADE_PHASE_CLASS=transaction", "INSTALL_EVER_STARTED=1", "INSTALL_STARTED=1",
            "INSTALL_COMPLETED=0", "FAILURE_REASON=INTERRUPTED_TRANSACTION", "RETRY_SAFE=0",
            "RECOVERY_ACTION=RESTORE_BACKUP",
            "BACKUP_READY=1", "BACKUP_KIND=config_and_metadata", "DB_LOCK_PRESENT=0",
            "META_RUN_TOKEN=$token", "META_MODE=https", "META_CACHE_DIGEST=none")
        for (verified in listOf(false, true)) {
            val fields = mutableListOf("READ_ONLY=1")
            if (verified) fields += "METADATA_BACKUP_VERIFIED=1"
            val wire = ready + inspectBlock(pre, 1) + actionBlock(fields) + inspectBlock(pre, 1)
            val result = ArchRecoveryProtocol.exchange(wire.byteInputStream(), ByteArrayOutputStream(),
                instId, gen, "verify_backup", opId) { true }
            assertEquals(verified, result.lastActionSucceeded)
        }
        val locked = pre.map { it.replace("FAILED", "FINALIZED").replace("DB_LOCK_PRESENT=0", "DB_LOCK_PRESENT=1")
            .replace("INSTALL_COMPLETED=0", "INSTALL_COMPLETED=1") }
        val result = ArchRecoveryProtocol.exchange((ready + inspectBlock(locked)).byteInputStream(),
            ByteArrayOutputStream(), instId, gen, "inspect", null) { true }
        assertEquals(ArchRecoveryProtocol.Category.INSTALL_STATE_UNKNOWN, result.category)
        assertTrue(result.allowedActions.isEmpty())
    }

    @Test fun invalidActionOrOpIdIsRejectedBeforeWritingToPty() {
        val wire = ByteArrayOutputStream()
        for (action in listOf("resume", "cleanup", "verify_backup")) {
            assertThrows(IllegalArgumentException::class.java) {
                ArchRecoveryProtocol.exchange("".byteInputStream(), wire, instId, gen, action, null) { true }
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ArchRecoveryProtocol.exchange("".byteInputStream(), wire, instId, gen, "rm_lock", null) { true }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ArchRecoveryProtocol.exchange("".byteInputStream(), wire, instId, gen, "resume", "bad;id") { true }
        }
        assertEquals(0, wire.size())
    }

    @Test fun exposesFreshnessMetadataCancellabilityProgressStreamAndLocalizedFallback() {
        val pre = listOf(
            "SCRIPT_PRESENT=1", "STATE_FILE_PRESENT=1", "PLAN_LINE_COUNT=100",
            "CACHE_DIR_KIB=524288", "INSPECTED_AT_UTC=2026-12-26T06:00:00Z",
            "STATE_UPDATED_AT_UTC=2026-12-26T05:55:00Z",
            "META_RUN_TOKEN=$token", "META_MODE=https", "META_CACHE_DIGEST=none",
            "STATE_VALID=1", "OPERATION_ID=$opId", "UPGRADE_STATE_STAGE=FAILED",
            "UPGRADE_PHASE_CLASS=download", "INSTALL_STARTED=0", "INSTALL_EVER_STARTED=0",
            "INSTALL_COMPLETED=0", "DB_LOCK_PRESENT=0", "FAILURE_REASON=DOWNLOAD_INTERRUPTED",
            "RETRY_SAFE=1", "PARTIAL_FILE_COUNT=2", "PLANNED_CACHED_PACKAGES=5", "BACKUP_READY=0",
        )
        val post = listOf(
            "SCRIPT_PRESENT=1", "STATE_FILE_PRESENT=1", "PLAN_LINE_COUNT=100",
            "CACHE_DIR_KIB=1048576", "INSPECTED_AT_UTC=2026-12-26T06:02:00Z",
            "META_RUN_TOKEN=$token", "META_MODE=https", "META_CACHE_DIGEST=none",
            "STATE_VALID=1", "OPERATION_ID=$opId", "UPGRADE_STATE_STAGE=FINALIZED",
            "UPGRADE_PHASE_CLASS=done", "INSTALL_STARTED=0", "INSTALL_EVER_STARTED=1",
            "INSTALL_COMPLETED=1", "DB_LOCK_PRESENT=0", "FAILURE_REASON=NONE",
            "RETRY_SAFE=0", "VERIFIED_PACKAGES=100", "BACKUP_READY=1", "BACKUP_KIND=config_and_metadata",
        )
        val stream = ready + inspectBlock(pre) + actionBlock(
            listOf(
                "VERIFIED_PACKAGES=0",
                "PACMAN_DOWNLOAD_ATTEMPT=1",
                "PACMAN_DOWNLOAD_CACHE_KB=600000",
                "VERIFIED_PACKAGES=100",
                "BACKUP_READY=1",
                "OPERATION_ID=$opId",
                "UPGRADE_FINAL_STAGE=FINALIZED",
                "DOWNLOAD_REUSED_CACHED_PACKAGES=5",
                "DOWNLOAD_ADDED_PACKAGES=95",
            ),
            rc = 0,
        ) + inspectBlock(post)
        val seen = mutableListOf<Map<String, String>>()
        val wire = ByteArrayOutputStream()
        val snap = ArchRecoveryProtocol.exchange(
            stream.byteInputStream(), wire, instId, gen, "resume", opId,
            onProgress = { seen += it },
        ) { true }
        assertEquals(true, snap.lastActionSucceeded)
        assertEquals("2026-12-26T06:02:00Z", snap.refreshedAtUtc)
        assertEquals(1048576L, snap.cacheDirKib)
        assertFalse(snap.cancellable)
        assertTrue(seen.any { it["PACMAN_DOWNLOAD_CACHE_KB"] == "600000" })
        assertTrue(seen.any { it["BACKUP_READY"] == "1" })
        assertTrue(seen.all { it.size <= 1 })
        assertEquals(listOf("0", "100"), seen.mapNotNull { it["VERIFIED_PACKAGES"] })

        val downloadSnap = ArchRecoveryProtocol.classifySnapshot(
            instId, gen, 0,
            mapOf(
                "SCRIPT_PRESENT" to "1", "STATE_FILE_PRESENT" to "1", "STATE_VALID" to "1",
                "OPERATION_ID" to opId, "UPGRADE_STATE_STAGE" to "DOWNLOAD",
                "UPGRADE_PHASE_CLASS" to "download", "INSTALL_STARTED" to "0",
                "INSTALL_EVER_STARTED" to "0", "INSTALL_COMPLETED" to "0",
                "DB_LOCK_PRESENT" to "0", "FAILURE_REASON" to "DOWNLOAD_INTERRUPTED",
                "RETRY_SAFE" to "1", "STATE_UPDATED_AT_UTC" to "2026-12-26T05:55:00Z",
                "INSPECTED_AT_UTC" to "2026-12-26T06:00:00Z", "CACHE_DIR_KIB" to "1234",
            ),
            null, null, null,
        )
        assertTrue(downloadSnap.cancellable)
        assertEquals("2026-12-26T05:55:00Z", downloadSnap.stateUpdatedAtUtc)
        assertEquals(1234L, downloadSnap.cacheDirKib)

        // Unrecognized raw English remainingWork must never leak into nextStep.
        val unknownSnap = ArchRecoveryProtocol.classifySnapshot(
            instId, gen, 0,
            mapOf(
                "SCRIPT_PRESENT" to "1", "STATE_FILE_PRESENT" to "1", "STATE_VALID" to "1",
                "OPERATION_ID" to opId, "UPGRADE_STATE_STAGE" to "FAILED",
                "UPGRADE_PHASE_CLASS" to "download", "INSTALL_STARTED" to "0",
                "DB_LOCK_PRESENT" to "0", "FAILURE_REASON" to "WEIRD_CASE",
                "RETRY_SAFE" to "0", "RECOVERY_ACTION" to "INSPECT_STATE",
                "REMAINING_WORK" to "some raw english diagnostic sentence",
            ),
            null, null, null,
        )
        assertFalse(unknownSnap.nextStep.contains("raw english"))
        assertTrue(unknownSnap.nextStep.contains("只读"))
    }
}
