package io.github.nyzeep.orchestella

import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant

/**
 * Isolated-QA protocol for inspecting and driving the real Arch Linux ARM upgrade
 * recovery state machine (`w0207_arch_guest.sh`) over a secondary UML PTY.
 *
 * Strictly read-only on `inspect`: never modifies guest files, never deletes
 * `db.lck`, never fabricates recovery state, and reuses the guest script's own
 * `status` / `recover plan` / `recover cleanup` / `recover execute` /
 * `rollback_meta verify` commands verbatim.
 */
internal object ArchRecoveryProtocol {
    const val PROBE_DIR = "/var/tmp/orchestella-w0207"
    const val SCRIPT_PATH = "$PROBE_DIR/arch-guest.sh"
    const val STATE_FILE = "$PROBE_DIR/upgrade-state.env"

    private val hex32 = Regex("[0-9a-f]{32}")
    private val hex64 = Regex("[0-9a-f]{64}")
    private val validModes = setOf("https", "packages", "offline")
    private val validActions = setOf("inspect", "cleanup", "resume", "verify_backup")
    private val preInstallStages = setOf("PREFLIGHT", "KEYRING", "SYNC", "PLAN", "DOWNLOAD", "VERIFY", "BACKUP", "FAILED")

    enum class Category {
        RUNNING,
        DOWNLOAD_RESUMABLE,
        INSTALL_STATE_UNKNOWN,
        METADATA_ONLY,
        BACKUP_RESTORABLE,
        COMPLETED,
        UNSUPPORTED,
        UNINITIALIZED,
    }

    enum class Power { DENY, SHUTDOWN_ONLY, ALLOW }

    data class Snapshot(
        val instanceId: String,
        val sessionGeneration: String,
        val qaOnly: Boolean,
        val category: Category,
        val stateValid: Boolean,
        val operationId: String?,
        val stage: String,
        val phaseClass: String,
        val failureReason: String,
        val abruptExitVerified: Boolean,
        val inferredFailureReason: String?,
        val retrySafe: Boolean,
        val installStarted: Boolean,
        val installEverStarted: Boolean,
        val installCompleted: Boolean,
        val dbLockPresent: Boolean,
        val verifiedPackages: Int,
        val plannedPackages: Int,
        val cachedPackages: Int,
        val plannedCachedPackages: Int,
        val partialFiles: Int,
        val freeSpaceKib: Long?,
        val requiredSpaceKib: Long?,
        val backupReady: Boolean,
        val backupKind: String,
        val recoveryAction: String,
        val remainingWork: String,
        val refusalReason: String?,
        val nextStep: String,
        val allowedActions: List<String>,
        val lastAction: String?,
        val lastActionSucceeded: Boolean?,
        val lastActionSummary: String?,
        val stateUpdatedAtUtc: String? = null,
        val refreshedAtUtc: String? = null,
        val cacheDirKib: Long? = null,
        val inFlight: Boolean = false,
        val activeAction: String? = null,
        val staleSnapshot: Boolean = false,
        val cancellable: Boolean = false,
        // Never sent back from Flutter. A power request obtains its own live receipt.
        val power: Power = Power.DENY,
    ) {
        // A live refresh may change disk usage and timestamps. Bind the user's
        // confirmation to the inspected transaction and its actionable contents.
        fun stillAuthorizes(current: Snapshot, action: String): Boolean =
            !inFlight && !staleSnapshot && stateValid && current.stateValid &&
                !current.inFlight && !current.staleSnapshot &&
                action in allowedActions && action in current.allowedActions &&
                instanceId == current.instanceId && sessionGeneration == current.sessionGeneration &&
                operationId != null && operationId == current.operationId &&
                stage == current.stage && phaseClass == current.phaseClass &&
                stateUpdatedAtUtc == current.stateUpdatedAtUtc && failureReason == current.failureReason &&
                recoveryAction == current.recoveryAction && abruptExitVerified == current.abruptExitVerified &&
                plannedPackages == current.plannedPackages && verifiedPackages == current.verifiedPackages &&
                plannedCachedPackages == current.plannedCachedPackages && partialFiles == current.partialFiles &&
                backupReady == current.backupReady && backupKind == current.backupKind &&
                installStarted == current.installStarted && installEverStarted == current.installEverStarted &&
                installCompleted == current.installCompleted && !dbLockPresent && !current.dbLockPresent

        fun toChannelMap(): Map<String, Any?> = mapOf(
            "instanceId" to instanceId,
            "sessionGeneration" to sessionGeneration,
            "qaOnly" to qaOnly,
            "category" to category.name,
            "stateValid" to stateValid,
            "operationId" to operationId,
            "stage" to stage,
            "phaseClass" to phaseClass,
            "failureReason" to failureReason,
            "abruptExitVerified" to abruptExitVerified,
            "inferredFailureReason" to inferredFailureReason,
            "retrySafe" to retrySafe,
            "installStarted" to installStarted,
            "installEverStarted" to installEverStarted,
            "installCompleted" to installCompleted,
            "dbLockPresent" to dbLockPresent,
            "verifiedPackages" to verifiedPackages,
            "plannedPackages" to plannedPackages,
            "cachedPackages" to cachedPackages,
            "plannedCachedPackages" to plannedCachedPackages,
            "partialFiles" to partialFiles,
            "freeSpaceKib" to freeSpaceKib,
            "requiredSpaceKib" to requiredSpaceKib,
            "cacheDirKib" to cacheDirKib,
            "backupReady" to backupReady,
            "backupKind" to backupKind,
            "recoveryAction" to recoveryAction,
            "remainingWork" to remainingWork,
            "refusalReason" to refusalReason,
            "nextStep" to nextStep,
            "allowedActions" to allowedActions,
            "lastAction" to lastAction,
            "lastActionSucceeded" to lastActionSucceeded,
            "lastActionSummary" to lastActionSummary,
            "stateUpdatedAtUtc" to stateUpdatedAtUtc,
            "refreshedAtUtc" to refreshedAtUtc,
            "inFlight" to inFlight,
            "activeAction" to activeAction,
            "staleSnapshot" to staleSnapshot,
            "cancellable" to cancellable,
        )
    }

