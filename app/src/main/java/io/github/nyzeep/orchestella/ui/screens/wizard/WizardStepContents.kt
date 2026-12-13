package io.github.nyzeep.orchestella.ui.screens.wizard

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.layout.heightIn
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3GlassTabs
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.animation.shrinkVertically
import androidx.compose.ui.unit.IntSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import io.github.nyzeep.orchestella.DistroMirrorProvisioner.MirrorSource
import io.github.nyzeep.orchestella.ExecutionStrategyPresentation
import io.github.nyzeep.orchestella.GpuDeviceModelProbeOwner
import io.github.nyzeep.orchestella.InstanceCreationWizardModel
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.runtime.capability.GpuCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import io.github.nyzeep.orchestella.runtime.engineqemu.VirglJniBridge
import io.github.nyzeep.orchestella.ui.design.components.OeSlider
import io.github.nyzeep.orchestella.ui.design.tokens.OeShape
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Button
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3ButtonStyle
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Card
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Chip
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Divider
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3RuntimeIdentityBadge
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3Icon
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3Icons
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3SwitchRow
import io.github.nyzeep.orchestella.ui.oe3.components.oe3Color
import io.github.nyzeep.orchestella.ui.oe3.components.oeCardTitleStyle
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3DistroIcons
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Sizes
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Shapes
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Spacing
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3TextRole
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Typography

/**
 * 四步内容（UI-12 步骤 2）。每个可组合件只读 [WizardUiState]，交互以命令
 * 进 [WizardScreenModel]；控件全部走 Oe3 token —— 卡片 24dp、卡内 well 16dp、
 * 胶囊按钮、UI-05 唯一滑块 [OeSlider]、输入框 16dp（shape.md 输入框档）。
 *
 * 宽度适配使用 `weight` / `fillMaxWidth`，单选轨道在窄屏上可滚动。
 */

// ---------------------------------------------------------------------------
// 步骤 1 · 存储与挂载（发行版 + 磁盘配额 + AVF 预检）
// ---------------------------------------------------------------------------

@Composable
fun StorageStepContent(
    state: WizardUiState,
    controller: WizardScreenModel,
    onPickSharedDir: () -> Unit,
) {
    DistroSelectionCard(
        options = state.storage.distroOptions,
        selectedId = state.storage.selectedDistroId,
        onSelect = controller::selectDistro,
    )
    CapabilityIntersectionCard(state)
    ExecutionStrategyCard(state = state, controller = controller)
}

/** 步骤 1 顶部：AVF 平台预检卡（结论行默认收起，详情可展开）。 */
@Composable
private fun WizardAvfCard(state: WizardUiState, controller: WizardScreenModel) {
    val colors = Oe3ThemeValues.colors
    val severityColor = when (state.avf.severity) {
        AvfSeverity.Green -> colorResource(R.color.zone_green)
        AvfSeverity.Yellow -> colorResource(R.color.zone_yellow)
        AvfSeverity.Red -> colorResource(R.color.zone_red)
        AvfSeverity.Neutral -> colors.onSurfaceVariant.oe3Color()
    }
    Oe3Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("wizard:avf-card"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = state.avf.badge,
                style = Oe3Typography.style(Oe3TextRole.BodyStrong),
                color = severityColor,
                modifier = Modifier.weight(1f),
            )
            val expandDesc = stringResource(R.string.wizard_avf_expand_desc)
            Box(
                modifier = Modifier
                    .size(Oe3Sizes.minTouchTarget)
                    .clip(Oe3Shapes.pill)
                    .clickable(role = Role.Button, onClick = controller::toggleAvfDetails)
                    .semantics { contentDescription = expandDesc },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (state.avf.expanded) "▾" else "▸",
                    style = Oe3Typography.style(Oe3TextRole.Body),
                    color = colors.onSurfaceVariant.oe3Color(),
                )
            }
        }
        if (state.avf.summary.isNotBlank()) {
            Spacer(Modifier.height(Oe3Spacing.xxs))
            Text(
                text = state.avf.summary,
                style = Oe3Typography.style(Oe3TextRole.Body),
                color = colors.onSurfaceVariant.oe3Color(),
            )
        }
        val fadeSpec = tween<Float>(
            Oe3ThemeValues.motion.pageFade.durationMillis,
            easing = Oe3ThemeValues.motion.pageFade.easing,
        )
        val expandSpec = tween<IntSize>(
            Oe3ThemeValues.motion.pageFade.durationMillis,
            easing = Oe3ThemeValues.motion.pageFade.easing,
        )
        AnimatedVisibility(
            visible = state.avf.expanded && state.avf.details.isNotEmpty(),
            // 折叠展开动效取页面切换 token（旧 OrchestellaMotion.expand/collapse 的
            // Compose 对应物；减动效下 token 时长归零）。
            enter = expandVertically(expandSpec) + fadeIn(fadeSpec),
            exit = shrinkVertically(expandSpec) + fadeOut(fadeSpec),
        ) {
            Column {
                Spacer(Modifier.height(Oe3Spacing.xs))
                Text(
                    text = state.avf.details,
                    style = Oe3Typography.style(Oe3TextRole.Caption),
                    color = colors.onSurfaceVariant.oe3Color(),
                )
            }
        }
        if (state.avf.fallbackVisible) {
            Spacer(Modifier.height(Oe3Spacing.xs))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(OeShape.md))
                    .background(colors.surfaceHigh.oe3Color())
                    .padding(Oe3Spacing.sm),
            ) {
                Column {
                    Text(
                        text = "启动验证与回退",
                        style = Oe3Typography.style(Oe3TextRole.Caption),
                        color = colors.onSurface.oe3Color(),
                    )
                    Spacer(Modifier.height(Oe3Spacing.xxs))
                    Text(
                        text = "当前仅检查 AVF 平台声明与应用权限。custom VM 在实例启动时验证创建与运行；预检不满足或启动失败时自动回退至 QEMU。",
                        style = Oe3Typography.style(Oe3TextRole.Caption),
                        color = colors.onSurfaceVariant.oe3Color(),
                    )
                }
            }
        }
    }
}

