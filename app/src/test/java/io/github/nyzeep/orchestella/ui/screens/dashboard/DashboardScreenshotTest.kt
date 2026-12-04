package io.github.nyzeep.orchestella.ui.screens.dashboard

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.nyzeep.orchestella.ExecutionStrategyPresentation
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.theme.AppTheme
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 工作站页截图（UI3-11A 补录，UI-09 扩充）：概览态（有实例）暗/亮 + 编辑态
 * 暗色，共三张。
 *
 * golden 收进 `src/test/screenshots/ui3/dashboard/`，命名与 UI3-06/08 的
 * `<state>-<mode>` 约定一致；样本用静态 [DashboardUiState] 展示 UML 新建推荐和
 * 正在运行的 QEMU 主实例。动作全为空实现，动效关闭，编辑态用显式的内存
 * [DashboardEditState]，不读真实偏好。页面未暴露 screen testTag，
 * 按既有约定捕获整窗根节点（UI3-06 同款）。
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w393dp-h1080dp-mdpi")
class DashboardScreenshotTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun overviewDark() {
        capture("overview-dark", ThemeCatalog.moonshotDark, editing = false)
    }

    @Test
    fun overviewLight() {
        capture("overview-light", ThemeCatalog.moonshotLight, editing = false)
    }

    @Test
    fun editingDark() {
        capture("editing-dark", ThemeCatalog.moonshotDark, editing = true)
    }

    private fun capture(name: String, theme: AppTheme, editing: Boolean) {
        compose.setContent {
            Oe3Theme(theme = theme, reduceMotion = true) {
                // UI-02 起页面本体透明：页级 golden 必须自己补上壳层背景，
                // 否则 Roborazzi 的白底会让浅色标题消失。
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color(Oe3ThemeValues.colors.background)),
                ) {
                    DashboardScreen(
                        state = dashboardOverviewScreenshotState(),
                        actions = DashboardActions(),
                        edit = DashboardEditState(store = null).apply { setEditing(editing) },
                    )
                }
            }
        }
        compose.onRoot().captureRoboImage(
            "src/test/screenshots/ui3/dashboard/$name.png",
        )
    }
}

private const val GIB = 1024L * 1024L * 1024L

/** 概览样本：设备新建推荐、正在运行的主实例、存储环、指标与最近实例。 */
internal fun dashboardOverviewScreenshotState() = DashboardUiState(
    instanceCount = 3,
    runningCount = 1,
    primary = DashboardInstanceUi(
        id = "golden-ubuntu",
        distroId = "ubuntu",
        name = "Ubuntu 24.04",
        status = DashboardStatus.Running,
        runtimeIdentity = ExecutionStrategyPresentation.forStrategy(ExecutionStrategy.SOFTWARE_VIRTUALIZATION),
        cpuCores = 4,
        ramMb = 4096,
        diskGb = 16,
        canOpenTerminal = true,
    ),
    storage = DashboardStorageUi(
        totalBytes = 128L * GIB,
        usedBytes = 66L * GIB,
        fraction = 0.5156f,
        percent = 52,
    ),
    cpu = DashboardCpuUi(hostCores = 8, instanceCores = 4, fraction = 0.5f, enabled = true),
    ram = DashboardRamUi(
        usedBytes = 5L * GIB,
        totalBytes = 8L * GIB,
        fraction = 0.625f,
        enabled = true,
    ),
    recent = listOf(
        DashboardRecentUi("golden-debian", "debian", "Debian 12", DashboardStatus.Stopped),
        DashboardRecentUi("golden-rocky", "rocky", "Rocky Linux 9", DashboardStatus.Crashed),
    ),
    recommendedRuntime = ExecutionStrategyPresentation.forStrategy(
        ExecutionStrategy.USER_MODE_KERNEL,
        kernelProfile = "full-smp-arm64",
    ),
    recommendationReason = "Ubuntu 24.04 · 4 KB 物理设备通过隔离 QA 验证。",
)
