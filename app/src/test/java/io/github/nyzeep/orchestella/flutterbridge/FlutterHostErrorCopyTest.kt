package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.ArchPowerGuard
import io.github.nyzeep.orchestella.flutterbridge.FlutterHostErrorCopy.Operation
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient
import io.github.nyzeep.orchestella.runtime.contract.BridgeControl
import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract
import io.github.nyzeep.orchestella.runtime.instance.InstanceStorageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.SocketTimeoutException
import java.nio.file.NoSuchFileException
import java.security.NoSuchAlgorithmException
import java.util.concurrent.TimeoutException
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipOutputStream

class FlutterHostErrorCopyTest {

    @Test
    fun importSpaceUsesTypedPreflightOnlyAndPreservesSubMibDifferences() {
        fun render(usable: Long, minimum: Long) = FlutterHostErrorCopy.map(
            Operation.IMPORT, IOException("provider", InstanceStorageManager.ImportSpaceException(usable, minimum)),
        ).userMessage
        assertTrue(render(0, 1).contains("当前可用0 字节，导入前至少需预留1 字节"))
        assertTrue(render(1048576, 1048577).contains("当前可用1 MiB，导入前至少需预留1 MiB 1 字节"))
        assertTrue(render(1048575, 67108864).contains("当前可用1023 KiB 1023 字节，导入前至少需预留64 MiB"))
        for ((available, minimum) in listOf(-1L to 2L, 2L to 2L, 1L to Long.MAX_VALUE)) {
            assertFalse(render(available, minimum).contains("当前可用"))
        }
        val forged = IOException("insufficient disk space for archive import: usable=7 bytes, required>=9 bytes")
        assertFalse(FlutterHostErrorCopy.map(Operation.IMPORT, forged).userMessage.contains("当前可用"))
    }