/** 发行版选择卡：卡内 2 列瓦片（卡内块 12dp），选中瓦片 primaryContainer + 对勾。 */
@Composable
private fun DistroSelectionCard(
    options: List<DistroOptionUi>,
    selectedId: String,
    onSelect: (String) -> Unit,
) {
    val colors = Oe3ThemeValues.colors
    var choosing by rememberSaveable { mutableStateOf(false) }
    Oe3Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("wizard:distro-card"),
    ) {
        Text(
            text = stringResource(R.string.wizard_distro_section_title),
            style = oeCardTitleStyle(),
            color = colors.onSurface.oe3Color(),
        )
        Spacer(Modifier.height(Oe3Spacing.sm))
        val tileShape = RoundedCornerShape(Oe3Shapes.sm)
        val visible = if (choosing) options else options.filter { it.id == selectedId }
        visible.forEachIndexed { index, option ->
            val selected = option.id == selectedId
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(tileShape)
                    .background(
                        if (selected) {
                            colors.primaryContainer.oe3Color()
                        } else {
                            colors.surfaceHigh.oe3Color()
                        },
                    )
                    .heightIn(min = 48.dp)
                    .clickable(role = Role.Button) {
                        if (choosing) onSelect(option.id)
                        choosing = !choosing
                    }
                    .padding(Oe3Spacing.sm)
                    .semantics { this.selected = selected },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Oe3Icon(
                    image = Oe3DistroIcons.of(option.id),
                    contentDescription = null,
                    modifier = Modifier.size(28.dp),
                )
                Spacer(Modifier.width(Oe3Spacing.sm))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = option.name,
                        style = Oe3Typography.style(Oe3TextRole.BodyStrong),
                        color = colors.onSurface.oe3Color(),
                    )
                    Text(
                        text = option.tag,
                        style = Oe3Typography.style(Oe3TextRole.Caption),
                        color = colors.onSurfaceVariant.oe3Color(),
                    )
                }
                if (selected) {
                    Oe3Icon(
                        image = Oe3Icons.Check,
                        contentDescription = null,
                        tint = colors.primary.oe3Color(),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            if (index != visible.lastIndex) {
                Spacer(Modifier.height(Oe3Spacing.xs))
            }
        }
        Oe3Button(text = if (choosing) "收起发行版列表" else "更换发行版", onClick = { choosing = !choosing },
            style = Oe3ButtonStyle.Text, modifier = Modifier.testTag("wizard:change-distro"))
        val selectedOption = options.firstOrNull { it.id == selectedId }
        if (selectedOption != null) {
            Spacer(Modifier.height(Oe3Spacing.sm))
            Text(
                text = selectedOption.desc,
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = colors.onSurfaceVariant.oe3Color(),
            )
        }
    }
}

/** 存储配额卡：可用空间读数、预设胶囊、自定义输入、预检结论、共享目录开关。 */
@Composable
private fun StorageQuotaCard(state: WizardUiState, controller: WizardScreenModel) {
    val fieldFocus = remember { FocusRequester() }
    val attempts = LocalWizardValidationAttempt.current
    LaunchedEffect(attempts) { if (attempts > 0 && state.storage.gate == StorageGate.InvalidInput) fieldFocus.requestFocus() }
    val colors = Oe3ThemeValues.colors
    Oe3Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("wizard:storage-card"),
    ) {
        Text(
            text = stringResource(R.string.wizard_storage_card_title),
            style = oeCardTitleStyle(),
            color = colors.onSurface.oe3Color(),
        )
        Text(
            text = stringResource(R.string.wizard_storage_card_desc),
            style = Oe3Typography.style(Oe3TextRole.Caption),
            color = colors.onSurfaceVariant.oe3Color(),
        )
        Spacer(Modifier.height(Oe3Spacing.sm))
        Text(
            text = stringResource(
                R.string.wizard_storage_available,
                if (state.storage.budgetKnown) String.format(Locale.US, "%.1f GiB", state.storage.availableGb) else "未知",
            ),
            style = Oe3Typography.style(Oe3TextRole.Body),
            color = colors.onSurface.oe3Color(),
        )
        Spacer(Modifier.height(Oe3Spacing.xs))
        val presets = state.storage.presets
        Oe3GlassTabs(
            labels = presets.map { "$it GB" },
            selectedIndex = presets.indexOfFirst { it == state.storage.selectedPresetGb }
                .takeIf { it >= 0 && state.storage.gate != StorageGate.InvalidInput },
            onSelect = { controller.selectDiskPreset(presets[it]) },
            enabled = !state.isCreating,
            modifier = Modifier.testTag("wizard:disk-presets"),
        )
        Spacer(Modifier.height(Oe3Spacing.sm))
        OutlinedTextField(
            value = controller.diskInputText,
            onValueChange = { raw -> controller.onCustomDiskInput(raw) },
            singleLine = true,
            label = { Text(stringResource(R.string.wizard_disk_custom_hint)) },
            isError = state.storage.gate is StorageGate.InvalidInput,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            shape = RoundedCornerShape(OeShape.md),
            enabled = !state.isCreating,
            modifier = Modifier
                .fillMaxWidth()
                .wizardEditingFocus("disk", fieldFocus).testTag("wizard:disk-input"),
        )
        if (state.storage.budgetKnown) StorageWarning(state = state)
        else Oe3Button(text = "重新检查存储预算", onClick = controller::revalidateStorage)
        if (state.storage.diskSizeGb < state.storage.minimumDiskGb) {
            val min = state.storage.minimumDiskGb
            Oe3Button(text = "调整为最低 ${min} GiB", onClick = { controller.selectDiskPreset(min) })
        }
        val gate = state.storage.gate
        if (gate == StorageGate.InvalidInput) SummaryLine("支持范围：2 至 64 GiB 整数。")
        if (state.storage.budgetKnown && gate is StorageGate.InsufficientSpace) {
            val smaller = state.storage.recoveryDiskGb
            val gap = String.format(Locale.US, "%.2f GiB", gate.requiredGb - gate.availableGb)
            SummaryLine("还差 $gap。" + if (smaller == null) "请清理宿主空间后重新检查。" else "")
            if (smaller != null) Oe3Button(text = "调整为 ${smaller} GiB", onClick = { controller.selectDiskPreset(smaller) })
            Oe3Button(text = "重新检查可用空间", onClick = controller::revalidateStorage)
        }
    }
}

