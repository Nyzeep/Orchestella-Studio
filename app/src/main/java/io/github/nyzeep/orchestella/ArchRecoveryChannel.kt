package io.github.nyzeep.orchestella

import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMethodCodec
import io.github.nyzeep.orchestella.PersistentTerminalSessionPool.StopIntent
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Isolated-QA Flutter MethodChannel exposing real read-only inspection and
 * confirmed recovery actions for Arch Linux ARM UML instances.
 *
 * Strictly confined to isolated QA builds with the full UML profile; standard
 * releases never register this channel. Serializes per-instance mutating
 * operations to prevent duplicate submissions across re-entry, rotation,
 * resume, or double-taps, while serving non-blocking last-confirmed/in-flight
 * progress snapshots to read-only `inspect` calls during long operations.
 */
internal class ArchRecoveryChannel private constructor(
    messenger: BinaryMessenger,
    private val store: InstanceLifecycle.Store,
) {
    private class InstanceSlot {
        val operationLock = ReentrantLock()
        // Issued and consumed only while holding operationLock.
        var inspectionId: String? = null
        @Volatile var activeAction: String? = null
        @Volatile var activeGeneration: String? = null
        @Volatile var activeOperationId: String? = null
        @Volatile var lastSnapshot: ArchRecoveryProtocol.Snapshot? = null
        @Volatile var lastProgressAtUtc: String? = null
        @Volatile var inFlightStage: String? = null
        @Volatile var inFlightInstallStarted: Boolean = false
        @Volatile var inFlightVerifiedPackages: Int? = null
        @Volatile var inFlightCacheKib: Long? = null
    }

    companion object {
        const val CHANNEL_NAME = "orchestella/arch_recovery/v1"
        private val slots = ConcurrentHashMap<String, InstanceSlot>()

        fun attach(messenger: BinaryMessenger, store: InstanceLifecycle.Store): ArchRecoveryChannel? =
            if (BuildConfig.IS_ISOLATED_QA_BUILD && BuildConfig.UML_BUNDLED_FULL_PROFILE) {
                ArchRecoveryChannel(messenger, store)
            } else {
                null
            }
    }

    private val channel = MethodChannel(
        messenger,
        CHANNEL_NAME,
        StandardMethodCodec.INSTANCE,
        // Long-running PTY actions and read-only status requests share a channel.
        // The per-instance lock below protects the PTY, not the messenger queue.
        messenger.makeBackgroundTaskQueue(BinaryMessenger.TaskQueueOptions().setIsSerial(false)),
    )
    @Volatile private var attached = true

    init {
        channel.setMethodCallHandler { call, reply ->
            val instanceId = call.argument<String>("instanceId")
            if (instanceId.isNullOrBlank()) {
                reply.error("BAD_REQUEST", "缺少实例标识", null)
                return@setMethodCallHandler
            }
            val slot = slots.computeIfAbsent(instanceId) { InstanceSlot() }
            if (!slot.operationLock.tryLock()) {
                if (call.method == "inspect") {
                    reply.success(buildInFlightReadout(call, instanceId, slot))
                } else {
                    reply.error("BUSY", "该实例已有恢复检查或操作正在执行，请勿重复提交。", null)
                }
                return@setMethodCallHandler
            }
            try {
                reply.success(handle(call, instanceId, slot))
            } catch (e: ArchPowerGuard.Blocked) {
                reply.error("BUSY", e.message, null)
            } catch (e: IllegalArgumentException) {
                reply.error("BAD_REQUEST", e.message ?: "无效的恢复请求参数", null)
            } catch (_: Exception) {
                reply.error("UNCONFIRMED", "未能确认 Arch 恢复状态，请先刷新只读检查后再决定下一步。", null)
            } finally {
                slot.activeAction = null
                slot.activeGeneration = null
                slot.activeOperationId = null
                slot.inFlightStage = null
                slot.inFlightInstallStarted = false
                slot.inFlightVerifiedPackages = null
                slot.inFlightCacheKib = null
                slot.operationLock.unlock()
            }
        }
    }

    fun detach() {
        attached = false
        channel.setMethodCallHandler(null)
    }

    private fun buildInFlightReadout(
        call: MethodCall,
        instanceId: String,
        slot: InstanceSlot,
    ): Map<String, Any?> {
        val live = ExecutionSessionRegistry.getLiveSession(instanceId)
        val liveGen = live?.holder()?.generation() ?: ""
        val activeAction = slot.activeAction ?: "inspect"
        val now = Instant.now().toString()
        val last = slot.lastSnapshot
        val matched = last != null &&
            last.instanceId == instanceId &&
            liveGen.isNotEmpty() &&
            last.sessionGeneration == liveGen &&
            (slot.activeOperationId == null || last.operationId == slot.activeOperationId)
        val installStarted = (matched && last?.installStarted == true) || slot.inFlightInstallStarted
        val installEverStarted = (matched && last?.installEverStarted == true) || slot.inFlightInstallStarted
        val stage = slot.inFlightStage ?: if (matched) last!!.stage else "UNKNOWN"
        val baseNextStep = when {
            activeAction == "resume" && installStarted ->
                "已进入安装阶段，不可取消；严禁强杀或强删 db.lck，请等待完成后自动复查。"
            activeAction == "resume" ->
                "正在执行同事务续跑（当前数值为上次确认或实时进度，完成后自动复查）。"
            activeAction == "cleanup" -> "正在清理本事务残片，完成后自动复查。"
            activeAction == "verify_backup" -> "正在只读校验备份清单，完成后自动复查。"
            else -> "正在核对最新状态，以下为上次确认快照。"
        }
        val requestedGen = call.argument<String>("sessionGeneration")
        val requestedOp = call.argument<String>("expectedOperationId")
        if (liveGen.isEmpty() || slot.activeGeneration != liveGen ||
            (!requestedGen.isNullOrBlank() && requestedGen != liveGen) ||
            (requestedOp != null && slot.activeOperationId != requestedOp)) {
            return ArchRecoveryProtocol.unsupportedSnapshot(
                instanceId,
                liveGen,
                "会话已重新启动，请重新核对最新状态。",
            ).toChannelMap()
        }
        val snapshot = if (matched) {
            last!!.copy(
                inFlight = true,
                activeAction = activeAction,
                staleSnapshot = true,
                stage = stage,
                installStarted = installStarted,
                installEverStarted = installEverStarted,
                cancellable = false,
                remainingWork = "none",
                refusalReason = null,
                lastActionSummary = null,
                verifiedPackages = slot.inFlightVerifiedPackages ?: last.verifiedPackages,
                cacheDirKib = slot.inFlightCacheKib ?: last.cacheDirKib,
                refreshedAtUtc = slot.lastProgressAtUtc ?: now,
                allowedActions = emptyList(),
                nextStep = baseNextStep,
            )
        } else {
            ArchRecoveryProtocol.Snapshot(
                instanceId = instanceId,
                sessionGeneration = liveGen,
                qaOnly = true,
                category = ArchRecoveryProtocol.Category.UNINITIALIZED,
                stateValid = false,
                operationId = slot.activeOperationId,
                stage = stage,
                phaseClass = if (installStarted) "transaction" else "download",
                failureReason = "NONE",
                abruptExitVerified = false,
                inferredFailureReason = null,
                retrySafe = false,
                installStarted = installStarted,
                installEverStarted = installEverStarted,
                installCompleted = false,
                dbLockPresent = false,
                verifiedPackages = slot.inFlightVerifiedPackages ?: 0,
                plannedPackages = 0,
                cachedPackages = 0,
                plannedCachedPackages = 0,
                partialFiles = 0,
                freeSpaceKib = null,
                requiredSpaceKib = null,
                cacheDirKib = slot.inFlightCacheKib,
                backupReady = false,
                backupKind = "none",
                recoveryAction = "NONE",
                remainingWork = "none",
                refusalReason = null,
                nextStep = baseNextStep,
                allowedActions = emptyList(),
                lastAction = null,
                lastActionSucceeded = null,
                lastActionSummary = null,
                refreshedAtUtc = slot.lastProgressAtUtc ?: now,
                inFlight = true,
                activeAction = activeAction,
                staleSnapshot = true,
                cancellable = false,
            )
        }
        return snapshot.toChannelMap()
    }

    private fun handle(call: MethodCall, instanceId: String, slot: InstanceSlot): Map<String, Any?> {
        val action = call.method
        val expectedOpId = call.argument<String>("expectedOperationId")
        ArchRecoveryProtocol.validate(action, expectedOpId)

        val instance = store.load(instanceId)
        val strategy = instance.executionIdentity().strategy().strategy()
        val live = ExecutionSessionRegistry.getLiveSession(instanceId)
        val generation = live?.holder()?.generation() ?: ""

        if (instance.distro().id() != "arch" || strategy != ExecutionStrategy.USER_MODE_KERNEL) {
            slot.lastSnapshot = null
            return ArchRecoveryProtocol.unsupportedSnapshot(
                instanceId,
                generation,
                "仅隔离 QA 通道的 Arch Linux UML 实例支持受控升级恢复。",
            ).toChannelMap()
        }
        val requestedGen = call.argument<String>("sessionGeneration")
        if (live == null || !live.isAlive) {
            slot.lastSnapshot = null
            return ArchRecoveryProtocol.unsupportedSnapshot(
                instanceId,
                "",
                "实例当前未运行。如需检查或继续升级恢复，请先启动该实例；若已进入安装故障，请先导出/从宿主侧完整冷备恢复。",
            ).toChannelMap()
        }
        val session = live.rawSession()
        if (session !is UmlInstanceLauncher.Session) {
            slot.lastSnapshot = null
            return ArchRecoveryProtocol.unsupportedSnapshot(
                instanceId,
                generation,
                "当前会话不是独立 UML 运行时，不支持 QA 恢复入口。",
            ).toChannelMap()
        }
        if (action != "inspect" && (requestedGen.isNullOrBlank() || requestedGen != generation)) {
            throw IllegalStateException("stale session generation")
        }
        if (slot.lastSnapshot?.sessionGeneration != generation) {
            slot.lastSnapshot = null
        }
        val confirmation = if (action == "inspect") null else {
            val previous = slot.lastSnapshot
            if (slot.inspectionId == null || slot.inspectionId != call.argument<String>("inspectionId") ||
                previous == null || previous.operationId != expectedOpId || action !in previous.allowedActions) {
                throw IllegalArgumentException("确认已过期，请重新只读检查后再确认。")
            }
            previous
        }
        // Never replay an old confirmation after a second read, PTY timeout or error.
        slot.inspectionId = null
        slot.activeAction = action
        slot.activeGeneration = generation
        slot.activeOperationId = expectedOpId ?: slot.lastSnapshot?.operationId
        slot.lastProgressAtUtc = Instant.now().toString()
        fun current() = attached && live.isAlive &&
            ExecutionSessionRegistry.generation(instanceId, session) == generation &&
            !InstanceLaunchGuard.isSuperseded(instanceId, generation) &&
            ExecutionSessionRegistry.stopIntent(instanceId, session) == StopIntent.NONE

        val reservation = if (action == "resume" || action == "cleanup") {
            checkNotNull(ArchPowerGuard.of(session)).reserveUpgrade()
        } else null
        return reservation.use {
            check(current())
            exchange(session, instanceId, generation, action, expectedOpId, confirmation, slot,
                instance.rootVolume(), ::current)
        }
    }

    private fun exchange(
        session: ExecutionSession,
        instanceId: String,
        generation: String,
        action: String,
        expectedOpId: String?,
        confirmation: ArchRecoveryProtocol.Snapshot?,
        slot: InstanceSlot,
        rootVolume: java.nio.file.Path,
        current: () -> Boolean,
    ): Map<String, Any?> {
        val hub = checkNotNull(session.secondaryTerminals()) { "secondary PTY unavailable" }
        val pty = hub.open(132, 32)
        val timeoutSeconds = if (action == "resume") 1800L else 45L
        val task = FutureTask {
            ArchRecoveryProtocol.exchange(
                pty.terminalOutput(),
                pty.terminalInput(),
                instanceId,
                generation,
                action,
                expectedOpId,
                confirmedSnapshot = confirmation,
                onProgress = { progressKv ->
                    slot.lastProgressAtUtc = Instant.now().toString()
                    progressKv["OPERATION_ID"]?.let { check(it == expectedOpId) }
                    progressKv["PACMAN_DOWNLOAD_CACHE_KB"]?.toLongOrNull()?.let {
                        slot.inFlightCacheKib = it
                        if (!slot.inFlightInstallStarted) slot.inFlightStage = "DOWNLOAD"
                    }
                    progressKv["VERIFIED_PACKAGES"]?.toIntOrNull()?.let {
                        slot.inFlightVerifiedPackages = it
                        if (it > 0 && !slot.inFlightInstallStarted) slot.inFlightStage = "VERIFY"
                    }
                    if (progressKv["UPGRADE_STATE_STAGE"] == "VERIFY" && !slot.inFlightInstallStarted) {
                        slot.inFlightStage = "VERIFY"
                    }
                    if (progressKv.containsKey("PACMAN_SYNC_ATTEMPT") && !slot.inFlightInstallStarted) {
                        slot.inFlightStage = "SYNC"
                    }
                    if (progressKv.containsKey("PACMAN_DOWNLOAD_ATTEMPT") && !slot.inFlightInstallStarted) {
                        slot.inFlightStage = "DOWNLOAD"
                    }
                    if (action == "resume" && progressKv["BACKUP_READY"] == "1" && !slot.inFlightInstallStarted) {
                        slot.inFlightStage = "BACKUP"
                    }
                    if (action == "resume" &&
                        (progressKv["INSTALL_STARTED"] == "1" ||
                            progressKv.containsKey("PACMAN_INSTALL_UPGRADE_ATTEMPT") ||
                            progressKv.containsKey("PACMAN_INSTALL_ATTEMPT") ||
                            progressKv.containsKey("UPGRADE_COUNT"))
                    ) {
                        slot.inFlightInstallStarted = true
                        slot.inFlightStage = "INSTALL_UPGRADE"
                    }
                    if (progressKv["UPGRADE_FINAL_STAGE"] == "FINALIZED") {
                        slot.inFlightStage = "FINALIZED"
                    }
                },
                current = current,
            )
        }
        val snapshot = try {
            Thread(task, "arch-recovery-pty").apply { isDaemon = true }.start()
            task.get(timeoutSeconds, TimeUnit.SECONDS)
        } finally {
            task.cancel(true)
            pty.close()
        }
        val verified = ArchRecoveryProtocol.checkColdCopy(snapshot, rootVolume)
        check(current())
        slot.lastSnapshot = verified
        slot.inspectionId = if (verified.allowedActions.isEmpty()) null else UUID.randomUUID().toString()
        return verified.toChannelMap() + ("inspectionId" to slot.inspectionId)
    }
}