    private const val PREPARE = "exec /bin/sh -c 'stty -echo || exit; " +
        "printf \"\\n%s%s\\n\" OE_ARCH_REC: READY; " +
        "exec /usr/bin/env -i PATH=/usr/bin:/bin HOME=/root LC_ALL=C /bin/sh -s 2>/dev/null'\r"

    fun validate(action: String, expectedOpId: String?) {
        require(action in validActions) { "unsupported arch recovery action: $action" }
        if (action == "inspect") {
            require(expectedOpId == null) { "inspect must not carry expectedOperationId" }
        } else {
            require(expectedOpId != null && hex32.matches(expectedOpId)) { "invalid expectedOperationId" }
        }
    }

    fun unsupportedSnapshot(
        instanceId: String,
        generation: String,
        reason: String,
    ): Snapshot = Snapshot(
        instanceId = instanceId,
        sessionGeneration = generation,
        qaOnly = true,
        category = Category.UNSUPPORTED,
        stateValid = false,
        operationId = null,
        stage = "UNSUPPORTED",
        phaseClass = "none",
        failureReason = "UNSUPPORTED",
        abruptExitVerified = false,
        inferredFailureReason = null,
        retrySafe = false,
        installStarted = false,
        installEverStarted = false,
        installCompleted = false,
        dbLockPresent = false,
        verifiedPackages = 0,
        plannedPackages = 0,
        cachedPackages = 0,
        plannedCachedPackages = 0,
        partialFiles = 0,
        freeSpaceKib = null,
        requiredSpaceKib = null,
        backupReady = false,
        backupKind = "none",
        recoveryAction = "NONE",
        remainingWork = "none",
        refusalReason = reason,
        nextStep = "仅隔离 QA 通道的 Arch Linux UML 完整档实例提供受控升级恢复。",
        allowedActions = emptyList(),
        lastAction = null,
        lastActionSucceeded = null,
        lastActionSummary = null,
        refreshedAtUtc = Instant.now().toString(),
    )