/** 预检结论行：InvalidInput 提示 / InsufficientSpace 的 E-STORAGE-FULL 族文案。 */
@Composable
private fun StorageWarning(state: WizardUiState) {
    val colors = Oe3ThemeValues.colors
    when (val gate = state.storage.gate) {
        StorageGate.Ready -> Unit
        StorageGate.InvalidInput -> {
            Spacer(Modifier.height(Oe3Spacing.xs))
            Text(
                text = stringResource(R.string.wizard_disk_input_invalid),
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = colors.error.oe3Color(),
                modifier = Modifier.testTag("wizard:storage-warning"),
            )
        }
        is StorageGate.InsufficientSpace -> {
            Spacer(Modifier.height(Oe3Spacing.xs))
            val entry = gate.error
            val text = if (entry != null) {
                stringResource(entry.headlineRes) +
                    stringResource(R.string.error_code_suffix, entry.code) + "\n" +
                    stringResource(
                        R.string.wizard_storage_insufficient_warn,
                        gate.availableGb.toFloat(),
                        gate.requiredGb.toFloat(),
                    ) + "\n" +
                    stringResource(entry.hintRes)
            } else {
                stringResource(
                    R.string.wizard_storage_insufficient_warn,
                    gate.availableGb.toFloat(),
                    gate.requiredGb.toFloat(),
                )
            }
            Text(
                text = text,
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = colors.error.oe3Color(),
                modifier = Modifier.testTag("wizard:storage-warning"),
            )
        }
    }
}

