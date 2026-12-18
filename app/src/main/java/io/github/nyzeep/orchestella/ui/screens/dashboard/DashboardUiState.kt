package io.github.nyzeep.orchestella.ui.screens.dashboard

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import io.github.nyzeep.orchestella.ExecutionStrategyPresentation
import io.github.nyzeep.orchestella.ExecutionStrategyPresentation.RuntimeIdentity
import io.github.nyzeep.orchestella.InstanceCardUiModel
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.startup.DashboardSnapshot
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3DistroIcons
import io.github.nyzeep.orchestella.ui.screens.common.StorageFacts

/**
 * 工作站页的纯数据状态。
 *
 * 页面不读 Android Context，也不重新测量任何东西：[from] 只把
 * [DashboardSnapshot]（实例列表、主实例、宿主容量）与 [InstanceCardUiModel]
 * （单实例展示事实）折算成渲染输入。存储数字来自调用方传入的 [StorageFacts]，
 * 生产路径用 [StorageFacts.from] 复用快照里已有的磁盘统计读数，不新增测量。
 */
@Immutable
data class DashboardUiState(
    val instanceCount: Int,
    val runningCount: Int,
    val primary: DashboardInstanceUi?,
    val storage: DashboardStorageUi,
    val cpu: DashboardCpuUi,
    val ram: DashboardRamUi,
    val recent: List<DashboardRecentUi>,
    val recommendedRuntime: RuntimeIdentity? = null,
    val recommendationReason: String? = null,
    val listFailed: Boolean = false,
) {
    val hasInstances: Boolean get() = instanceCount > 0

    companion object {
        fun pickWorkspacePrimary(
            rows: List<InstanceLifecycle.Instance>,
            lastActiveId: String?,
            liveIds: Set<String>,
            blockedIds: Set<String>,
        ): InstanceLifecycle.Instance? {
            val live = rows.filter { it.state() == InstanceLifecycle.State.RUNNING && it.id() in liveIds }
            val candidates = live.ifEmpty {
                rows.filter { it.id() !in blockedIds &&
                    (it.state() == InstanceLifecycle.State.CREATED || it.state() == InstanceLifecycle.State.STOPPED) }
            }
            return candidates.firstOrNull { it.id() == lastActiveId } ?: candidates.maxByOrNull { it.updatedAtMillis() }
                ?: DashboardSnapshot.pickPrimary(rows, lastActiveId)
        }

        /** 最近实例一行最多三条；再多的实例交给实例页。 */
        const val MAX_RECENT = 3

        private const val GIB = 1024L * 1024L * 1024L
        private const val DEFAULT_CORES = 2
        private const val DEFAULT_RAM_MB = 2048
        private const val DEFAULT_DISK_BYTES = 8L * GIB

        /**
         * @param card 主实例的展示模型；来自其他实例或为 null 时按快照自身状态
         *   渲染，避免调用方传错卡片后状态 chip 与实例不符。
         * @param recommendedRuntime 当前设备和通道的新建实例推荐，由向导统一推导。
         * @param recommendationReason 向导给出的推荐条件或回退说明。
         */
        fun from(
            snapshot: DashboardSnapshot,
            card: InstanceCardUiModel?,
            storage: StorageFacts,
            recommendedRuntime: RuntimeIdentity? = null,
            recommendationReason: String? = null,
            liveIds: Set<String> = emptySet(),
            blockedIds: Set<String> = emptySet(),
        ): DashboardUiState {
            val instances = snapshot.instances
            // Do not render a removed/replaced instance if a caller supplies inconsistent snapshot fields.
            val primary = snapshot.primary?.let { chosen ->
                instances.firstOrNull { it.id() == chosen.id() }
            } ?: DashboardSnapshot.pickPrimary(instances, null)
            // 同一实例的卡也可能是上一轮状态的快照（3 秒刷新期间实例刚被停止/崩溃），
            // 因此卡必须与实例状态一致才可采信；否则整体回退到快照事实。
            val primaryCard = card?.takeIf { model ->
                primary != null &&
                    model.instanceId == primary.id() &&
                    model.state == primary.state()
            }
            val primaryUi = primary?.let { instance ->
                val hardware = instance.hardwareConfig()
                val workspace = WorkspaceInstanceStatus.of(instance.state(),
                    live = instance.id() in liveIds && primaryCard?.canOpenTerminal == true,
                    blocked = instance.id() in blockedIds)
                DashboardInstanceUi(
                    workspace = workspace,
                    canLaunch = workspace == WorkspaceInstanceStatus.Offline && primaryCard?.canLaunch == true,
                    canOpenDesktop = workspace == WorkspaceInstanceStatus.Running && primaryCard?.canLaunchDesktop == true,
                    id = instance.id(),
                    distroId = instance.distro().id(),
                    name = instanceName(instance),
                    status = DashboardStatus.of(instance.state()),
                    runtimeIdentity = primaryCard?.runtimeIdentity
                        ?: ExecutionStrategyPresentation.forInstance(instance, null),
                    cpuCores = primaryCard?.cpuCores ?: hardware?.cpuCores() ?: DEFAULT_CORES,
                    ramMb = primaryCard?.ramMb ?: hardware?.ramMegabytes() ?: DEFAULT_RAM_MB,
                    diskGb = primaryCard?.diskGb
                        ?: ((hardware?.diskCapacityBytes() ?: DEFAULT_DISK_BYTES) / GIB).toInt(),
                    canOpenTerminal = workspace == WorkspaceInstanceStatus.Running,
                )
            }

            val hostCores = snapshot.hardwareProfile.totalCores().coerceAtLeast(1)
            val instanceCores = primaryUi?.cpuCores ?: 0
            val cpuFraction = if (primaryUi == null) {
                0f
            } else {
                (instanceCores.toFloat() / hostCores).coerceIn(0f, 1f)
            }

            val ramTotal = snapshot.hardwareProfile.totalRamBytes().coerceAtLeast(0L)
            val ramAvailable = snapshot.hardwareProfile.availRamBytes().coerceIn(0L, ramTotal)
            val ramUsed = if (primaryUi == null) 0L else ramTotal - ramAvailable
            val ramFraction = if (primaryUi == null || ramTotal <= 0L) {
                0f
            } else {
                (ramUsed.toFloat() / ramTotal).coerceIn(0f, 1f)
            }

            val recent = instances
                .asSequence()
                .filter { it.id() != primary?.id() }
                .sortedByDescending { it.updatedAtMillis() }
                .take(MAX_RECENT)
                .map { instance ->
                    DashboardRecentUi(
                        id = instance.id(),
                        distroId = instance.distro().id(),
                        name = instanceName(instance),
                        status = DashboardStatus.of(instance.state()),
                        workspace = WorkspaceInstanceStatus.of(instance.state(), instance.id() in liveIds, instance.id() in blockedIds),
                    )
                }
                .toList()

            return DashboardUiState(
                instanceCount = instances.size,
                runningCount = instances.count { it.state() == InstanceLifecycle.State.RUNNING && it.id() in liveIds },
                listFailed = snapshot.listFailed,
                primary = primaryUi,
                storage = DashboardStorageUi(
                    totalBytes = storage.totalBytes.coerceAtLeast(0L),
                    usedBytes = storage.usedBytes,
                    fraction = storage.fraction,
                    percent = storage.usedPercent,
                ),
                cpu = DashboardCpuUi(
                    hostCores = hostCores,
                    instanceCores = instanceCores,
                    fraction = cpuFraction,
                    enabled = primaryUi != null,
                ),
                ram = DashboardRamUi(
                    usedBytes = ramUsed,
                    totalBytes = ramTotal,
                    fraction = ramFraction,
                    enabled = primaryUi != null,
                ),
                recent = recent,
                recommendedRuntime = recommendedRuntime,
                recommendationReason = recommendationReason,
            )
        }

        private fun instanceName(instance: InstanceLifecycle.Instance): String {
            val distroId = instance.distro().id()
            val display = Oe3DistroIcons.brandOf(distroId)?.displayName
                ?: distroId.replaceFirstChar { it.uppercase() }
            val version = instance.distro().version().trim()
            return if (version.isEmpty()) display else "$display $version"
        }
    }
}