    internal fun buildReadOnlyInspectCommand(): String = """
        set -u
        P='$PROBE_DIR'
        S='$SCRIPT_PATH'
        E='$STATE_FILE'
        echo OE_ARCH_REC:BEGIN
        echo "OE_ARCH_REC:KV INSPECTED_AT_UTC=${'$'}(date -u '+%Y-%m-%dT%H:%M:%SZ' 2>/dev/null || echo unknown)"
        # A new QA seed may have no probe yet. Missing state in an existing
        # transaction, a symlink, or a failed process query is not proof of idle.
        if [ "$(id -u)" = 0 ] && [ ! -L "${'$'}P" ] && [ ! -e "${'$'}E" ] && [ ! -L "${'$'}E" ] &&
           [ ! -e "${'$'}P/transaction" ] && [ ! -L "${'$'}P/transaction" ] &&
           [ ! -e /var/lib/pacman/db.lck ] && [ ! -L /var/lib/pacman/db.lck ]; then
            pgrep -x pacman >/dev/null 2>&1
            if [ "${'$'}?" = 1 ]; then echo 'OE_ARCH_REC:KV IDLE_SEED=1'; fi
        fi
        if [ "$(id -u)" != 0 ] || [ -L "${'$'}P" ] || [ "$(stat -c %u:%a "${'$'}P")" != 0:700 ] ||
           [ ! -f "${'$'}S" ] || [ -L "${'$'}S" ] || [ "$(stat -c %u:%a "${'$'}S")" != 0:700 ]; then
            echo 'OE_ARCH_REC:KV SCRIPT_PRESENT=0'
            echo 'OE_ARCH_REC:END 0'
            exit 0
        fi
        echo 'OE_ARCH_REC:KV SCRIPT_PRESENT=1'
        avail=${'$'}(df -Pk / 2>/dev/null | awk 'NR==2{print ${'$'}4}')
        case "${'$'}avail" in ''|*[!0-9]*) ;; *) echo "OE_ARCH_REC:KV HOST_DF_AVAIL_KIB=${'$'}avail" ;; esac
        cache_kb=${'$'}(du -sk /var/cache/pacman/pkg 2>/dev/null | awk 'NR==1{print ${'$'}1}')
        case "${'$'}cache_kb" in ''|*[!0-9]*) ;; *) echo "OE_ARCH_REC:KV CACHE_DIR_KIB=${'$'}cache_kb" ;; esac
        if [ -f "${'$'}P/plan" ] && [ ! -L "${'$'}P/plan" ]; then
            echo "OE_ARCH_REC:KV PLAN_LINE_COUNT=${'$'}(wc -l < "${'$'}P/plan" | tr -d ' ')"
        fi
        if [ ! -f "${'$'}E" ] || [ -L "${'$'}E" ]; then
            echo 'OE_ARCH_REC:KV STATE_FILE_PRESENT=0'
            echo "OE_ARCH_REC:KV DB_LOCK_PRESENT=${'$'}(test -e /var/lib/pacman/db.lck && echo 1 || echo 0)"
            echo 'OE_ARCH_REC:END 0'
            exit 0
        fi
        echo 'OE_ARCH_REC:KV STATE_FILE_PRESENT=1'
        tok=${'$'}(awk -F= '/^RUN_TOKEN=/{print ${'$'}2; exit}' "${'$'}E")
        md=${'$'}(awk -F= '/^MODE=/{print ${'$'}2; exit}' "${'$'}E")
        cdig=${'$'}(awk -F= '/^CACHE_DIGEST=/{print ${'$'}2; exit}' "${'$'}E")
        echo "OE_ARCH_REC:KV META_RUN_TOKEN=${'$'}tok"
        echo "OE_ARCH_REC:KV META_MODE=${'$'}md"
        echo "OE_ARCH_REC:KV META_CACHE_DIGEST=${'$'}cdig"
        out=${'$'}(sh "${'$'}S" "${'$'}tok" "${'$'}md" "${'$'}cdig" recover plan </dev/null 2>&1); rc=${'$'}?
        printf '%s\n' "${'$'}out" | while IFS= read -r l; do
            case "${'$'}l" in [A-Z0-9_]*=*) printf 'OE_ARCH_REC:KV %s\n' "${'$'}l" ;; esac
        done
        echo "OE_ARCH_REC:END ${'$'}rc"
    """.trimIndent() + "\n"

    internal fun buildActionCommand(
        action: String,
        runToken: String,
        mode: String,
        cacheDigest: String,
        expectedOpId: String,
    ): String {
        validate(action, expectedOpId)
        require(hex32.matches(runToken)) { "invalid runToken" }
        require(mode in validModes) { "invalid mode" }
        require(cacheDigest == "none" || hex64.matches(cacheDigest)) { "invalid cacheDigest" }
        val subcmd = when (action) {
            "cleanup" -> "recover cleanup"
            "resume" -> "recover execute"
            "verify_backup" -> "rollback_meta verify"
            else -> throw IllegalArgumentException("unsupported action: $action")
        }
        return """
            set -u
            S='$SCRIPT_PATH'
            rcf=${'$'}(mktemp /tmp/oe-arch-rec-rc.XXXXXX 2>/dev/null || printf '')
            if [ -z "${'$'}rcf" ]; then
                echo OE_ARCH_REC:ACT_BEGIN
                echo 'OE_ARCH_REC:ACT_END 1'
                exit 1
            fi
            echo OE_ARCH_REC:ACT_BEGIN
            (
                W0207_EXPECTED_OP_ID='$expectedOpId' sh "${'$'}S" '$runToken' '$mode' '$cacheDigest' $subcmd </dev/null 2>&1
                printf '%s\n' "${'$'}?" > "${'$'}rcf"
            ) | while IFS= read -r l || [ -n "${'$'}l" ]; do
                case "${'$'}l" in [A-Z0-9_]*=*) printf 'OE_ARCH_REC:AKV %s\n' "${'$'}l" ;; esac
            done
            rc=${'$'}(cat "${'$'}rcf" 2>/dev/null || echo 1)
            rm -f -- "${'$'}rcf"
            case "${'$'}rc" in ''|*[!0-9]*) rc=1 ;; esac
            echo "OE_ARCH_REC:ACT_END ${'$'}rc"
        """.trimIndent() + "\n"
    }