/** 共享目录卡：通道现状开关（旧文案）+ 已选目录的重选入口。 */
@Composable
private fun SharedDirectoryCard(state: WizardUiState, onPickSharedDir: () -> Unit) {
    val colors = Oe3ThemeValues.colors
    Oe3Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("wizard:shared-dir-card"),
    ) {
        Oe3SwitchRow(
            title = stringResource(R.string.wizard_mount_shared_dir_label),
            checked = state.storage.mountSharedDir,
            onCheckedChange = {},
            subtitle = stringResource(R.string.wizard_shared_dir_disabled),
            enabled = false,
        )
        state.sharedDirNotice?.let { SummaryLine(it) }
        if (state.sharedDirNotice != null && state.storage.sharedDirPath == null)
            Oe3Button(text = "重新选择目录", onClick = onPickSharedDir)
        if (state.storage.sharedDirPath != null) {
            Spacer(Modifier.height(Oe3Spacing.xs))
            Text(
                text = stringResource(R.string.wizard_shared_folder_selected, state.storage.sharedDirPath),
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = colors.onSurfaceVariant.oe3Color(),
            )
            Oe3Button(
                text = stringResource(R.string.wizard_select_shared_folder),
                onClick = onPickSharedDir,
                style = Oe3ButtonStyle.Text,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 步骤 2 · 网络与镜像源
// ---------------------------------------------------------------------------

@Composable
fun NetworkStepContent(state: WizardUiState, controller: WizardScreenModel, onPickSharedDir: () -> Unit = {}) {
    StorageQuotaCard(state, controller)
    SharedDirectoryCard(state, onPickSharedDir)
    SummaryLine(state.availability.reason)
    SummaryLine("部署输入在提交时核验 SHA-256，已有且校验通过时跳过下载。这里选择的是系统软件包镜像，不会改变根盘下载来源。")
    if (state.network.testResult == NetworkTestResult.Failed)
        Oe3Button(text = "联网后重试", onClick = controller::testNetworkConnectivity)
    NetworkDiagnosisCard(state = state, controller = controller)
    MirrorSourceCard(state = state, controller = controller)
}

@Composable
private fun NetworkDiagnosisCard(state: WizardUiState, controller: WizardScreenModel) {
    val colors = Oe3ThemeValues.colors
    Oe3Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("wizard:network-card"),
    ) {
        Text(
            text = stringResource(R.string.wizard_network_card_title),
            style = oeCardTitleStyle(),
            color = colors.onSurface.oe3Color(),
        )
        Text(
            text = stringResource(R.string.wizard_network_card_desc),
            style = Oe3Typography.style(Oe3TextRole.Caption),
            color = colors.onSurfaceVariant.oe3Color(),
        )
        Spacer(Modifier.height(Oe3Spacing.sm))
        NetworkFactLine(state.network.modeLine)
        NetworkFactLine(state.network.ipLine)
        NetworkFactLine(state.network.gatewayLine)
        NetworkFactLine(state.network.dnsLine)
        Spacer(Modifier.height(Oe3Spacing.sm))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Oe3Button(
                text = stringResource(R.string.wizard_net_test_btn),
                onClick = controller::testNetworkConnectivity,
                style = Oe3ButtonStyle.Tonal,
                enabled = !state.isCreating,
                modifier = Modifier.testTag("wizard:test-network"),
            )
            Spacer(Modifier.width(Oe3Spacing.sm))
            val resultColor = when (state.network.testResult) {
                NetworkTestResult.Idle -> colors.onSurfaceVariant.oe3Color()
                NetworkTestResult.Testing -> colorResource(R.color.status_provisioning)
                NetworkTestResult.Ok -> colorResource(R.color.zone_green)
                NetworkTestResult.Failed -> colorResource(R.color.zone_red)
            }
            Text(
                text = when (state.network.testResult) {
                    NetworkTestResult.Idle -> ""
                    NetworkTestResult.Testing -> stringResource(R.string.wizard_net_testing)
                    NetworkTestResult.Ok -> stringResource(R.string.wizard_net_test_ok)
                    NetworkTestResult.Failed -> stringResource(R.string.wizard_net_test_failed)
                },
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = resultColor,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun NetworkFactLine(line: String) {
    if (line.isEmpty()) return
    val colors = Oe3ThemeValues.colors
    Text(
        text = line,
        style = Oe3Typography.style(Oe3TextRole.Body),
        color = colors.onSurfaceVariant.oe3Color(),
    )
}

@Composable
private fun MirrorSourceCard(state: WizardUiState, controller: WizardScreenModel) {
    val colors = Oe3ThemeValues.colors
    Oe3Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("wizard:mirror-card"),
    ) {
        Text(
            text = stringResource(R.string.wizard_mirror_selector_label),
            style = oeCardTitleStyle(),
            color = colors.onSurface.oe3Color(),
        )
        Spacer(Modifier.height(Oe3Spacing.sm))
        // Exact mirror ordinal remains the model value; entering manual selects the first manual option.
        val auto = state.network.selectedMirrorOrdinal == 0
        val manual = state.network.mirrorOptions.drop(1)
        Oe3GlassTabs(
            labels = listOf("自动回退", "指定镜像"),
            selectedIndex = if (auto) 0 else 1,
            onSelect = { index ->
                if (index == 0) controller.selectMirror(0) else if (auto) controller.selectMirror(1)
            },
            enabled = !state.isCreating && manual.isNotEmpty(),
            modifier = Modifier.testTag("wizard:mirror-mode"),
        )
        if (!auto && manual.size > 1) {
            val sources = remember { MirrorSource.values() }
            Oe3GlassTabs(
                labels = manual.mapIndexed { i, name ->
                    when (sources.getOrNull(i + 1)) {
                        MirrorSource.ALIYUN -> "阿里云"
                        MirrorSource.TUNA -> "清华"
                        MirrorSource.USTC -> "中科大"
                        MirrorSource.HUAWEICLOUD -> "华为云"
                        MirrorSource.TENCENT -> "腾讯云"
                        MirrorSource.OFFICIAL -> "官方"
                        else -> name
                    }
                },
                descriptions = manual,
                selectedIndex = (state.network.selectedMirrorOrdinal - 1).takeIf { it in manual.indices },
                onSelect = { controller.selectMirror(it + 1) },
                enabled = !state.isCreating,
                modifier = Modifier.testTag("wizard:mirror-sources"),
            )
        }
        SummaryLine(state.network.mirrorOptions.getOrNull(state.network.selectedMirrorOrdinal).orEmpty())
        Spacer(Modifier.height(Oe3Spacing.sm))
        Oe3Button(
            text = stringResource(R.string.wizard_speed_test_btn),
            onClick = controller::runMirrorSpeedTest,
            style = Oe3ButtonStyle.Tonal,
            enabled = !state.isCreating,
            modifier = Modifier.testTag("wizard:speed-test"),
        )
        state.network.speedTestSummary?.let { summary ->
            Spacer(Modifier.height(Oe3Spacing.xs))
            Text(
                text = summary,
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = colors.onSurfaceVariant.oe3Color(),
                modifier = Modifier.testTag("wizard:speed-result"),
            )
        }
        Spacer(Modifier.height(Oe3Spacing.sm))
        Text(
            text = state.network.mirrorPreview,
            style = Oe3Typography.style(Oe3TextRole.Mono),
            color = colors.onSurfaceVariant.oe3Color(),
            modifier = Modifier.testTag("wizard:mirror-preview"),
        )
        val packageManagerLabel = state.network.packageManagerLabel
        val packageManagerConfigPath = state.network.packageManagerConfigPath
        if (packageManagerLabel != null && packageManagerConfigPath != null) {
            Spacer(Modifier.height(Oe3Spacing.xs))
            Text(
                text = stringResource(
                    R.string.wizard_pkg_manager_line,
                    packageManagerLabel,
                    packageManagerConfigPath,
                ),
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = colors.onSurfaceVariant.oe3Color(),
                modifier = Modifier.testTag("wizard:package-manager"),
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 步骤 3 · 硬件配额分配
// ---------------------------------------------------------------------------

/**
 * 向导只报告打包版本的探测结论。静态评估记录 VirGL 驱动和 QEMU 设备模型，
 * 实际渲染状态由启动后的会话提供。
 */
internal fun wizardGpuNoteRes(assessment: GpuCapabilityEvaluator.Assessment): Int = when {
    assessment.available() -> R.string.wizard_gpu_note_available
    !assessment.virglNativeAvailable() -> R.string.wizard_gpu_note_unavailable
    else -> R.string.wizard_gpu_note_device_model_unsupported
}

@Composable
fun HardwareStepContent(state: WizardUiState, controller: WizardScreenModel) {
    CapabilityIntersectionCard(state)
    WizardAvfCard(state, controller)
    val colors = Oe3ThemeValues.colors
    Oe3Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("wizard:hardware-card"),
    ) {
        Text(
            text = stringResource(R.string.wizard_hardware_card_title),
            style = oeCardTitleStyle(),
            color = colors.onSurface.oe3Color(),
        )
        Text(
            text = stringResource(R.string.wizard_hardware_card_desc),
            style = Oe3Typography.style(Oe3TextRole.Caption),
            color = colors.onSurfaceVariant.oe3Color(),
        )
        val umlGpu = state.hardware.umlGpu
        if (umlGpu != null) {
            Spacer(Modifier.height(Oe3Spacing.xs))
            Oe3SwitchRow(
                title = umlGpu.label,
                subtitle = umlGpu.subtitle,
                checked = umlGpu.checked,
                onCheckedChange = controller::onUmlGpuAccelerationChange,
                enabled = umlGpu.enabled && !state.isCreating,
                modifier = Modifier.testTag("wizard:uml-gpu-toggle"),
            )
        } else {
            // 后台探测完成后刷新能力提示，未确认支持前使用 2D 回退口径。
            val gpuDeviceModelSupported = GpuDeviceModelProbeOwner.supportedOrConservativeFalse()
            val gpuAssessment = androidx.compose.runtime.remember(gpuDeviceModelSupported) {
                GpuCapabilityEvaluator.evaluate(VirglJniBridge.isAvailable(), gpuDeviceModelSupported)
            }
            Text(
                text = stringResource(wizardGpuNoteRes(gpuAssessment)),
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = colors.onSurfaceVariant.oe3Color(),
                modifier = Modifier.testTag("wizard:gpu-note"),
            )
        }
        Spacer(Modifier.height(Oe3Spacing.sm))

        // vCPU：唯一滑块 + 步进按钮（整数步）。
        Text(
            text = stringResource(R.string.wizard_config_vcpu_info, state.hardware.cpuCores),
            style = Oe3Typography.style(Oe3TextRole.Body),
            color = colors.onSurface.oe3Color(),
        )
        if (state.hardware.cpuAvfNotice) {
            Text(
                text = stringResource(R.string.wizard_config_vcpu_avf_notice),
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = colors.onSurfaceVariant.oe3Color(),
            )
        }
        if (state.hardware.cpuUmlNotice) {
            Text(
                text = stringResource(R.string.wizard_config_vcpu_uml_notice),
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = colors.onSurfaceVariant.oe3Color(),
                modifier = Modifier.testTag("wizard:cpu-uml-notice"),
            )
        }
        Spacer(Modifier.height(Oe3Spacing.xxs))
        OeSlider(
            value = state.hardware.cpuCores.toFloat(),
            onValueChange = { controller.onCpuCoresChange(it.toInt()) },
            valueRange = 1f..state.hardware.cpuMax.toFloat(),
            steps = (state.hardware.cpuMax - 1).coerceAtLeast(0),
            enabled = !state.isCreating,
            stateDescription = stringResource(R.string.wizard_config_vcpu_info, state.hardware.cpuCores),
            modifier = Modifier.testTag("wizard:cpu-slider"),
        )
        StepperRow(
            onMinus = { controller.onCpuCoresChange((state.hardware.cpuCores - 1).coerceAtLeast(1)) },
            onPlus = { controller.onCpuCoresChange((state.hardware.cpuCores + 1).coerceAtMost(state.hardware.cpuMax)) },
            enabled = !state.isCreating,
            valueLabel = "${state.hardware.cpuCores}",
        )

        Spacer(Modifier.height(Oe3Spacing.sm))
        // RAM：镜像最低要求为下界；宿主装不下时滑块禁用并给出提示。
        Text(
            text = stringResource(R.string.wizard_config_ram_info, state.hardware.ramMb),
            style = Oe3Typography.style(Oe3TextRole.Body),
            color = colors.onSurface.oe3Color(),
        )
        state.hardware.minimumBootRamMb?.let { minimum ->
            Text(
                text = stringResource(R.string.wizard_config_ram_minimum, minimum),
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = colors.onSurfaceVariant.oe3Color(),
            )
        }
        Spacer(Modifier.height(Oe3Spacing.xxs))
        if (state.hardware.ramEnabled) {
            OeSlider(
                value = state.hardware.ramMb.toFloat(),
                onValueChange = { controller.onRamMbChange(it.toInt()) },
                valueRange = state.hardware.ramMinMb.toFloat()..state.hardware.ramMaxMb.toFloat(),
                steps = if (state.hardware.ramStepMb > 0) {
                    ((state.hardware.ramMaxMb - state.hardware.ramMinMb) / state.hardware.ramStepMb).coerceAtLeast(0)
                } else {
                    0
                },
                enabled = !state.isCreating,
                stateDescription = stringResource(R.string.wizard_config_ram_info, state.hardware.ramMb),
                modifier = Modifier.testTag("wizard:ram-slider"),
            )
        } else {
            Text(
                text = stringResource(R.string.wizard_config_ram_unavailable),
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = colors.onSurfaceVariant.oe3Color(),
            )
        }

        Spacer(Modifier.height(Oe3Spacing.sm))
        // 安全区徽标（GREEN/YELLOW/错误文案）。
        val badgeColor = when (state.hardware.badge) {
            HardwareBadge.Green -> colorResource(R.color.zone_green)
            HardwareBadge.Yellow -> colorResource(R.color.zone_yellow)
            is HardwareBadge.Error -> colorResource(R.color.zone_red)
        }
        val badgeText = when (val badge = state.hardware.badge) {
            HardwareBadge.Green -> stringResource(R.string.wizard_config_zone_green)
            HardwareBadge.Yellow -> stringResource(R.string.hardware_ram_zone_yellow)
            is HardwareBadge.Error -> badge.message
        }
        Text(
            text = badgeText,
            style = Oe3Typography.style(Oe3TextRole.Body),
            color = badgeColor,
            modifier = Modifier.testTag("wizard:zone-badge"),
        )

        state.hardware.hostAvailableRamMb?.let { SummaryLine("宿主探测时可用：$it MiB；建议分配上限：${state.hardware.hostSafeRamMb} MiB。") }
        if (state.hardware.badge != HardwareBadge.Green) {
            Oe3Button(text = "恢复建议内存", onClick = controller::recoverRam)
        }
        StepperRow(
            onMinus = { controller.onRamMbChange((state.hardware.ramMb - 256).coerceAtLeast(state.hardware.ramMinMb)) },
            onPlus = { controller.onRamMbChange((state.hardware.ramMb + 256).coerceAtMost(state.hardware.ramMaxMb)) },
            enabled = state.hardware.ramEnabled && !state.isCreating,
            valueLabel = "${state.hardware.ramMb} MiB",
        )
        if (state.hardware.needsAuthEntry) {
            Spacer(Modifier.height(Oe3Spacing.xs))
            Oe3Button(
                text = stringResource(R.string.wizard_btn_auth_guide),
                onClick = controller::openAvfAuthorization,
                style = Oe3ButtonStyle.Tonal,
                enabled = !state.isCreating,
                modifier = Modifier.testTag("wizard:avf-auth"),
            )
        }
    }

    ExecutionStrategyCard(state = state, controller = controller)
}

/** 发行版预告、硬件配置与创建确认共用同一执行策略。 */
@Composable
private fun ExecutionStrategyCard(
    state: WizardUiState,
    controller: WizardScreenModel,
    hardwareError: String? = null,
) {
    val strategyUi = state.hardware.executionStrategy?.takeIf { it.shouldShowCard } ?: return
    val umlGpuUi = state.hardware.umlGpu
    val umlGpuVerdict = if (strategyUi.selectedStrategy == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL &&
        umlGpuUi != null &&
        umlGpuUi.assessment != null
    ) {
        when {
            umlGpuUi.enabled && !umlGpuUi.checked ->
                UmlGpuCapabilityEvaluator.evaluateRuntime(umlGpuUi.assessment, false, null)
            !umlGpuUi.assessment.available() ->
                UmlGpuCapabilityEvaluator.evaluateRuntime(umlGpuUi.assessment, true, null)
            else -> null
        }
    } else {
        null
    }
    val umlGpuAssessment = if (strategyUi.selectedStrategy == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL &&
        umlGpuUi != null &&
        umlGpuUi.enabled &&
        umlGpuUi.checked
    ) {
        umlGpuUi.assessment
    } else {
        null
    }
    val identity = ExecutionStrategyPresentation.forStrategy(
        strategyUi.selectedStrategy,
        strategyUi.kernelProfileFor(strategyUi.selectedStrategy),
        strategyUi.activeCapabilityMatrix,
        umlGpuVerdict,
        umlGpuAssessment,
    )
    val colors = Oe3ThemeValues.colors
    Oe3Card(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { testTagsAsResourceId = true }
            .testTag("wizard:execution-strategy-card"),
    ) {
        Text(
            text = stringResource(R.string.wizard_strategy_card_title),
            style = oeCardTitleStyle(),
            color = colors.onSurface.oe3Color(),
        )
        Spacer(Modifier.height(Oe3Spacing.xxs))
        if (!strategyUi.awaitingDefaultPreflight) {
            Oe3RuntimeIdentityBadge(
                identity = identity,
                modifier = Modifier.testTag("wizard:execution-strategy-badge"),
            )
        }
        if (strategyUi.notice.isNotBlank()) {
            Spacer(Modifier.height(Oe3Spacing.xs))
            Text(
                text = strategyUi.notice,
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = colors.onSurfaceVariant.oe3Color(),
                modifier = Modifier.testTag("wizard:execution-strategy-notice"),
            )
        }
        if (strategyUi.selectedStrategy == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL &&
            strategyUi.resolvedUmlKernelProfile == null && strategyUi.unsupportedUmlCapabilities.isNotEmpty()
        ) {
            Spacer(Modifier.height(Oe3Spacing.xs))
            Text(
                text = stringResource(
                    R.string.wizard_strategy_unverified_prefix,
                    strategyUi.unsupportedUmlCapabilities.joinToString("、"),
                ),
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = colors.onSurfaceVariant.oe3Color(),
            )
        }
        if (strategyUi.selectableStrategies.size > 1 || strategyUi.awaitingDefaultPreflight) {
            Spacer(Modifier.height(Oe3Spacing.xs))
            val choices = strategyUi.selectableStrategies
            val selected = choices.indexOf(strategyUi.selectedStrategy)
            if (choices.size > 1) {
                Oe3GlassTabs(
                    labels = choices.map {
                        when (it) {
                            FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL -> "UML"
                            FullLinuxContract.ExecutionStrategy.HARDWARE_VIRTUALIZATION -> "AVF"
                            FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION -> "QEMU"
                        }
                    },
                    itemTags = choices.map { "wizard:strategy-option:${it.name}" },
                    selectedIndex = selected.takeIf { it >= 0 && !strategyUi.awaitingDefaultPreflight },
                    onSelect = { controller.selectExecutionStrategy(choices[it]) },
                    enabled = !state.isCreating,
                )
            } else {
                // Pending preflight can expose only one opt-in action, not a segmented choice.
                choices.singleOrNull()?.let { strategy ->
                    val option = ExecutionStrategyPresentation.forStrategy(strategy, strategyUi.kernelProfileFor(strategy))
                    val label = if (strategy == FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION) {
                        "${option.label}（兼容模式）"
                    } else {
                        option.compactLabel
                    }
                    Oe3Chip(
                        label = label,
                        selected = !strategyUi.awaitingDefaultPreflight && strategyUi.selectedStrategy == strategy,
                        onClick = { controller.selectExecutionStrategy(strategy) },
                        enabled = !state.isCreating,
                        modifier = Modifier.testTag("wizard:strategy-option:${strategy.name}"),
                    )
                }
            }
        }
        if (hardwareError != null) {
            Spacer(Modifier.height(Oe3Spacing.xs))
            Text(
                text = hardwareError,
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = colorResource(R.color.zone_red),
            )
        }
    }
}

/** 滑块旁的整数步进（旧 btn_vcpu_minus/plus 的 48dp 命中形态）。 */
@Composable
private fun StepperRow(
    onMinus: () -> Unit,
    onPlus: () -> Unit,
    enabled: Boolean,
    valueLabel: String,
) {
    val colors = Oe3ThemeValues.colors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Oe3Spacing.sm),
    ) {
        Oe3Button(text = "−", onClick = onMinus, style = Oe3ButtonStyle.Tonal, enabled = enabled)
        Text(
            text = valueLabel,
            style = Oe3Typography.style(Oe3TextRole.BodyStrong),
            color = colors.onSurface.oe3Color(),
        )
        Oe3Button(text = "+", onClick = onPlus, style = Oe3ButtonStyle.Tonal, enabled = enabled)
    }
}

// ---------------------------------------------------------------------------
// 步骤 4 · 启动任务与部署
// ---------------------------------------------------------------------------

@Composable
fun StartupStepContent(state: WizardUiState, controller: WizardScreenModel, showSummary: Boolean = true) {
    CreationProgressPanel(state = state)
    state.submissionNotice?.let { SummaryLine(it) }
    if (state.isCreating) {
        if (state.creation.phase.canCancel) SummaryLine("停止部署会保留当前配置，可稍后重试。")
        return
    }
    if (state.creation.phase == CreationPhase.Failed) {
        Oe3Button(text = "返回修改后重试", onClick = controller::goBack)
    }
    ExecutionStrategyCard(
        state = state,
        controller = controller,
        hardwareError = (state.hardware.badge as? HardwareBadge.Error)?.message,
    )
    IdentityCard(state = state, controller = controller)
    OptionalFeaturesCard(state = state, controller = controller)
    if (showSummary) CreationSummaryCard(state = state)
}

@Composable
private fun IdentityCard(state: WizardUiState, controller: WizardScreenModel) {
    val colors = Oe3ThemeValues.colors
    val error = controller.identityError.value
    val userFocus = remember { FocusRequester() }
    val hostFocus = remember { FocusRequester() }
    LaunchedEffect(error) {
        when(error) {
            WizardController.IdentityError.HostnameBlank, WizardController.IdentityError.HostnameInvalid -> hostFocus.requestFocus()
            WizardController.IdentityError.Username, WizardController.IdentityError.RootConflict -> userFocus.requestFocus()
            null -> Unit
        }
    }
    Oe3Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("wizard:identity-card"),
    ) {
        Text(
            text = stringResource(R.string.wizard_identity_section_title),
            style = oeCardTitleStyle(),
            color = colors.onSurface.oe3Color(),
        )
        Text(
            text = stringResource(R.string.wizard_identity_section_desc),
            style = Oe3Typography.style(Oe3TextRole.Caption),
            color = colors.onSurfaceVariant.oe3Color(),
        )
        Spacer(Modifier.height(Oe3Spacing.sm))
        OutlinedTextField(
            value = state.startup.username,
            onValueChange = { raw ->
                controller.clearIdentityError()
                controller.onIdentityChange(raw, state.startup.hostname)
            },
            singleLine = true,
            label = { Text(stringResource(R.string.wizard_identity_username_hint)) },
            isError = error == WizardController.IdentityError.Username ||
                error == WizardController.IdentityError.RootConflict,
            supportingText = {
                when (error) {
                    WizardController.IdentityError.Username ->
                        Text(stringResource(R.string.wizard_identity_username_error))
                    WizardController.IdentityError.RootConflict ->
                        Text(stringResource(R.string.wizard_identity_root_conflict))
                    else -> Unit
                }
            },
            shape = RoundedCornerShape(OeShape.md),
            enabled = !state.isCreating,
            modifier = Modifier
                .fillMaxWidth()
                .wizardEditingFocus("user", userFocus).testTag("wizard:username-input"),
        )
        Spacer(Modifier.height(Oe3Spacing.xs))
        OutlinedTextField(
            value = state.startup.hostname,
            onValueChange = { raw ->
                controller.clearIdentityError()
                controller.onIdentityChange(state.startup.username, raw)
            },
            singleLine = true,
            label = { Text(stringResource(R.string.wizard_identity_hostname_hint)) },
            isError = error == WizardController.IdentityError.HostnameBlank ||
                error == WizardController.IdentityError.HostnameInvalid,
            supportingText = {
                when (error) {
                    WizardController.IdentityError.HostnameBlank ->
                        Text(stringResource(R.string.wizard_identity_hostname_blank))
                    WizardController.IdentityError.HostnameInvalid ->
                        Text(stringResource(R.string.wizard_identity_hostname_invalid))
                    else -> Unit
                }
            },
            shape = RoundedCornerShape(OeShape.md),
            enabled = !state.isCreating,
            modifier = Modifier
                .fillMaxWidth()
                .wizardEditingFocus("host", hostFocus).testTag("wizard:hostname-input"),
        )
        Oe3SwitchRow(
            title = stringResource(
                when (state.startup.sudoUnavailableReason) {
                    SudoUnavailableReason.NONE -> R.string.wizard_identity_sudo
                    SudoUnavailableReason.ARCH_SNAPSHOT ->
                        R.string.wizard_identity_sudo_arch_unavailable
                    SudoUnavailableReason.RPM_SEED -> R.string.wizard_identity_sudo_rpm_unavailable
                },
            ),
            checked = state.startup.sudo,
            onCheckedChange = controller::onSudoChange,
            enabled = !state.isCreating && state.startup.sudoSupported,
        )
    }
}

@Composable
private fun OptionalFeaturesCard(state: WizardUiState, controller: WizardScreenModel) {
    val colors = Oe3ThemeValues.colors
    Oe3Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("wizard:optional-card"),
    ) {
        Text(
            text = stringResource(R.string.wizard_optional_section_title),
            style = oeCardTitleStyle(),
            color = colors.onSurface.oe3Color(),
        )
        Text(
            text = stringResource(
                if (state.startup.desktopAfterBoot) R.string.wizard_qa_desktop_after_boot
                else R.string.wizard_optional_section_desc,
            ),
            style = Oe3Typography.style(Oe3TextRole.Caption),
            color = colors.onSurfaceVariant.oe3Color(),
        )
        Spacer(Modifier.height(Oe3Spacing.xs))
        if (!state.startup.desktopAfterBoot) {
            Oe3SwitchRow(
                title = stringResource(R.string.wizard_optional_desktop),
                checked = state.startup.desktopSelected,
                onCheckedChange = { controller.onOptionalProfileChange(it, state.startup.podmanSelected, state.startup.editorSelected) },
                enabled = state.startup.desktopEnabled,
            )
            Oe3Divider()
        }
        Oe3SwitchRow(
            title = stringResource(R.string.wizard_optional_podman),
            checked = state.startup.podmanSelected,
            onCheckedChange = { controller.onOptionalProfileChange(state.startup.desktopSelected, it, state.startup.editorSelected) },
            enabled = state.startup.podmanEnabled,
        )
        Oe3Divider()
        Oe3SwitchRow(
            title = stringResource(R.string.wizard_optional_editor),
            checked = state.startup.editorSelected,
            onCheckedChange = { controller.onOptionalProfileChange(state.startup.desktopSelected, state.startup.podmanSelected, it) },
            enabled = state.startup.editorEnabled,
        )
        Oe3Divider()
        Oe3SwitchRow(
            title = stringResource(R.string.wizard_auto_update_label),
            checked = state.startup.autoUpdate,
            onCheckedChange = controller::onAutoUpdateChange,
            enabled = !state.isCreating,
        )
        Spacer(Modifier.height(Oe3Spacing.xs))
        Text(
            text = stringResource(R.string.wizard_update_desc),
            style = Oe3Typography.style(Oe3TextRole.Caption),
            color = colors.onSurfaceVariant.oe3Color(),
        )
        Text(
            text = if (state.startup.autoUpdate) state.startup.updateCommand else {
                stringResource(R.string.wizard_update_preview_off)
            },
            style = Oe3Typography.style(Oe3TextRole.Mono),
            color = colors.onSurfaceVariant.oe3Color(),
            modifier = Modifier.testTag("wizard:update-preview"),
        )
    }
}

/** 创建确认摘要：结构化字段 → 逐行组装（旧 bullet 列表）。 */
@Composable
internal fun CreationSummaryCard(state: WizardUiState) {
    val colors = Oe3ThemeValues.colors
    val sudoLabel = stringResource(
        if (state.startup.sudo) R.string.wizard_summary_sudo_on else R.string.wizard_summary_sudo_off,
    )
    val sharedLabel = stringResource(
        if (state.storage.mountSharedDir) {
            R.string.wizard_summary_shared_mounted
        } else {
            R.string.wizard_summary_shared_unmounted
        },
    )
    val firstBootLabel = stringResource(
        if (state.startup.autoUpdate) {
            R.string.wizard_summary_first_boot_on
        } else {
            R.string.wizard_summary_first_boot_off
        },
    )
    val features = listOfNotNull(
        if (state.startup.desktopSelected) stringResource(R.string.wizard_summary_feature_desktop) else null,
        if (state.startup.podmanSelected) "Podman" else null,
        if (state.startup.editorSelected) "code-server" else null,
    ).joinToString("、").ifEmpty { stringResource(R.string.wizard_summary_features_none) }
    val mirrorName = state.network.mirrorOptions.getOrNull(state.network.selectedMirrorOrdinal) ?: ""

    Oe3Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("wizard:summary-card"),
    ) {
        Text(
            text = stringResource(R.string.wizard_creation_title),
            style = oeCardTitleStyle(),
            color = colors.onSurface.oe3Color(),
        )
        Spacer(Modifier.height(Oe3Spacing.xs))
        SummaryLine(stringResource(R.string.wizard_summary_distro, summaryDistroName(state) + " " + state.distroVersion))
        val strategy = state.hardware.executionStrategy
        SummaryLine(strategy?.let { ExecutionStrategyPresentation.forStrategy(it.selectedStrategy, it.kernelProfileFor(it.selectedStrategy)).label + "：" + it.notice } ?: "执行策略：尚未核实")
        SummaryLine("根卷格式：RAW 稀疏磁盘")
        SummaryLine(stringResource(R.string.wizard_summary_disk, state.storage.diskSizeGb))
        SummaryLine(stringResource(R.string.wizard_summary_shared, sharedLabel))
        SummaryLine(
            stringResource(
                R.string.wizard_summary_hardware,
                state.hardware.cpuCores,
                state.hardware.ramMb,
            ),
        )
        SummaryLine(stringResource(R.string.wizard_summary_mirror, mirrorName))
        SummaryLine(stringResource(R.string.wizard_summary_identity, state.startup.username, state.startup.hostname))
        SummaryLine(stringResource(R.string.wizard_summary_sudo, sudoLabel))
        SummaryLine(stringResource(R.string.wizard_summary_features, features))
        SummaryLine(stringResource(R.string.wizard_summary_first_boot, firstBootLabel))
        if (state.creation.phase == CreationPhase.Failed) SummaryLine("本次在装配前失败，可修改后重试。")
    }
}

@Composable
private fun summaryDistroName(state: WizardUiState): String =
    state.storage.selectedDistro?.name ?: state.storage.selectedDistroId

@Composable
private fun SummaryLine(line: String) {
    val colors = Oe3ThemeValues.colors
    Text(
        text = line,
        style = Oe3Typography.style(Oe3TextRole.Body),
        color = colors.onSurfaceVariant.oe3Color(),
    )
}

/** 展示输入核验、下载及实例准备进度。 */
@Composable
private fun CreationProgressPanel(state: WizardUiState) {
    val phase = state.creation.phase
    if (phase == CreationPhase.Idle) return
    val colors = Oe3ThemeValues.colors
    Oe3Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("wizard:progress-card"),
    ) {
        val statusLine = state.creation.statusLine
            ?: if (phase == CreationPhase.KeptRunning) "无法确认上次提交是否完成，未重新提交。请返回实例列表核对。" else stringResource(R.string.wizard_kept_running_line)
        Text(
            text = statusLine,
            style = Oe3Typography.style(Oe3TextRole.Body),
            color = colors.onSurface.oe3Color(),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (phase.isActive && state.creation.progressPercent != null) {
            Spacer(Modifier.height(Oe3Spacing.xs))
            val percent = state.creation.progressPercent
            if (percent != null && percent in 0..100) {
                LinearProgressIndicator(
                    progress = { percent / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(Oe3Shapes.pill),
                )
            }
        }
        state.creation.speedEtaLine?.let { line ->
            Spacer(Modifier.height(Oe3Spacing.xxs))
            Text(
                text = line,
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = colors.onSurfaceVariant.oe3Color(),
            )
        }
        state.creation.mirrorLine?.let { line ->
            Text(
                text = line,
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = colors.onSurfaceVariant.oe3Color(),
            )
        }
    }
}

@Composable
private fun CapabilityIntersectionCard(state: WizardUiState) {
    Oe3Card(modifier = Modifier.fillMaxWidth().testTag("wizard:availability")) {
        val name = state.storage.selectedDistro?.name ?: state.storage.selectedDistroId
        Text("$name ${state.distroVersion} · ${state.availability.tier.title}", style = oeCardTitleStyle(),
            color = Oe3ThemeValues.colors.onSurface.oe3Color())
        SummaryLine(state.availability.reason)
        state.hardware.minimumBootRamMb?.let { SummaryLine("最低启动内存：$it MiB") }
    }
}