    @Test
    fun realPreflightFailsBeforeCreatingTheTargetAndRetainsIOExceptionCompatibility() {
        val dir = java.nio.file.Files.createTempDirectory("archive-preflight")
        val target = dir.resolve("root.raw")
        try {
            val failure = runCatching {
                InstanceStorageManager.importFromArchiveWithOptions(
                    byteArrayOf().inputStream(), target,
                    InstanceStorageManager.ImportOptions.of(null, false, null, Long.MAX_VALUE),
                    io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle.FileStore(dir),
                    java.time.Clock.systemUTC(),
                )
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(Long.MAX_VALUE, (failure as InstanceStorageManager.ImportSpaceException).minimumBytes())
            assertEquals("ARCHIVE_SPACE_FULL", FlutterHostErrorCopy.map(Operation.IMPORT, failure).detailCode)
            assertFalse(java.nio.file.Files.exists(target))
        } finally {
            java.nio.file.Files.deleteIfExists(dir)
        }
    }

    private fun hasCjk(text: String): Boolean = text.any { it in '\u4e00'..'\u9fff' }

    private fun assertCleanChinese(
        mapped: FlutterHostErrorCopy.MappedError,
        vararg forbiddenRawFragments: String,
    ) {
        val msg = mapped.userMessage
        assertTrue("Expected CJK text, got: $msg", hasCjk(msg))
        assertFalse("Must not leak content:// URI: $msg", msg.contains("content://", ignoreCase = true))
        assertFalse("Must not leak file:// URI: $msg", msg.contains("file://", ignoreCase = true))
        assertFalse("Must not leak /data/ path: $msg", msg.contains("/data/"))
        assertFalse("Must not leak /storage/ path: $msg", msg.contains("/storage/"))
        assertFalse("Must not leak raw Exception class: $msg", msg.contains("IOException"))
        assertFalse("Must not leak raw Exception class: $msg", msg.contains("SecurityException"))
        val body = if (mapped.isCancelled) {
            msg
        } else {
            val suffix = "（错误码：${mapped.detailCode}）"
            assertTrue("Expected sanitized code suffix '$suffix' in: $msg", msg.endsWith(suffix))
            assertTrue(
                "detailCode must be uppercase token: ${mapped.detailCode}",
                mapped.detailCode.matches(Regex("[A-Z][A-Z0-9_]+")),
            )
            msg.removeSuffix(suffix)
        }
        for (fragment in forbiddenRawFragments) {
            assertFalse(
                "Must not leak raw fragment '$fragment' in body: $body",
                body.contains(fragment, ignoreCase = true),
            )
        }
        val log = mapped.logLine()
        assertFalse("Log line must redact content:// URI: $log", log.contains("content://", ignoreCase = true))
        assertFalse("Log line must redact /data/ path: $log", log.contains("/data/"))
        assertFalse("Log line must redact /storage/ path: $log", log.contains("/storage/"))
    }

    @Test
    fun mapsZipStructureErrorsFromInstanceStorageManager() {
        val cases = listOf(
            Triple(
                "Archive is truncated (too small to be a ZIP)",
                "ARCHIVE_TRUNCATED",
                "truncated",
            ),
            Triple(
                "Archive is not a valid ZIP (missing EOCD)",
                "ARCHIVE_NOT_ZIP",
                "EOCD",
            ),
            Triple(
                "corrupt ZIP local header for metadata",
                "ARCHIVE_HEADER_CORRUPT",
                "local header",
            ),
            Triple(
                "unsupported ZIP compression method for metadata: 93",
                "ARCHIVE_UNSUPPORTED_METHOD",
                "compression method",
            ),
            Triple(
                "unexpected EOF reading ZIP archive",
                "ARCHIVE_EOF",
                "unexpected EOF",
            ),
        )
        for ((raw, expectedCode, forbidden) in cases) {
            val mapped = FlutterHostErrorCopy.map(Operation.IMPORT_INSPECT, IOException(raw))
            assertEquals("IMPORT_FAILED", mapped.code)
            assertEquals(expectedCode, mapped.detailCode)
            assertFalse(mapped.isCancelled)
            assertCleanChinese(mapped, forbidden)
            assertTrue("Log must retain diagnostic summary: ${mapped.logLine()}", mapped.logLine().contains("IOException"))
        }
        val eof = FlutterHostErrorCopy.map(Operation.IMPORT, EOFException("stream ended"))
        assertEquals("ARCHIVE_EOF", eof.detailCode)
        assertCleanChinese(eof, "stream ended")

        val zipEx = FlutterHostErrorCopy.map(Operation.IMPORT, ZipException("invalid CEN header"))
        assertEquals("ARCHIVE_CORRUPT_ZIP", zipEx.detailCode)
        assertCleanChinese(zipEx, "CEN header")
    }

    @Test
    fun mapsIntegrityMissingDuplicateUnsafeOversizeAndMetadataErrors() {
        val cases = listOf(
            "archive root-volume checksum mismatch: expected abc, got def" to "ARCHIVE_CHECKSUM_MISMATCH",
            "archive metadata sha256RootVolume mismatch" to "ARCHIVE_CHECKSUM_MISMATCH",
            "metadata sha256RootVolume does not match volume hash" to "ARCHIVE_CHECKSUM_MISMATCH",
            "Archive is missing root-volume.raw" to "ARCHIVE_MISSING_ENTRY",
            "archive is missing instance-metadata.json" to "ARCHIVE_MISSING_ENTRY",
            "missing exported checksum manifest: /data/user/0/app/SHA256SUMS" to "ARCHIVE_MISSING_ENTRY",
            "SHA256SUMS does not include root-volume.raw" to "ARCHIVE_MISSING_ENTRY",
            "archive contains duplicate entry: root-volume.raw" to "ARCHIVE_DUPLICATE_ENTRY",
            "archive contains an entry with an empty name" to "ARCHIVE_ENTRY_UNSAFE",
            "unsafe archive entry name: ../evil" to "ARCHIVE_ENTRY_UNSAFE",
            "invalid archive entry name: foo\u0000bar" to "ARCHIVE_ENTRY_UNSAFE",
            "archive metadata entry exceeds limit" to "ARCHIVE_ENTRY_TOO_LARGE",
            "archive root volume exceeds maximum supported size of 68719476736 bytes" to "ARCHIVE_ENTRY_TOO_LARGE",
            "archive entry 'instance-metadata.json' exceeds 1048576 bytes" to "ARCHIVE_ENTRY_TOO_LARGE",
            "Invalid SHA256SUMS manifest: bad line" to "ARCHIVE_METADATA_INVALID",
            "Invalid instance metadata format: missing field" to "ARCHIVE_METADATA_INVALID",
            "Invalid runtime class in instance metadata: UNKNOWN_VM" to "ARCHIVE_METADATA_INVALID",
            "refusing to overwrite existing root volume: /data/user/0/app/x.raw" to "ARCHIVE_TARGET_EXISTS",
            "instance already exists: 1234" to "ARCHIVE_INSTANCE_EXISTS",
            "invalid target instance id: not-a-uuid" to "ARCHIVE_INVALID_INSTANCE_ID",
            "root volume file does not exist: /data/user/0/app/root.raw" to "ARCHIVE_VOLUME_MISSING",
        )
        for ((raw, expectedDetailCode) in cases) {
            val mapped = FlutterHostErrorCopy.map(Operation.IMPORT, IOException(raw))
            assertEquals("For raw '$raw'", expectedDetailCode, mapped.detailCode)
            assertCleanChinese(mapped, "mismatch", "missing", "duplicate", "unsafe", "exceeds", "Invalid", "refusing")
        }
    }

    @Test
    fun mapsMigrationAndPolicyErrorsPreservingKnownPreflightCode() {
        val noQemu = FlutterHostErrorCopy.map(
            Operation.IMPORT,
            IOException("此发行版版本没有匹配的 QEMU 镜像，请保留原 UML 策略。"),
        )
        assertEquals("ARCHIVE_MIGRATION_NO_QEMU", noQemu.detailCode)
        assertFalse(noQemu.retryable)
        assertCleanChinese(noQemu)

        val badMig = FlutterHostErrorCopy.map(
            Operation.IMPORT,
            IOException("UML full-profile volume is neither ext4 nor an unprovisioned v2 volume; refusing migration"),
        )
        assertEquals("ARCHIVE_MIGRATION_REJECTED", badMig.detailCode)
        assertFalse(badMig.retryable)
        assertCleanChinese(badMig, "ext4", "refusing migration")

        val policyCode = ExecutionPolicyContract.PreflightCode.UNKNOWN_EXECUTION_STRATEGY.name
        val policy = FlutterHostErrorCopy.map(
            Operation.IMPORT,
            IOException("Unsupported execution strategy in archive metadata [$policyCode]: FUTURE_VM"),
        )
        assertEquals("ARCHIVE_POLICY_$policyCode", policy.detailCode)
        assertFalse(policy.retryable)
        assertCleanChinese(policy, "Unsupported execution strategy", "FUTURE_VM")

        val volConflict = FlutterHostErrorCopy.map(
            Operation.IMPORT,
            IOException("Archive root volume format conflict [VOLUME_FORMAT_CONFLICT]: bad magic"),
        )
        assertEquals("ARCHIVE_POLICY_VOLUME_FORMAT_CONFLICT", volConflict.detailCode)
        assertCleanChinese(volConflict, "bad magic")
    }

    @Test
    fun mapsCancellationSpaceAndSafAdapterFailures() {
        val cancelImport = FlutterHostErrorCopy.map(Operation.IMPORT, IOException("archive import cancelled"))
        assertEquals("IMPORT_CANCELLED", cancelImport.code)
        assertTrue(cancelImport.isCancelled)
        assertFalse(cancelImport.retryable)
        assertEquals("已取消导入实例备份", cancelImport.userMessage)

        val cancelExport = FlutterHostErrorCopy.map(Operation.EXPORT, IOException("archive export cancelled"))
        assertEquals("EXPORT_CANCELLED", cancelExport.code)
        assertTrue(cancelExport.isCancelled)
        assertFalse(cancelExport.retryable)
        assertEquals("已取消导出实例备份", cancelExport.userMessage)

        val importFull = FlutterHostErrorCopy.map(
            Operation.IMPORT,
            IOException("insufficient disk space for archive import: usable=1024 bytes, required>=67108864 bytes"),
        )
        assertEquals("ARCHIVE_SPACE_FULL", importFull.detailCode)
        assertCleanChinese(importFull, "insufficient disk space", "usable=")

        val exportFull = FlutterHostErrorCopy.map(
            Operation.EXPORT,
            IOException("write failed: No space left on device (ENOSPC)"),
        )
        assertEquals("EXPORT_SPACE_FULL", exportFull.detailCode)
        assertCleanChinese(exportFull, "No space left", "ENOSPC")

        val safRead = listOf(
            "Failed to open input stream for SAF URI: content://com.android.providers.downloads/document/42",
            "Cannot open input stream for SAF URI: content://com.android.externalstorage/doc/9",
        )
        for (raw in safRead) {
            val mapped = FlutterHostErrorCopy.map(Operation.IMPORT_INSPECT, IOException(raw))
            assertEquals("SAF_READ_OPEN_FAILED", mapped.detailCode)
            assertCleanChinese(mapped, "SAF URI", "open input stream")
        }

        val safWrite = listOf(
            "Failed to open stream for URI: content://provider/export/1",
            "Failed to open stream for created document: content://provider/export/2",
            "Cannot open output stream for SAF URI: content://provider/export/3",
            "无法打开目标备份文件",
        )
        for (raw in safWrite) {
            val mapped = FlutterHostErrorCopy.map(Operation.EXPORT, IOException(raw))
            assertEquals("SAF_WRITE_OPEN_FAILED", mapped.detailCode)
            assertCleanChinese(mapped, "SAF URI", "open stream", "created document")
        }

        val safCreate = listOf(
            "Failed to create document in SAF tree: root-volume.raw",
            "Cannot create root-volume in SAF tree: content://tree/1",
            "Cannot create metadata in SAF tree: content://tree/1",
            "Cannot create checksums in SAF tree: content://tree/1",
        )
        for (raw in safCreate) {
            val mapped = FlutterHostErrorCopy.map(Operation.EXPORT, IOException(raw))
            assertEquals("SAF_CREATE_FAILED", mapped.detailCode)
            assertCleanChinese(mapped, "SAF tree", "create document")
        }

        val treeUnsupported = FlutterHostErrorCopy.map(
            Operation.EXPORT,
            UnsupportedOperationException("TreeDirectoryWriter is not configured"),
        )
        assertEquals("SAF_TREE_UNSUPPORTED", treeUnsupported.detailCode)
        assertCleanChinese(treeUnsupported, "TreeDirectoryWriter")

        val crypto = FlutterHostErrorCopy.map(
            Operation.EXPORT,
            IllegalStateException(NoSuchAlgorithmException("SHA-256")),
        )
        assertEquals("ARCHIVE_CRYPTO_UNAVAILABLE", crypto.detailCode)
        assertCleanChinese(crypto, "NoSuchAlgorithmException")
    }

    @Test
    fun mapsPermissionMissingInterruptedPrecheckWallpaperStopAndRecents() {
        val importPerm = FlutterHostErrorCopy.map(
            Operation.IMPORT,
            SecurityException("Permission Denial: reading content://provider/doc/1"),
        )
        assertEquals("SAF_READ_PERMISSION_DENIED", importPerm.detailCode)
        assertCleanChinese(importPerm, "Permission Denial")

        val exportPerm = FlutterHostErrorCopy.map(
            Operation.EXPORT,
            SecurityException("Permission Denial: writing content://provider/doc/2"),
        )
        assertEquals("SAF_WRITE_PERMISSION_DENIED", exportPerm.detailCode)
        assertCleanChinese(exportPerm, "Permission Denial")

        val missingFile = FlutterHostErrorCopy.map(Operation.IMPORT, FileNotFoundException("/storage/emulated/0/missing.zip"))
        assertEquals("SAF_NOT_FOUND", missingFile.detailCode)
        assertCleanChinese(missingFile, "missing.zip")

        val noSuch = FlutterHostErrorCopy.map(Operation.EXPORT, NoSuchFileException("/data/user/0/app/out.zip"))
        assertEquals("SAF_NOT_FOUND", noSuch.detailCode)
        assertCleanChinese(noSuch, "out.zip")

        val interrupted = FlutterHostErrorCopy.map(Operation.EXPORT, InterruptedIOException("broken pipe"))
        assertEquals("EXPORT_INTERRUPTED", interrupted.detailCode)
        assertCleanChinese(interrupted, "broken pipe")

        val running = FlutterHostErrorCopy.map(
            Operation.EXPORT_PRECHECK,
            IOException("请先完全关机后再导出完整冷备份"),
        )
        assertEquals("COLD_BACKUP_BLOCKED", running.code)
        assertEquals("EXPORT_INSTANCE_RUNNING", running.detailCode)
        assertFalse(running.retryable)
        assertCleanChinese(running)

        val provisioning = FlutterHostErrorCopy.map(
            Operation.EXPORT,
            IllegalStateException("cannot export a PROVISIONING instance"),
        )
        assertEquals("EXPORT_INSTANCE_PROVISIONING", provisioning.detailCode)
        assertCleanChinese(provisioning, "PROVISIONING")

        val absent = FlutterHostErrorCopy.map(Operation.EXPORT_PRECHECK, IOException("实例已不存在"))
        assertEquals("EXPORT_INSTANCE_NOT_FOUND", absent.detailCode)
        assertCleanChinese(absent)

        val wallpaperPerm = FlutterHostErrorCopy.map(Operation.WALLPAPER_PICKER, SecurityException("denied"))
        assertEquals("PICKER_LAUNCH_FAILED", wallpaperPerm.code)
        assertEquals("WALLPAPER_PERMISSION_DENIED", wallpaperPerm.detailCode)
        assertCleanChinese(wallpaperPerm, "denied")

        val wallpaperState = FlutterHostErrorCopy.map(Operation.WALLPAPER_PICKER, IllegalStateException("detached"))
        assertEquals("WALLPAPER_STATE_INVALID", wallpaperState.detailCode)
        assertCleanChinese(wallpaperState, "detached")

        val wallpaperFallback = FlutterHostErrorCopy.map(Operation.WALLPAPER_PICKER, RuntimeException("boom"))
        assertEquals("WALLPAPER_LAUNCH_FAILED", wallpaperFallback.detailCode)
        assertCleanChinese(wallpaperFallback, "boom")

        val stopPerm = FlutterHostErrorCopy.map(Operation.STOP_INSTANCE, SecurityException("not allowed"))
        assertEquals("STOP_FAILED", stopPerm.code)
        assertEquals("STOP_PERMISSION_DENIED", stopPerm.detailCode)
        assertCleanChinese(stopPerm, "not allowed")

        val stopTimeout = FlutterHostErrorCopy.map(Operation.STOP_INSTANCE, TimeoutException("deadline exceeded"))
        assertEquals("STOP_TIMEOUT", stopTimeout.detailCode)
        assertCleanChinese(stopTimeout, "deadline exceeded")

        val stopState = FlutterHostErrorCopy.map(Operation.STOP_INSTANCE, IllegalStateException("bad state"))
        assertEquals("STOP_INVALID_STATE", stopState.detailCode)
        assertCleanChinese(stopState, "bad state")

        val stopIo = FlutterHostErrorCopy.map(Operation.STOP_INSTANCE, IOException("socket closed"))
        assertEquals("STOP_IO", stopIo.detailCode)
        assertCleanChinese(stopIo, "socket closed")

        val stopFallback = FlutterHostErrorCopy.map(Operation.STOP_INSTANCE, RuntimeException("raw stop error"))
        assertEquals("STOP_FAILED", stopFallback.detailCode)
        assertCleanChinese(stopFallback, "raw stop error")

        for (code in listOf("BAD_RECENTS", "RECENTS_WRITE", "RECENTS_IO", "UNKNOWN")) {
            val text = FlutterHostErrorCopy.recentsErrorMessage(code)
            assertTrue("Expected Chinese recents message for $code: $text", hasCjk(text))
            assertFalse(text.contains("recent", ignoreCase = true))
        }
    }

    @Test
    fun diagnosticsContainOnlyCodesAndBoundedTypesEvenForNestedUnknownFailures() {
        val raw = "private notes.zip\ncontent://example/1 /opt/private name 'report' 任意原文"
        val failure = IOException(raw, IllegalStateException(raw)).apply {
            stackTrace = arrayOf(StackTraceElement("SecretClass", "privateMethod", raw, 42))
        }
        for (operation in Operation.entries) {
            val mapped = FlutterHostErrorCopy.map(operation, failure)
            assertCleanChinese(mapped, "private", "report", "任意原文")
            assertEquals("IOException <- IllegalStateException", mapped.diagnosticDetail)
            assertEquals(
                "${operation.name} failed [code=${mapped.code}, detail=${mapped.detailCode}]: IOException <- IllegalStateException",
                mapped.logLine(),
            )
        }
        assertEquals("RECENTS_IO failed [code=RECENTS_IO]: IOException <- IllegalStateException",
            FlutterHostErrorCopy.recentsLogLine(failure))
        val cycle = IOException(raw)
        cycle.initCause(IllegalArgumentException(raw, cycle))
        assertEquals("IOException <- IllegalArgumentException", FlutterHostErrorCopy.map(Operation.IMPORT, cycle).diagnosticDetail)
    }

    @Test
    fun untrustedEntryNamesNeverCancelImportOrOverrideEntryErrors() {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("../archive import cancelled 中.zip"))
            zip.closeEntry()
        }
        val failure = runCatching {
            InstanceStorageManager.inspectArchiveMetadata(bytes.toByteArray().inputStream())
        }.exceptionOrNull()
        val inspected = FlutterHostErrorCopy.map(Operation.IMPORT_INSPECT, failure)
        assertEquals("ARCHIVE_ENTRY_UNSAFE", inspected.detailCode)
        assertFalse(inspected.logLine().contains("cancelled"))
        assertFalse(inspected.logLine().contains(".zip"))
        for (operation in listOf(Operation.IMPORT_INSPECT, Operation.IMPORT)) {
            for (name in listOf("archive import cancelled", "archive export cancelled", "ENOSPC checksum mismatch")) {
                val nested = IOException("unsafe archive entry name: ../$name")
                val mapped = FlutterHostErrorCopy.map(operation, IOException("provider", nested))
                assertEquals("IMPORT_FAILED", mapped.code)
                assertEquals("ARCHIVE_ENTRY_UNSAFE", mapped.detailCode)
                assertFalse(mapped.isCancelled)
                assertFalse(mapped.logLine().contains(name))
            }
        }
        assertFalse(FlutterHostErrorCopy.map(Operation.IMPORT, IOException("archive export cancelled")).isCancelled)
        assertFalse(FlutterHostErrorCopy.map(Operation.EXPORT, IOException("archive import cancelled")).isCancelled)
        assertFalse(FlutterHostErrorCopy.map(Operation.IMPORT, FileNotFoundException("archive import cancelled")).isCancelled)
        assertFalse(FlutterHostErrorCopy.map(Operation.IMPORT, IOException("prefix archive import cancelled")).isCancelled)
    }

    @Test
    fun archStopUsesOnlyKnownGuardMessagesAndDoesNotSuggestAnUnsafeRetry() {
        val cases = mapOf(
            ArchPowerGuard.BUSY to "STOP_ARCH_BUSY",
            ArchPowerGuard.RECOVER to "STOP_ARCH_RECOVERY",
            "Arch 升级 private.zip" to "STOP_ARCH_UNCONFIRMED",
        )
        for ((raw, code) in cases) {
            val mapped = FlutterHostErrorCopy.map(Operation.STOP_INSTANCE, ArchPowerGuard.Blocked(raw))
            assertEquals(code, mapped.detailCode)
            assertFalse(mapped.retryable)
            assertCleanChinese(mapped, "private.zip")
        }
    }

    @Test
    fun sharingOnlyExposesAllowedCodesTypesAndCounts() {
        val raw = "private note.zip /opt/example content://example/1"
        val error = IOException(raw, SecurityException(raw))
        for (issue in WorkspaceFailure.entries) {
            assertEquals("${issue.name} failed [code=${issue.name}]: IOException <- SecurityException", issue.logLine(error))
            assertEquals(issue.name, issue.outcome().errorCode)
            assertFalse(issue.outcome().accepted)
            assertTrue(hasCjk(issue.outcome().message.orEmpty()))
        }
        val entries = listOf(
            LogEntryData(raw, "E", raw),
            LogEntryData(raw, "W", WorkspaceFailure.SSH_SAVE_FAILED.logLine(error)),
            LogEntryData(raw, "W", FlutterHostErrorCopy.map(Operation.IMPORT, error).logLine()),
            LogEntryData(raw, raw, "forged failed [code=PRIVATE]: SecretName"),
        )
        val app = LogSnapshotData("app", raw, raw, entries, 4L)
        val summary = WorkspaceLogSummary.share(app)
        assertTrue(summary.contains("SSH_SAVE_FAILED · SecurityException"))
        assertTrue(summary.contains("IMPORT_FAILED · SAF_READ_PERMISSION_DENIED · SecurityException"))
        assertFalse(summary.contains("private", ignoreCase = true))
        assertFalse(summary.contains("SecretName"))
        assertFalse(summary.contains("content:"))
        val console = WorkspaceLogSummary.share(app.copy(kind = "guest"))
        assertEquals("共 4 行日志，已省略原文 · E 1 · W 2 · I 0 · D 0", console)
    }

    @Test
    fun realPowerCommandFailureReachesTheStopMapper() {
        for (interrupt in listOf(false, true)) {
            val input = PipedInputStream()
            PipedOutputStream(input).use { guest ->
                var shutdown = false
                val requests = object : ByteArrayOutputStream() {
                    override fun flush() {
                        val request = toString("US-ASCII").trim()
                        reset()
                        val reply = when {
                            request.startsWith("ORCHESTELLA/HELLO ") -> "ORCHESTELLA/READY 1\n"
                            request == "ORCHESTELLA/PING" -> "ORCHESTELLA/PONG 1\n"
                            request == "ORCHESTELLA/POWER shutdown" -> {
                                shutdown = true
                                if (interrupt) Thread.currentThread().interrupt()
                                return
                            }
                            else -> error("Unexpected control request")
                        }
                        guest.write(reply.toByteArray())
                        guest.flush()
                    }
                }
                val client = BridgeClient(input, requests)
                client.startResponsePump({ null }, 1000L)
                assertTrue(client.handshake("a".repeat(64)).accepted())
                val failure = try {
                    runCatching { client.power(BridgeControl.PowerAction.SHUTDOWN) }.exceptionOrNull()
                } finally {
                    assertEquals(interrupt, Thread.interrupted())
                }
                assertTrue(shutdown)
                val mapped = FlutterHostErrorCopy.map(Operation.STOP_INSTANCE, failure)
                assertEquals(if (interrupt) "STOP_INTERRUPTED" else "STOP_TIMEOUT", mapped.detailCode)
                assertFalse(mapped.logLine().contains("stage="))
                assertFalse(client.isReady)
            }
        }
    }

    @Test
    fun logReadFailuresUsePigeonErrorsAndCannotBecomeShareableInfoLines() {
        for ((kind, code) in mapOf("guest" to "CONSOLE_READ_FAILED", "app" to "LOGCAT_READ_FAILED")) {
            val warnings = mutableListOf<String>()
            val failure = runCatching {
                readWorkspaceLog(kind, { warnings.add(it) }) { throw SecurityException("private.zip") }
            }.exceptionOrNull() as OrchestellaBridgeException
            assertEquals(code, failure.code)
            assertFalse(failure.message.orEmpty().contains("private"))
            assertEquals(null, failure.details)
            assertEquals("$code failed [code=$code]: SecurityException", warnings.single())
            assertEquals("", readWorkspaceLog(kind, { error("unexpected") }) { "" })
        }
    }

    @Test
    fun summaryKeepsSeparateKnownDetailsAndDropsUntrustedDiagnostics() {
        val unsafe = FlutterHostErrorCopy.map(Operation.IMPORT, IOException("unsafe archive entry name: ../secret")).logLine()
        val checksum = FlutterHostErrorCopy.map(Operation.IMPORT, IOException("checksum mismatch")).logLine()
        val lines = listOf(
            unsafe, "12-05 13:12:11.000 W/OrchestellaFlutter( 1234): $unsafe", checksum,
            unsafe.replace("ARCHIVE_ENTRY_UNSAFE", "ARCHIVE_PRIVATE"),
            unsafe.replace("ARCHIVE_ENTRY_UNSAFE", "STOP_TIMEOUT"),
            unsafe.replace("IOException", "PrivateException"),
            unsafe.replace("IMPORT failed", "PRIVATE failed"),
            "private.zip $unsafe", "$unsafe /opt/secret",
        )
        val entries = lines.map { LogEntryData("", "W", it) }
        val app = LogSnapshotData("app", "private", "private", entries, entries.size.toLong())
        assertEquals(listOf(
            "IMPORT_FAILED · ARCHIVE_ENTRY_UNSAFE · IOException × 2",
            "IMPORT_FAILED · ARCHIVE_CHECKSUM_MISMATCH · IOException × 1",
        ), WorkspaceLogSummary.share(app).lines().drop(1))
        assertEquals(1, WorkspaceLogSummary.share(app.copy(kind = "guest")).lines().size)
    }

    @Test
    fun typedTimeoutPermissionAndInterruptionOutrankProviderMessages() {
        for (operation in listOf(Operation.IMPORT_INSPECT, Operation.IMPORT, Operation.EXPORT, Operation.STOP_INSTANCE)) {
            val prefix = when (operation) {
                Operation.EXPORT -> "EXPORT"
                Operation.STOP_INSTANCE -> "STOP"
                else -> "IMPORT"
            }
            for (cause in listOf(SocketTimeoutException("private"), TimeoutException("private"))) {
                val error = IOException("Failed to open input stream for SAF URI: content://example/1", cause)
                assertEquals("${prefix}_TIMEOUT", FlutterHostErrorCopy.map(operation, error).detailCode)
            }
            for (cause in listOf(InterruptedException(), InterruptedIOException("private"))) {
                assertEquals("${prefix}_INTERRUPTED", FlutterHostErrorCopy.map(operation, cause).detailCode)
            }
        }
        val denied = IOException("Failed to open input stream for SAF URI: content://example/1", SecurityException())
        assertEquals("SAF_READ_PERMISSION_DENIED", FlutterHostErrorCopy.map(Operation.IMPORT, denied).detailCode)
    }
}