    /**
     * Runs read-only inspection first; if [action] is a mutation (`cleanup`, `resume`,
     * `verify_backup`), validates that the live state still allows it and matches
     * [expectedOpId] before invoking the real `w0207_arch_guest.sh` subcommand, then
     * re-reads live state so UI always reflects truth from disk.
     */
    fun exchange(
        input: InputStream,
        output: OutputStream,
        instanceId: String,
        generation: String,
        action: String,
        expectedOpId: String?,
        onProgress: ((Map<String, String>) -> Unit)? = null,
        confirmedSnapshot: Snapshot? = null,
        current: () -> Boolean,
    ): Snapshot {
        validate(action, expectedOpId)
        val reader = input.buffered()
        var remaining = 256 * 1024
        fun readLine(): String {
            val sb = StringBuilder()
            while (--remaining >= 0 && sb.length < 2048) {
                when (val b = reader.read()) {
                    -1 -> error("pty closed")
                    10 -> return sb.toString()
                    13 -> Unit
                    else -> sb.append(b.toChar())
                }
            }
            error("pty reply overflow")
        }
        fun send(cmd: String) {
            check(!Thread.currentThread().isInterrupted && current())
            output.write(cmd.toByteArray(Charsets.US_ASCII))
            output.flush()
        }
        fun runInspect(): Pair<Int, Map<String, String>> {
            send(buildReadOnlyInspectCommand())
            while (readLine() != "OE_ARCH_REC:BEGIN") {
                // Skip shell prompt chatter.
            }
            val kv = linkedMapOf<String, String>()
            while (true) {
                val line = readLine()
                when {
                    line.startsWith("OE_ARCH_REC:END ") -> {
                        val rc = line.removePrefix("OE_ARCH_REC:END ").trim().toIntOrNull() ?: 1
                        return rc to kv
                    }
                    line.startsWith("OE_ARCH_REC:KV ") -> {
                        val body = line.removePrefix("OE_ARCH_REC:KV ")
                        val eq = body.indexOf('=')
                        check(eq > 0 && kv.put(body.substring(0, eq), body.substring(eq + 1)) == null)
                    }
                }
            }
        }

        send(PREPARE)
        while (readLine() != "OE_ARCH_REC:READY") {
            // Skip login banner before stty -echo.
        }

        val (inspectRc, preKv) = runInspect()
        val preSnapshot = classifySnapshot(instanceId, generation, inspectRc, preKv, null, null, null)
        if (action == "inspect") {
            return preSnapshot
        }

        // Fail-closed revalidation before mutating: never blindly execute on stale UI state.
        if (confirmedSnapshot != null && !confirmedSnapshot.stillAuthorizes(preSnapshot, action)) {
            return preSnapshot.copy(
                lastAction = action,
                lastActionSucceeded = false,
                lastActionSummary = "确认已过期，事务状态或缓存已变化。请重新只读检查后再确认。",
                allowedActions = emptyList(),
            )
        }
        if (action !in preSnapshot.allowedActions) {
            return preSnapshot.copy(
                lastAction = action,
                lastActionSucceeded = false,
                lastActionSummary = preSnapshot.refusalReason
                    ?: "当前状态不允许执行该操作，已保持只读未改动。",
            )
        }
        if (expectedOpId == null || preSnapshot.operationId != expectedOpId) {
            return preSnapshot.copy(
                lastAction = action,
                lastActionSucceeded = false,
                lastActionSummary = "事务标识已变化（当前为 ${preSnapshot.operationId ?: "无"}），已拒绝重复提交。",
            )
        }
        val runToken = preKv["META_RUN_TOKEN"] ?: ""
        val mode = preKv["META_MODE"] ?: ""
        val cacheDigest = preKv["META_CACHE_DIGEST"] ?: "none"
        if (!hex32.matches(runToken) || mode !in validModes || (cacheDigest != "none" && !hex64.matches(cacheDigest))) {
            return preSnapshot.copy(
                lastAction = action,
                lastActionSucceeded = false,
                lastActionSummary = "事务元数据缺少有效身份凭据，已保持只读。",
            )
        }

        send(buildActionCommand(action, runToken, mode, cacheDigest, expectedOpId))
        while (readLine() != "OE_ARCH_REC:ACT_BEGIN") {
            // Wait for action header.
        }
        val actKv = linkedMapOf<String, String>()
        var actRc = 1
        onProgress?.invoke(emptyMap())
        while (true) {
            val line = readLine()
            when {
                line.startsWith("OE_ARCH_REC:ACT_END ") -> {
                    actRc = line.removePrefix("OE_ARCH_REC:ACT_END ").trim().toIntOrNull() ?: 1
                    break
                }
                line.startsWith("OE_ARCH_REC:AKV ") -> {
                    val body = line.removePrefix("OE_ARCH_REC:AKV ")
                    val eq = body.indexOf('=')
                    if (eq > 0) {
                        val key = body.substring(0, eq)
                        val value = body.substring(eq + 1)
                        actKv[key] = value
                        // Preserve the aggregate for final verification only. Replaying
                        // old attempts here can move the live stage backwards.
                        onProgress?.invoke(mapOf(key to value))
                    }
                }
            }
        }
        val (postRc, postKv) = runInspect()
        val post = classifySnapshot(instanceId, generation, postRc, postKv, null, null, null)
        val validInspection = postRc == 0 ||
            (action == "verify_backup" && action in post.allowedActions)
        val sameTransaction = validInspection && post.stateValid && post.operationId == expectedOpId &&
            postKv["META_RUN_TOKEN"] == runToken && postKv["META_MODE"] == mode &&
            postKv["META_CACHE_DIGEST"] == cacheDigest && postKv["DB_LOCK_PRESENT"] == "0"
        val confirmed = actRc == 0 && sameTransaction && when (action) {
            "resume" -> post.stage == "FINALIZED" && post.installCompleted &&
                post.category == Category.COMPLETED && post.installEverStarted &&
                postKv["FAILURE_REASON"] == "NONE" && postKv["RETRY_SAFE"] == "0" &&
                actKv["OPERATION_ID"] == expectedOpId && actKv["UPGRADE_FINAL_STAGE"] == "FINALIZED" &&
                post.verifiedPackages > 0 && post.verifiedPackages == post.plannedPackages &&
                actKv["VERIFIED_PACKAGES"]?.toIntOrNull() == post.verifiedPackages
            "cleanup" -> actKv["RECOVERY_RESULT"] == "CLEANUP_ONLY_OK" &&
                actKv["OPERATION_ID"] == expectedOpId && post.stage == preSnapshot.stage &&
                postKv["PARTIAL_FILE_COUNT"] == "0" && actKv["REMAINING_PART_FILES"] == "0"
            "verify_backup" -> actKv["METADATA_BACKUP_VERIFIED"] == "1" &&
                actKv["READ_ONLY"] == "1" && post.stage == preSnapshot.stage && post.backupReady
            else -> false
        }
        return post.copy(
            lastAction = action,
            lastActionSucceeded = confirmed,
            lastActionSummary = if (confirmed || actRc != 0) summarizeActionResult(action, actRc, actKv)
                else "操作回执与复查结果未能相互印证，请重新只读检查。",
            allowedActions = if (confirmed) post.allowedActions else emptyList(),
        )
    }