/** 主实例卡的展示事实；状态词表见 [DashboardStatus]。 */
@Immutable
data class DashboardInstanceUi(
    val id: String,
    val distroId: String,
    val name: String,
    val status: DashboardStatus,
    val runtimeIdentity: RuntimeIdentity,
    val cpuCores: Int,
    val ramMb: Int,
    val diskGb: Int,
    val canOpenTerminal: Boolean,
    val workspace: WorkspaceInstanceStatus = status.workspace,
    val canLaunch: Boolean = false,
    val canOpenDesktop: Boolean = false,
)

/** 存储环与已用/总量读数的纯数值形式；格式化留给页面。 */
@Immutable
data class DashboardStorageUi(
    val totalBytes: Long,
    val usedBytes: Long,
    val fraction: Float,
    val percent: Int,
)

/** CPU 紧凑卡：实例分配的 vCPU 相对宿主核心数。 */
@Immutable
data class DashboardCpuUi(
    val hostCores: Int,
    val instanceCores: Int,
    val fraction: Float,
    val enabled: Boolean,
)

/** RAM 紧凑卡：宿主已用内存相对总量。 */
@Immutable
data class DashboardRamUi(
    val usedBytes: Long,
    val totalBytes: Long,
    val fraction: Float,
    val enabled: Boolean,
)

