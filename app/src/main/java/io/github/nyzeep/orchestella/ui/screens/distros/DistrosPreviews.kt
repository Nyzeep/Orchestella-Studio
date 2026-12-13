package io.github.nyzeep.orchestella.ui.screens.distros

import io.github.nyzeep.orchestella.ui.screens.wizard.AvailabilityTier
import io.github.nyzeep.orchestella.ui.screens.wizard.DecisionAvailability
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import io.github.nyzeep.orchestella.ExecutionStrategyPresentation
import io.github.nyzeep.orchestella.UmlRootfsCardState
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.theme.AppTheme
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog

/**
 * 发行版页的公开渠道和隔离 QA 静态样本。目录来自 `DistroCatalogRegistry.createDefault()`，
 * 推荐和下载状态取固定展示值，预览与截图可复现。
 */
internal object DistrosPreviewStates {

    private val catalog = DistroCatalogRegistry.createDefault()

    private val fullProfile = DistroRuntimeRecommendation(
        identity = ExecutionStrategyPresentation.forStrategy(
            ExecutionStrategy.USER_MODE_KERNEL,
            kernelProfile = "full-smp-arm64",
        ),
        reason = "4 KB 物理设备与当前启动选项通过隔离 QA 验证。",
        availability = DecisionAvailability(AvailabilityTier.Verified, "本地镜像校验通过，配置预算充足。"),
    )
    private val compatibility = DistroRuntimeRecommendation(
        identity = ExecutionStrategyPresentation.forStrategy(ExecutionStrategy.SOFTWARE_VIRTUALIZATION),
        reason = "此发行版的完整档尚未通过验收。新建实例建议使用兼容策略。",
        availability = DecisionAvailability(AvailabilityTier.Compatibility, "软件模拟；速度可能低于原生执行。"),
    )
    private val publicRecommendation = compatibility.copy(
        reason = "当前设备在公开通道使用兼容策略。完整档仅在 4 KB 物理设备的隔离 QA 通道开放。",
    )

    private val umlNotReady = UmlRootfsCardState.CardModel(
        UmlRootfsCardState.Phase.NOT_READY,
        UmlRootfsCardState.CardModel.PROGRESS_INDETERMINATE,
        null,
        0,
        false,
    )

    val publicCatalog: DistrosUiState = DistrosUiState.from(
        catalog = catalog,
        umlModel = umlNotReady,
        compileBridgeWired = true,
        recommendedRuntime = publicRecommendation.identity,
        recommendationReason = publicRecommendation.reason,
        distroRecommendations = catalog.listAll().associate { it.id() to publicRecommendation },
    )

    val collapsed: DistrosUiState = DistrosUiState.from(
        catalog = catalog,
        umlModel = umlNotReady,
        compileBridgeWired = true,
        recommendedRuntime = fullProfile.identity,
        recommendationReason = "Ubuntu 24.04 · ${fullProfile.reason}",
        distroRecommendations = catalog.listAll().associate { manifest ->
            val id = manifest.id()
            id to if (id == "ubuntu" || id == "debian") fullProfile else compatibility
        },
    )

    val expanded: DistrosUiState = collapsed

    val empty: DistrosUiState = DistrosUiState(distros = emptyList(), uml = null)
}

@Composable
private fun DistrosPreview(
    theme: AppTheme,
    state: DistrosUiState,
    initialExpandedId: String? = null,
) {
    Oe3Theme(theme = theme) {
        DistrosScreen(
            state = state,
            actions = DistrosActions(),
            initialExpandedId = initialExpandedId,
        )
    }
}

@Preview(
    name = "Collapsed · Dark",
    group = "distros",
    widthDp = 393,
    heightDp = 1400,
    showBackground = true,
)
@Composable
fun DistrosCollapsedDarkPreview() {
    DistrosPreview(theme = ThemeCatalog.moonshotDark, state = DistrosPreviewStates.publicCatalog)
}

@Preview(
    name = "Expanded · Dark",
    group = "distros",
    widthDp = 393,
    heightDp = 1400,
    showBackground = true,
)
@Composable
fun DistrosExpandedDarkPreview() {
    DistrosPreview(
        theme = ThemeCatalog.moonshotDark,
        state = DistrosPreviewStates.expanded,
        initialExpandedId = "ubuntu",
    )
}

@Preview(
    name = "Empty · Dark",
    group = "distros",
    widthDp = 393,
    heightDp = 1400,
    showBackground = true,
)
@Composable
fun DistrosEmptyDarkPreview() {
    DistrosPreview(theme = ThemeCatalog.moonshotDark, state = DistrosPreviewStates.empty)
}