    internal fun summarizeActionResult(action: String, rc: Int, kv: Map<String, String>): String = when (action) {
        "cleanup" -> if (rc == 0) {
            val cleaned = kv["CLEANED_PART_FILES"] ?: "0"
            val preserved = kv["PRESERVED_CACHE_PACKAGES"] ?: "0"
            "仅清理了 $cleaned 个残片文件，保留 $preserved 个完整缓存包（未执行升级）。"
        } else {
            "残片清理失败（${kv["FAILURE_REASON"] ?: "PART_CLEANUP_FAILED"}），未改动系统。"
        }
        "resume" -> if (rc == 0) {
            fun count(key: String) = kv[key]?.toIntOrNull()?.takeIf { it >= 0 }?.toString() ?: "待核实"
            "复用完整包 ${count("DOWNLOAD_REUSED_CACHED_PACKAGES")} 个，新下载 ${count("DOWNLOAD_ADDED_PACKAGES")} 个，" +
                "仅补签名 ${count("DOWNLOAD_SIGNATURE_ONLY")} 个，未确认 ${count("DOWNLOAD_UNCONFIRMED_PACKAGES")} 个。"
        } else {
            "续跑未完成（${kv["FAILURE_REASON"] ?: "rc=$rc"}），请查看最新状态与恢复建议。"
        }
        "verify_backup" -> {
            val status = kv["ROLLBACK_STATUS"] ?: "UNKNOWN"
            if (rc == 0 && kv["METADATA_BACKUP_VERIFIED"] == "1") "配置与元数据校验通过。整盘冷备需单独核验。"
            else "备份校验未通过（$status），请使用宿主侧完整冷备恢复。"
        }
        else -> "操作退出码 $rc"
    }