/** 最近实例行；点击进入实例详情由 [DashboardActions.openInstance] 承担。 */
@Immutable
data class DashboardRecentUi(
    val id: String,
    val distroId: String,
    val name: String,
    val status: DashboardStatus,
    val workspace: WorkspaceInstanceStatus = status.workspace,
)

/** 状态 chip 的语义权重；颜色只是辅助，文字始终表达状态。 */
enum class DashboardStatusTone { Active, Busy, Idle, Error }

/**
 * 工作站只需要的七个状态词。每个词都带字符串资源，确保 chip 永远有可读文本，
 * 不靠颜色单独表意。
 */
enum class DashboardStatus(
    @StringRes val labelRes: Int,
    val tone: DashboardStatusTone,
) {
    Running(R.string.ui3_dashboard_status_running, DashboardStatusTone.Active),
    Provisioning(R.string.ui3_dashboard_status_provisioning, DashboardStatusTone.Busy),
    Stopped(R.string.ui3_dashboard_status_stopped, DashboardStatusTone.Idle),
    Suspended(R.string.ui3_dashboard_status_suspended, DashboardStatusTone.Idle),
    Interrupted(R.string.ui3_dashboard_status_interrupted, DashboardStatusTone.Error),
    Crashed(R.string.ui3_dashboard_status_crashed, DashboardStatusTone.Error),
    Created(R.string.ui3_dashboard_status_created, DashboardStatusTone.Idle);

    /** 终端入口只对运行中实例开放；其余状态由 chip 文案解释原因。 */
    val canOpenTerminal: Boolean get() = this == Running

    companion object {
        /**
         * Kotlin 2.2 对 Java 枚举做穷尽检查：新增 [InstanceLifecycle.State] 常量会
         * 让这里编译失败，必须先补词表与验收，而不是静默落到某个旧状态。
         */
        fun of(state: InstanceLifecycle.State): DashboardStatus = when (state) {
            InstanceLifecycle.State.RUNNING -> Running
            InstanceLifecycle.State.PROVISIONING -> Provisioning
            InstanceLifecycle.State.STOPPED -> Stopped
            InstanceLifecycle.State.SUSPENDED -> Suspended
            InstanceLifecycle.State.INTERRUPTED -> Interrupted
            InstanceLifecycle.State.CRASHED -> Crashed
            InstanceLifecycle.State.CREATED -> Created
        }
    }
}

/** Operational meaning is separate from the persisted lifecycle word. A disk flag is not a terminal. */
enum class WorkspaceInstanceStatus(val mark: String) {
    Running("●"), Starting("◷"), Paused("Ⅱ"), Offline("○"), NeedsAttention("!"), Unavailable("⊘");

    companion object {
        fun of(state: InstanceLifecycle.State, live: Boolean, blocked: Boolean): WorkspaceInstanceStatus = when {
            state == InstanceLifecycle.State.RUNNING && live -> Running // attaching does not relaunch
            blocked -> Unavailable
            state == InstanceLifecycle.State.RUNNING -> NeedsAttention
            else -> DashboardStatus.of(state).workspace
        }
    }

    @StringRes fun label(lifecycle: DashboardStatus): Int = when {
        this == Unavailable -> R.string.workspace_unavailable
        this == NeedsAttention && lifecycle == DashboardStatus.Running -> R.string.workspace_session_missing
        else -> lifecycle.labelRes
    }
}

val DashboardStatus.workspace: WorkspaceInstanceStatus get() = when (this) {
    DashboardStatus.Running -> WorkspaceInstanceStatus.Running
    DashboardStatus.Provisioning -> WorkspaceInstanceStatus.Starting
    DashboardStatus.Suspended -> WorkspaceInstanceStatus.Paused
    DashboardStatus.Created, DashboardStatus.Stopped -> WorkspaceInstanceStatus.Offline
    DashboardStatus.Interrupted, DashboardStatus.Crashed -> WorkspaceInstanceStatus.NeedsAttention
}