    internal fun classifySnapshot(
        instanceId: String,
        generation: String,
        inspectRc: Int,
        kv: Map<String, String>,
        lastAction: String?,
        lastActionSucceeded: Boolean?,
        lastActionSummary: String?,
    ): Snapshot {
        if (kv["SCRIPT_PRESENT"] == "0") {
            return unsupportedSnapshot(
                instanceId,
                generation,
                "此 Arch 实例未装载 QA 升级恢复脚本（$SCRIPT_PATH）。",
            ).copy(power = if (inspectRc == 0 && kv["IDLE_SEED"] == "1") Power.ALLOW else Power.DENY)
        }
        val freeKib = kv["FREE_SPACE_AVAILABLE_KIB"]?.toLongOrNull()
            ?: kv["HOST_DF_AVAIL_KIB"]?.toLongOrNull()
        val reqKib = kv["FREE_SPACE_REQUIRED_KIB"]?.toLongOrNull()
        val cacheDirKib = kv["CACHE_DIR_KIB"]?.toLongOrNull()
        val refreshedAtUtc = kv["INSPECTED_AT_UTC"]?.takeIf { it.isNotBlank() && it != "unknown" }
            ?: Instant.now().toString()
        val stateUpdatedAtUtc = kv["STATE_UPDATED_AT_UTC"]?.takeIf { it.isNotBlank() && it != "unknown" }
        val plannedPkgs = kv["PLANNED_PACKAGE_COUNT"]?.toIntOrNull()
            ?: kv["PLAN_LINE_COUNT"]?.toIntOrNull() ?: 0
        val dbLock = kv["DB_LOCK_PRESENT"] == "1"

        if (kv["STATE_FILE_PRESENT"] == "0" || kv["UPGRADE_STATE_STAGE"] == "UNINITIALIZED") {
            return Snapshot(
                instanceId = instanceId,
                sessionGeneration = generation,
                qaOnly = true,
                category = Category.UNINITIALIZED,
                stateValid = false,
                operationId = null,
                stage = "UNINITIALIZED",
                phaseClass = "init",
                failureReason = "NONE",
                abruptExitVerified = false,
                inferredFailureReason = null,
                retrySafe = false,
                installStarted = false,
                installEverStarted = false,
                installCompleted = false,
                dbLockPresent = dbLock,
                verifiedPackages = 0,
                plannedPackages = plannedPkgs,
                cachedPackages = 0,
                plannedCachedPackages = 0,
                partialFiles = 0,
                freeSpaceKib = freeKib,
                requiredSpaceKib = reqKib,
                cacheDirKib = cacheDirKib,
                backupReady = false,
                backupKind = "none",
                recoveryAction = if (dbLock) "INSPECT_LOCK_AND_PROCESS" else "NONE",
                remainingWork = "none",
                refusalReason = if (dbLock) "检测到 /var/lib/pacman/db.lck，禁止盲目删除锁文件。" else null,
                nextStep = if (dbLock) "请先在终端确认无存活 pacman 进程并排查事务状态。"
                else "当前无进行中的 Arch 升级事务。",
                allowedActions = emptyList(),
                lastAction = lastAction,
                lastActionSucceeded = lastActionSucceeded,
                lastActionSummary = lastActionSummary,
                stateUpdatedAtUtc = stateUpdatedAtUtc,
                refreshedAtUtc = refreshedAtUtc,
                cancellable = false,
                power = if (inspectRc == 0 && !dbLock && kv["IDLE_SEED"] == "1") Power.ALLOW else Power.DENY,
            )
        }

        val stateValid = kv["STATE_VALID"] == "1"
        val stage = kv["UPGRADE_STATE_STAGE"] ?: "INVALID"
        val phaseClass = kv["UPGRADE_PHASE_CLASS"] ?: "unknown"
        val failure = kv["FAILURE_REASON"] ?: if (inspectRc == 0) "NONE" else "CORRUPT_STATE"
        val abruptVerified = kv["ABRUPT_EXIT_VERIFIED"] == "1"
        val inferred = kv["INFERRED_FAILURE_REASON"]?.takeIf { it.isNotBlank() && it != "NONE" }
        val retrySafe = inspectRc == 0 && kv["RETRY_SAFE"] == "1"
        val installStarted = kv["INSTALL_STARTED"] == "1"
        val installEverStarted = kv["INSTALL_EVER_STARTED"] == "1"
        val installCompleted = kv["INSTALL_COMPLETED"] == "1"
        val verifiedPkgs = kv["VERIFIED_PACKAGES"]?.toIntOrNull() ?: 0
        val cachedPkgs = kv["CACHED_PACKAGE_COUNT"]?.toIntOrNull() ?: 0
        val plannedCachedPkgs = kv["PLANNED_CACHED_PACKAGES"]?.toIntOrNull() ?: 0
        val partialFiles = kv["PARTIAL_FILE_COUNT"]?.toIntOrNull() ?: 0
        val backupKind = kv["BACKUP_KIND"] ?: "none"
        val backupReady = kv["BACKUP_READY"] == "1" && backupKind == "config_and_metadata"
        val recoveryAction = kv["RECOVERY_ACTION"] ?: "INSPECT_STATE"
        val remainingWork = kv["REMAINING_WORK"] ?: "none"
        val opId = kv["OPERATION_ID"]?.takeIf { hex32.matches(it) }
        val runner = kv["RUNNER_STATUS"]
        val active = inspectRc == 1 && runner == "ACTIVE" && failure == "UPGRADE_PROCESS_ACTIVE" &&
            kv["RETRY_SAFE"] == "0" && kv["INSTALL_COMPLETED"] == "0" &&
            (stage in preInstallStages && phaseClass == "download" && !installStarted && !installEverStarted ||
                stage in setOf("INSTALL_UPGRADE", "INSTALL_PROBE", "POST_CHECK") &&
                installStarted && installEverStarted)
        val idle = runner in setOf("ABSENT", "STALE") && kv["PACMAN_ACTIVE"] == "0" &&
            kv["DB_LOCK_PRESENT"] == "0"
        val publicationInterrupted = inspectRc == 1 && !stateValid && opId != null && idle &&
            failure == "STATE_COMMIT_INCOMPLETE" && kv["READ_ONLY"] == "1" &&
            kv["RETRY_SAFE"] == "0" && kv["POWER_GRACEFUL_ONLY"] == "1"
        // recover plan deliberately exits 1 for an interrupted installation.
        // Only the read-only metadata check may proceed on this exact receipt.
        val interrupted = inspectRc == 1 && stateValid && opId != null &&
            failure == "INTERRUPTED_TRANSACTION" &&
            (phaseClass == "transaction" && stage in setOf("INSTALL_UPGRADE", "INSTALL_PROBE", "FAILED") ||
                phaseClass == "post" && stage in setOf("POST_CHECK", "FAILED")) &&
            installStarted && installEverStarted && kv["INSTALL_COMPLETED"] == "0" &&
            kv["DB_LOCK_PRESENT"] == "0" && kv["RETRY_SAFE"] == "0" &&
            recoveryAction == "RESTORE_BACKUP"
        val diagnostic = interrupted && backupReady && phaseClass == "transaction"

        val category: Category
        val refusal: String?
        val nextStep: String
        val actions = mutableListOf<String>()

        when {
            publicationInterrupted -> {
                category = Category.INSTALL_STATE_UNKNOWN
                refusal = "状态未完整写入，不能继续升级或清理临时文件。"
                nextStep = "已确认进程退出且无数据库锁。请正常关机，保留原卷并核对独立整盘冷备。"
            }
            !stateValid || opId == null -> {
                category = Category.INSTALL_STATE_UNKNOWN
                refusal = "状态校验失败（$failure）：已只读中止，未修改任何文件。"
                nextStep = "请先在终端只读检查状态文件，或通过宿主侧完整冷备恢复。"
            }
            active -> {
                category = Category.RUNNING
                refusal = null
                nextStep = if (installStarted) "正在写入系统，请勿停止、重启或删除数据库锁。"
                    else "升级进程仍在运行，请等待完成。不要重复提交或删除数据库锁。"
            }
            runner == "UNVERIFIED" || runner == "ACTIVE" || kv["PACMAN_ACTIVE"] == "1" -> {
                category = Category.INSTALL_STATE_UNKNOWN
                refusal = "未能确认升级进程的归属或状态，已阻止操作。"
                nextStep = "请等待并重新检查，勿停止、重启或删除数据库锁。"
            }
            inspectRc == 0 && !dbLock && (stage == "FINALIZED" && installCompleted && installEverStarted ||
                stage == "CONFIG_RESTORED" || stage == "ROLLED_BACK") -> {
                category = Category.COMPLETED
                refusal = null
                nextStep = if (stage == "FINALIZED") {
                    "本轮升级事务已安全完成，重复执行恢复为幂等空操作。"
                } else {
                    "配置已恢复至终态（$stage），无需重复恢复。"
                }
            }
            dbLock -> {
                category = Category.INSTALL_STATE_UNKNOWN
                refusal = if (runner == "STALE") "升级进程已失联，数据库锁仍在。禁止重试或删除 db.lck。"
                    else "检测到 pacman 数据库锁（db.lck），禁止自动重试或强删 db.lck。"
                nextStep = "先确认 pacman 进程已完全退出并核对系统状态，必要时通过宿主冷备还原。"
            }
            installStarted || installEverStarted || phaseClass == "transaction" -> {
                category = if (backupReady) Category.METADATA_ONLY else Category.INSTALL_STATE_UNKNOWN
                refusal = "已进入安装阶段（$stage），禁止盲目重跑 pacman -Su。"
                nextStep = if (backupReady) {
                    "配置与元数据不能还原整盘。请停机并核对宿主外部冷备后再恢复。"
                } else {
                    "安装阶段状态不明且缺少备份标记，请停机并通过宿主外部冷备恢复。"
                }
                if (backupReady) actions += "verify_backup"
            }
            retrySafe && phaseClass == "download" && stage in preInstallStages &&
                !(freeKib != null && reqKib != null && freeKib < reqKib) &&
                when (failure) {
                    "MIRROR_UNREACHABLE" -> recoveryAction == "CHECK_MIRROR_OR_TLS"
                    "REPOSITORY_DRIFT" -> recoveryAction == "REFRESH_AND_REPLAN"
                    "NONE" -> abruptVerified && recoveryAction == "RETRY_DOWNLOAD"
                    "PROCESS_KILLED", "USER_CANCELLED", "DOWNLOAD_INTERRUPTED", "TRUNCATED_DOWNLOAD" ->
                        kv["RECOVERY_ACTION"] == null || recoveryAction == "RETRY_DOWNLOAD"
                    else -> false
                } && kv["INSTALL_STARTED"] == "0" &&
                kv["INSTALL_EVER_STARTED"] == "0" && kv["INSTALL_COMPLETED"] == "0" &&
                kv["DB_LOCK_PRESENT"] == "0" && (failure != "NONE" || abruptVerified) -> {
                category = Category.DOWNLOAD_RESUMABLE
                refusal = null
                nextStep = when (failure) {
                    "MIRROR_UNREACHABLE" -> "请先检查网络、DNS 和镜像证书，切勿跳过签名校验。"
                    "REPOSITORY_DRIFT" -> "仓库已变化，继续时将刷新同步库并重新规划。"
                    else -> "已核对本次升级尚未进入安装阶段。"
                }
                if (partialFiles > 0) actions += "cleanup"
                actions += "resume"
                if (backupReady) actions += "verify_backup"
            }
            backupReady -> {
                category = Category.METADATA_ONLY
                refusal = "当前故障（$failure）不支持自动续跑下载。"
                nextStep = "请先只读核验元数据备份，必要时停机并从宿主外部冷备恢复。"
                actions += "verify_backup"
            }
            else -> {
                category = Category.INSTALL_STATE_UNKNOWN
                refusal = "当前状态（$stage / $failure）不满足安全续跑条件，已拒绝自动继续。"
                nextStep = when (recoveryAction) {
                    "FREE_DISK_SPACE" -> "请先释放根盘可用空间，再重新执行只读预检。"
                    "CHECK_MIRROR_OR_TLS" -> "请检查网络、DNS 与 TLS 镜像证书，切勿跳过签名校验。"
                    "REFRESH_AND_REPLAN" -> "仓库元数据已变化，请刷新同步库并重新规划升级。"
                    "INSPECT_CACHE" -> "请先排查软件包缓存中的异常残片或非本事务文件。"
                    "INSPECT_LOCK_AND_PROCESS" -> "请先确认无存活 pacman 进程及 db.lck 锁原因，禁止盲目删锁。"
                    "RESTORE_BACKUP" -> "请正常停机，再由宿主外部冷备核验并还原。"
                    "INSPECT_STATE" -> "请先在终端只读核对状态文件与升级日志，未做任何改动。"
                    else -> "请在终端排查失败日志，或从宿主外部冷备恢复。"
                }
            }
        }
        val cancellable = category == Category.DOWNLOAD_RESUMABLE &&
            !installStarted && !installEverStarted && !installCompleted &&
            phaseClass == "download" &&
            stage !in setOf("INSTALL_UPGRADE", "INSTALL_PROBE", "FINALIZED", "CONFIG_RESTORED", "ROLLED_BACK")

        return Snapshot(
            instanceId = instanceId,
            sessionGeneration = generation,
            qaOnly = true,
            category = category,
            stateValid = stateValid,
            operationId = opId,
            stage = stage,
            phaseClass = phaseClass,
            failureReason = failure,
            abruptExitVerified = abruptVerified,
            inferredFailureReason = inferred,
            retrySafe = retrySafe,
            installStarted = installStarted,
            installEverStarted = installEverStarted,
            installCompleted = installCompleted,
            dbLockPresent = dbLock,
            verifiedPackages = verifiedPkgs,
            plannedPackages = plannedPkgs,
            cachedPackages = cachedPkgs,
            plannedCachedPackages = plannedCachedPkgs,
            partialFiles = partialFiles,
            freeSpaceKib = freeKib,
            requiredSpaceKib = reqKib,
            cacheDirKib = cacheDirKib,
            backupReady = backupReady,
            backupKind = backupKind,
            recoveryAction = recoveryAction,
            remainingWork = remainingWork,
            refusalReason = refusal,
            nextStep = nextStep,
            allowedActions = when {
                inspectRc == 0 -> actions
                diagnostic -> listOf("verify_backup")
                else -> emptyList()
            },
            lastAction = lastAction,
            lastActionSucceeded = lastActionSucceeded,
            lastActionSummary = lastActionSummary,
            stateUpdatedAtUtc = stateUpdatedAtUtc,
            refreshedAtUtc = refreshedAtUtc,
            cancellable = cancellable,
            inFlight = category == Category.RUNNING,
            activeAction = if (category == Category.RUNNING) "resume" else null,
            power = when {
                !idle || opId == null -> Power.DENY
                publicationInterrupted || interrupted -> Power.SHUTDOWN_ONLY
                stateValid && inspectRc == 0 && stage == "FAILED" && phaseClass == "download" &&
                    kv["INSTALL_STARTED"] == "0" && kv["INSTALL_EVER_STARTED"] == "0" &&
                    kv["INSTALL_COMPLETED"] == "0" && kv["RETRY_SAFE"] == "0" &&
                    failure in setOf("LOW_DISK_SPACE", "BAD_SIGNATURE", "PART_CLEANUP_FAILED",
                        "POLICY_VIOLATION", "CONFIG_CHANGED") -> Power.SHUTDOWN_ONLY
                stateValid && inspectRc == 0 &&
                    (category == Category.COMPLETED || category == Category.DOWNLOAD_RESUMABLE) -> Power.ALLOW
                else -> Power.DENY
            },
        )
    }

    // A QA operator stages a copy of the independently verified offline volume
    // next to the disposable root. Guest metadata cannot attest a cold backup.
    fun checkColdCopy(snapshot: Snapshot, root: Path): Snapshot {
        val op = snapshot.operationId ?: return snapshot
        if (!snapshot.stateValid || snapshot.inFlight || snapshot.dbLockPresent ||
            snapshot.category != Category.METADATA_ONLY || "verify_backup" !in snapshot.allowedActions ||
            !snapshot.installEverStarted || snapshot.installCompleted ||
            !hex32.matches(op)) return snapshot
        val copy = root.resolveSibling("${root.fileName}.$op.cold")
        val manifest = copy.resolveSibling("${copy.fileName}.sha256")
        if (!Files.isRegularFile(copy, NOFOLLOW_LINKS) || !Files.isRegularFile(manifest, NOFOLLOW_LINKS) ||
            Files.isSameFile(root, copy) || Files.size(copy) == 0L || Files.size(copy) != Files.size(root) ||
            Files.size(manifest) !in 64L..66L) return snapshot
        val expected = String(Files.readAllBytes(manifest), Charsets.US_ASCII).trim()
        if (!hex64.matches(expected)) return snapshot
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(copy).use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n == -1) break
                digest.update(buffer, 0, n)
            }
        }
        if (digest.digest().joinToString("") { "%02x".format(it) } != expected) return snapshot
        return snapshot.copy(
            category = Category.BACKUP_RESTORABLE,
            nextStep = "本事务的独立冷备副本与宿主清单一致。请正常停机，再由 QA 将外部冷备还原到新卷。",
            allowedActions = snapshot.allowedActions.filter { it == "verify_backup" },
        )
    }
}
