package io.github.nyzeep.orchestella.ui.screens.instances

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3GlassTabs
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3GlassTabSize
import io.github.nyzeep.orchestella.ui.oe3.motion.Oe3AnchoredGlassSheet
import io.github.nyzeep.orchestella.ui.oe3.motion.Oe3SheetAnchor
import io.github.nyzeep.orchestella.ui.oe3.motion.rememberOe3GlassSheetState
import androidx.compose.runtime.CompositionLocalProvider
import io.github.nyzeep.orchestella.ui.oe3.theme.LocalOe3Colors
import io.github.nyzeep.orchestella.ui.screens.dashboard.workspaceStatusText
import io.github.nyzeep.orchestella.ui.screens.dashboard.WorkspaceLaunchCard
import io.github.nyzeep.orchestella.ui.screens.dashboard.WorkspaceNotice
import io.github.nyzeep.orchestella.ui.screens.dashboard.WorkspaceInstanceStatus
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.ui.design.tokens.OeFonts
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Button
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3ButtonSize
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3ButtonStyle
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Card
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Chip
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3RuntimeIdentityBadge
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3EmptyState
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3SectionHeader
import io.github.nyzeep.orchestella.ui.oe3.components.oeCardTitleStyle
import io.github.nyzeep.orchestella.ui.oe3.components.oe3Color
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3DistroIcons
import io.github.nyzeep.orchestella.ui.oe3.tokens.LocalOe3PageBottomPadding
import io.github.nyzeep.orchestella.ui.oe3.tokens.LocalOe3PageTopPadding
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3Icon
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3IconTint
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3Icons
import io.github.nyzeep.orchestella.ui.oe3.motion.Oe3CardEnterMotion
import io.github.nyzeep.orchestella.ui.oe3.motion.oe3AnimateListItem
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Shapes
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Sizes
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Spacing
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3TextRole
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Typography
import io.github.nyzeep.orchestella.ui.shell.Oe3ScrollToTopOnTabReselect
import io.github.nyzeep.orchestella.ui.shell.OeScaffold
import io.github.nyzeep.orchestella.ui.shell.oeCardShape
import io.github.nyzeep.orchestella.ui.shell.oeScrollOffsetPx
import io.github.nyzeep.orchestella.ui.theme.ThemeColors

/** 页面级几何常量；语义与命中区断言直接读这里。 */
object InstancesSpec {
    /** 创建与导入的两个 Standard 按钮共用 48dp 命中区。 */
    val headerActionHeight = Oe3Sizes.button

    /** 卡片主操作与按钮的 48dp 命中区。 */
    val actionHeight = Oe3Sizes.button

    /** 发行版单色标记所在的 48dp well。 */
    val distroWell = Oe3Sizes.minTouchTarget

    val progressBarHeight = 4.dp
}

/** 实例 id / IP 行；票面要求 mono 12，不在八级 token 内，属于页面局部样式。 */
private val MonoCaptionStyle = TextStyle(
    fontFamily = OeFonts.JetBrainsMono,
    fontSize = 12.sp,
    lineHeight = 16.sp,
)

/**
 * 实例页：按状态分组的大卡列表、创建/导入、创建进度横幅与空态。
 *
 * 页面只读 [InstancesUiState]；路由、真实动作与刷新入口由 UI3-12 注入。
 * 独立可预览，不依赖壳层。旧壳的页码、0dp 圆角与 1dp 描边都不在这里出现。
 */
@Composable
fun InstancesScreen(
    state: InstancesUiState,
    actions: InstancesActions,
    modifier: Modifier = Modifier,
) {
    var sheetGeneration by rememberSaveable { mutableIntStateOf(0) }
    var sheetInstanceId by rememberSaveable { mutableStateOf<String?>(null) }
    // 卡片入场只播一次（spec §2.5 cardEnter，motion.md 的「列表首屏卡片」）：
    // rememberSaveable 让 tab 切换回来不重播；首帧之后新组合（滚动）的卡片
    // 一律读到已入场，滚动不产生新动画。
    var cardsEntered by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { cardsEntered = true }
    val sheetItem = sheetInstanceId?.let { id ->
        state.groups.asSequence()
            .flatMap { it.items.asSequence() }
            .firstOrNull { it.id == id }
    }
    var retiring by remember(sheetInstanceId, sheetGeneration) { mutableStateOf(false) }
    var filter by rememberSaveable { mutableStateOf(WorkspaceFilter.All) }
    var query by rememberSaveable { mutableStateOf("") }
    var restoreFocusId by remember { mutableStateOf<String?>(null) }
    val groups = remember(state.groups, filter, query) { state.filtered(filter, query) }
    val controls: @Composable () -> Unit = {
        Column {
            MetaLine(state)
            PageHeader(actions)
            if (state.hasInstances) {
                WorkspaceSearch(query, onQueryChange = { query = it })
                Spacer(Modifier.height(Oe3Spacing.xxs))
                Oe3GlassTabs(
                    labels = listOf(
                        stringResource(R.string.workspace_all, state.totalCount),
                        stringResource(R.string.workspace_running, state.runningCount),
                        stringResource(R.string.workspace_attention, state.attentionCount),
                    ),
                    selectedIndex = filter.ordinal,
                    onSelect = { filter = WorkspaceFilter.entries[it] },
                    size = Oe3GlassTabSize.Compact,
                    modifier = Modifier.testTag("instances:filter"),
                )
            }
        }
    }
    val listState = rememberLazyListState()
    Oe3ScrollToTopOnTabReselect(listState)

    Box(Modifier.fillMaxSize()) {
        OeScaffold(
            title = stringResource(R.string.ui3_instances_title),
            modifier = modifier.then(if (sheetItem != null && !retiring) Modifier.clearAndSetSemantics {} else Modifier),
            scrollOffsetPx = { listState.oeScrollOffsetPx() },
        ) {
            PullToRefreshBox(
                isRefreshing = state.isRefreshing,
                onRefresh = actions.refresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val wide = maxWidth >= 600.dp
                    Row(Modifier.fillMaxSize()) {
                        if (wide) Column(Modifier.weight(0.44f).verticalScroll(rememberScrollState())
                            .padding(start = Oe3Spacing.pageInset, end = Oe3Spacing.sm, top = LocalOe3PageTopPadding.current + Oe3Spacing.sm,
                                bottom = LocalOe3PageBottomPadding.current).testTag("instances:side-controls")) { controls() }
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.weight(0.56f).fillMaxSize().testTag("instances-list"),
                            contentPadding = PaddingValues(
                                start = Oe3Spacing.pageInset,
                                end = Oe3Spacing.pageInset,
                                top = LocalOe3PageTopPadding.current + Oe3Spacing.sm,
                                bottom = LocalOe3PageBottomPadding.current,
                            ),
                        ) {
                            if (!wide) item(key = "instances:header", contentType = "controls") { controls() }
                            state.progress?.let { progress ->
                                item(key = "instances:progress") {
                                    ProgressBanner(progress = progress)
                                }
                            }
                            if (state.listFailed) {
                                item(key = "instances:read-error") { Column {
                                    WorkspaceNotice(stringResource(R.string.workspace_read_failed))
                                    Oe3Button(text = stringResource(R.string.workspace_retry), onClick = actions.refresh)
                                } }
                            } else if (!state.hasInstances) {
                                item(key = "instances:empty") {
                                    EmptyCard(actions = actions)
                                }
                            } else {
                                if (groups.isEmpty()) item(key = "instances:no-match") {
                                    WorkspaceNotice(stringResource(R.string.workspace_no_match))
                                }
                                groups.forEach { group ->
                                    item(key = InstancesListKeys.group(group.kind), contentType = "group") {
                                        GroupHeader(group = group)
                                    }
                                    items(
                                        items = group.items,
                                        key = { item -> InstancesListKeys.item(item.id) },
                                        contentType = { "instance" },
                                    ) { item ->
                                        Oe3CardEnterMotion(
                                            entered = cardsEntered,
                                            modifier = oe3AnimateListItem()
                                                .padding(bottom = Oe3Spacing.xs),
                                        ) {
                                            val moreFocus = remember { FocusRequester() }
                                            LaunchedEffect(restoreFocusId) { if (restoreFocusId == item.id) { moreFocus.requestFocus(); restoreFocusId = null } }
                                            WorkspaceLaunchCard(item.id, actions.launchWithReceipt, { actions.launch(item.id) }) { launch, failure ->
                                                InstanceCard(
                                                    moreFocus = moreFocus, failure = failure,
                                                    item = item,
                                                    onOpen = { actions.openInstance(item.id) },
                                                    onPrimary = {
                                                        when (item.primaryAction) {
                                                            InstancePrimaryAction.Terminal -> actions.openTerminal(item.id)
                                                            InstancePrimaryAction.Launch -> launch()
                                                            InstancePrimaryAction.Details -> actions.openInstance(item.id)
                                                            InstancePrimaryAction.Logs -> actions.openLogs(item.id)
                                                            InstancePrimaryAction.Resume -> actions.resume(item.id)
                                                        }
                                                    },
                                                    onMore = { sheetGeneration++; sheetInstanceId = item.id },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        sheetItem?.let { item ->
            val generation = sheetGeneration
            androidx.compose.runtime.key(item.id, generation) {
                InstanceActionsSheet(
                    item = item, actions = actions,
                    onRetire = { if (generation == sheetGeneration && item.id == sheetInstanceId) retiring = true },
                    onDismiss = {
                        if (generation == sheetGeneration && item.id == sheetInstanceId) {
                            sheetInstanceId = null
                            restoreFocusId = item.id
                        }
                    },
                )
            }
        }
    }
}

/**
 * 页内动作行（UI-02）：标题上移后只剩「新建 / 导入」两个按钮。
 *
 * 两个入口仍留在列表内而不是顶栏动作槽：`instances-create` /
 * `instances-import` 是既有语义用例的锚点，移到栏外会让
 * `performScrollToNode` 失真；顶栏动作槽留给后续页面级动作。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PageHeader(actions: InstancesActions) {
    val colors = Oe3ThemeValues.colors
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = Oe3Spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(Oe3Spacing.xs),
        verticalArrangement = Arrangement.spacedBy(Oe3Spacing.xs),
    ) {
        Oe3Button(
            text = stringResource(R.string.ui3_instances_create),
            onClick = actions.createInstance,
            modifier = Modifier
                .heightIn(min = InstancesSpec.headerActionHeight)
                .testTag("instances-create"),
            size = Oe3ButtonSize.Compact,
            leading = {
                Oe3Icon(image = Oe3Icons.Create, contentDescription = null, tint = colors.onPrimary.oe3Color())
            },
        )
        Oe3Button(
            text = stringResource(R.string.ui3_instances_import),
            onClick = actions.importArchive,
            style = Oe3ButtonStyle.Tonal,
            modifier = Modifier
                .heightIn(min = InstancesSpec.headerActionHeight)
                .testTag("instances-import"),
            size = Oe3ButtonSize.Compact,
        )
    }
}

@Composable
private fun WorkspaceSearch(query: String, onQueryChange: (String) -> Unit) {
    val colors = Oe3ThemeValues.colors
    val field = colors.surfaceRaised.oe3Color()
    val ink = ThemeColors.readable(colors.onSurface, colors.surfaceRaised).oe3Color()
    val muted = ThemeColors.readable(colors.onSurfaceVariant, colors.surfaceRaised).oe3Color()
    val focus = ThemeColors.readable(colors.primary, colors.surfaceRaised, 3.0).oe3Color()
    val shape = oeCardShape()
    TextField(
        value = query,
        onValueChange = onQueryChange,
        singleLine = true,
        label = { Text(stringResource(R.string.workspace_search), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = {
            Oe3Icon(image = Oe3Icons.Search, contentDescription = null, tint = muted)
        },
        shape = shape,
        modifier = Modifier.fillMaxWidth().clip(shape).testTag("instances:search"),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = field,
            unfocusedContainerColor = field,
            focusedTextColor = ink,
            unfocusedTextColor = ink,
            focusedLabelColor = muted,
            unfocusedLabelColor = muted,
            focusedIndicatorColor = focus,
            unfocusedIndicatorColor = Color.Transparent,
            cursorColor = focus,
        ),
    )
}

@Composable
private fun MetaLine(state: InstancesUiState) {
    val colors = Oe3ThemeValues.colors
    Text(
        text = if (state.listFailed) {
            stringResource(R.string.workspace_read_failed)
        } else if (state.hasInstances) {
            stringResource(
                R.string.ui3_instances_meta_summary,
                state.totalCount,
                state.runningCount,
            )
        } else {
            stringResource(R.string.ui3_instances_meta_empty)
        },
        style = Oe3Typography.style(Oe3TextRole.Meta),
        color = colors.onSurfaceVariant.oe3Color(),
        modifier = Modifier.padding(top = Oe3Spacing.xxs, bottom = Oe3Spacing.sm),
    )
}

@Composable
private fun ProgressBanner(progress: InstancesProgressUi) {
    val colors = Oe3ThemeValues.colors
    Oe3Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = Oe3Spacing.sm)
            .testTag("instances-progress"),
        shape = oeCardShape(),
        contentPadding = PaddingValues(Oe3Spacing.md),
    ) {
        Text(
            text = progress.statusText,
            style = Oe3Typography.style(Oe3TextRole.Body),
            color = colors.onSurface.oe3Color(),
            modifier = Modifier
                .testTag("instances-progress-text")
                // 进度文案由创建流程异步更新，读屏应播报而不是等焦点。
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
        progress.fraction?.let { fraction ->
            Spacer(Modifier.height(Oe3Spacing.sm))
            val progressLabel = stringResource(R.string.ui3_instances_progress_description)
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(InstancesSpec.progressBarHeight)
                    .clip(Oe3Shapes.pill)
                    .semantics { contentDescription = progressLabel }
                    .testTag("instances-progress-bar"),
                color = colors.primary.oe3Color(),
                trackColor = colors.surfaceHigh.oe3Color(),
                strokeCap = StrokeCap.Round,
                gapSize = 0.dp,
                drawStopIndicator = {},
            )
        }
    }
}

@Composable
private fun GroupHeader(group: InstanceGroupUi) {
    val label = stringResource(
        R.string.ui3_instances_group_count,
        stringResource(group.kind.titleRes),
        group.count,
    )
    Oe3SectionHeader(
        title = label,
        modifier = Modifier
            .semantics { heading() }
            .testTag("instances-group-${group.kind.name.lowercase()}"),
    )
}

@Composable
private fun EmptyCard(actions: InstancesActions) {
    val colors = Oe3ThemeValues.colors
    Oe3Card(modifier = Modifier.fillMaxWidth(), shape = oeCardShape()) {
        Oe3EmptyState(
            title = stringResource(R.string.ui3_instances_empty_title),
            description = stringResource(R.string.ui3_instances_empty_body),
            modifier = Modifier.testTag("instances-empty"),
            graphic = {
                Box(
                    modifier = Modifier
                        .size(Oe3Sizes.minTouchTarget + Oe3Spacing.xs)
                        .clip(RoundedCornerShape(Oe3Shapes.md))
                        .background(colors.surfaceRaised.oe3Color()),
                    contentAlignment = Alignment.Center,
                ) {
                    Oe3Icon(image = Oe3Icons.Instances, contentDescription = null)
                }
            },
            action = {
                Oe3Button(
                    text = stringResource(R.string.ui3_instances_empty_cta),
                    onClick = actions.createInstance,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = InstancesSpec.actionHeight)
                        .testTag("instances-empty-cta"),
                )
            },
        )
    }
}

/**
 * 实例大卡。
 *
 * 票面同时要求“卡片整体可点且有描述”和卡内主操作/更多，所以这里有意在可点
 * [Oe3Card] 里保留两个按钮——这是对 Oe3Card “单节点”建议的显式例外。为了
 * 不让读屏只听到重复的“终端/更多”，两个按钮各自带上实例名描述。
 */
@Composable
private fun InstanceCard(
    item: InstanceRowUi,
    onOpen: () -> Unit,
    onPrimary: () -> Unit,
    onMore: () -> Unit,
    moreFocus: FocusRequester,
    failure: String?,
    modifier: Modifier = Modifier,
) {
    val colors = Oe3ThemeValues.colors
    val statusLabel = stringResource(item.workspaceLabel)
    val description = stringResource(
        R.string.ui3_instances_card_description,
        item.name,
        statusLabel,
        item.specsText,
        listOfNotNull(item.runtimeIdentity.label, item.runtimeIdentity.graphicsLabel).joinToString("，"),
    )
    val primaryLabel = stringResource(item.primaryAction.labelRes)
    val primaryDescription = stringResource(
        R.string.ui3_instances_action_description,
        item.name,
        primaryLabel,
    )
    val moreLabel = stringResource(R.string.ui3_instances_action_more)
    val moreDescription = stringResource(
        R.string.ui3_instances_action_description,
        item.name,
        moreLabel,
    )
    val primaryIcon: ImageVector = when (item.primaryAction) {
        InstancePrimaryAction.Terminal -> Oe3Icons.Terminal
        InstancePrimaryAction.Launch -> Oe3Icons.Power
        InstancePrimaryAction.Resume -> Oe3Icons.Update
        InstancePrimaryAction.Logs -> Oe3Icons.Terminal
        InstancePrimaryAction.Details -> Oe3Icons.About
    }

    Oe3Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("instances-card-${item.id}")
            .semantics { contentDescription = description },
        shape = oeCardShape(),
        onClick = onOpen,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            DistroWell(distroId = item.distroId)
            Spacer(Modifier.width(Oe3Spacing.iconTextGap))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name,
                    style = oeCardTitleStyle(),
                    color = colors.onSurface.oe3Color(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.ui3_instances_card_id, item.shortId),
                    style = MonoCaptionStyle,
                    color = colors.onSurfaceVariant.oe3Color(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = item.specsText,
                    style = Oe3Typography.style(Oe3TextRole.Caption),
                    color = colors.onSurfaceVariant.oe3Color(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                item.ipAddress?.let { ip ->
                    Text(
                        text = stringResource(R.string.ui3_instances_card_ip, ip),
                        style = MonoCaptionStyle,
                        color = colors.onSurfaceVariant.oe3Color(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Spacer(Modifier.height(Oe3Spacing.xs))
        BadgeRow(
            statusChip = { StatusChip(item) },
            engineBadge = {
                Oe3RuntimeIdentityBadge(
                    identity = item.runtimeIdentity,
                    modifier = Modifier.testTag("instances-engine-${item.id}"),
                    emphasized = false,
                )
            },
        )

        failure?.let { WorkspaceNotice(it) }
        Spacer(Modifier.height(Oe3Spacing.sm))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Oe3Button(
                text = primaryLabel,
                onClick = onPrimary,
                enabled = item.primaryEnabled,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = InstancesSpec.actionHeight)
                    .semantics { contentDescription = primaryDescription }
                    .testTag("instances-primary-${item.id}"),
                leading = {
                    Oe3Icon(
                        image = primaryIcon,
                        contentDescription = null,
                        tint = if (item.primaryEnabled) {
                            colors.onPrimary.oe3Color()
                        } else {
                            colors.onPrimary.oe3Color().copy(alpha = 0.5f)
                        },
                    )
                },
            )
            Spacer(Modifier.width(Oe3Spacing.xs))
            Oe3Button(
                text = moreLabel,
                onClick = onMore,
                style = Oe3ButtonStyle.Text,
                size = Oe3ButtonSize.Standard,
                modifier = Modifier
                    .focusRequester(moreFocus).semantics { contentDescription = moreDescription }
                    .testTag("instances-more-${item.id}"),
            )
        }
    }
}

/** 状态 chip：文字是语义，圆点只是权重提示；不设点击，所以不占 48dp 命中区。 */
@Composable
private fun StatusChip(item: InstanceRowUi) {
    val status = item.status
    val instanceId = item.id
    val colors = Oe3ThemeValues.colors
    val dot = when (item.workspace) {
        WorkspaceInstanceStatus.Running -> colors.primary.oe3Color()
        WorkspaceInstanceStatus.Starting, WorkspaceInstanceStatus.Paused -> colors.accent.oe3Color()
        WorkspaceInstanceStatus.Offline, WorkspaceInstanceStatus.Unavailable -> colors.onSurfaceVariant.oe3Color()
        WorkspaceInstanceStatus.NeedsAttention -> colors.error.oe3Color()
    }
    // The dot keeps its status hue. Only the text role of this non-interactive chip is overridden.
    val selected = item.workspace == WorkspaceInstanceStatus.Running
    val chipColors = remember(colors, selected) {
        if (selected) colors.copy(primary = colors.workspaceStatusText(colors.primaryContainer))
        else colors.copy(onSurfaceVariant = colors.workspaceStatusText(colors.surfaceHigh))
    }
    CompositionLocalProvider(LocalOe3Colors provides chipColors) {
        Oe3Chip(
            label = stringResource(item.workspaceLabel),
            selected = selected,
            modifier = Modifier.testTag("instances-status-${status.name.lowercase()}-$instanceId"),
            leading = {
                Text(item.workspace.mark, color = dot,
                    style = Oe3Typography.style(Oe3TextRole.Caption), modifier = Modifier.clearAndSetSemantics {})
            },
        )
    }
}

/**
 * 状态 chip 与引擎徽标的自适应行。chip 内 Text 的单行省略会把测量宽度压回
 * 剩余空间，FlowRow 的换行判断因此失效（UI-16 真机复现：窄宽设备上徽标被
 * 挤在同一行截断）；这里按理想宽度决定徽标是否独占一行。
 */
@Composable
private fun BadgeRow(
    statusChip: @Composable () -> Unit,
    engineBadge: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    SubcomposeLayout(modifier = modifier) { constraints ->
        val gap = Oe3Spacing.xs.roundToPx()
        val statusMeasurable = subcompose("badge-row-status", statusChip)
        val engineMeasurable = subcompose("badge-row-engine", engineBadge)
        // 内在宽度才是理想宽度：测量宽度会被剩余空间压窄（chip 内 Text 单行省略
        // 会“装进”约束），换行判断必须用 intrinsic。
        val statusNatural = statusMeasurable.first().maxIntrinsicWidth(Constraints.Infinity)
        val engineNatural = engineMeasurable.first().maxIntrinsicWidth(Constraints.Infinity)
        val rowConstraints = constraints.copy(minWidth = 0)

        if (statusNatural + gap + engineNatural <= constraints.maxWidth) {
            val statusPlaceable = statusMeasurable.first().measure(rowConstraints)
            val enginePlaceable = engineMeasurable.first().measure(rowConstraints)
            val height = maxOf(statusPlaceable.height, enginePlaceable.height)
            layout(statusPlaceable.width + gap + enginePlaceable.width, height) {
                statusPlaceable.placeRelative(0, (height - statusPlaceable.height) / 2)
                enginePlaceable.placeRelative(
                    statusPlaceable.width + gap,
                    (height - enginePlaceable.height) / 2,
                )
            }
        } else {
            // 徽标独占一行，使用整张卡宽度换行。
            val statusPlaceable = statusMeasurable.first().measure(rowConstraints)
            val enginePlaced = engineMeasurable.first().measure(rowConstraints)
            val height = statusPlaceable.height + gap + enginePlaced.height
            layout(maxOf(statusPlaceable.width, enginePlaced.width), height) {
                statusPlaceable.placeRelative(0, 0)
                enginePlaced.placeRelative(0, statusPlaceable.height + gap)
            }
        }
    }
}

@Composable
private fun DistroWell(distroId: String) {
    val colors = Oe3ThemeValues.colors
    Box(
        modifier = Modifier
            .size(InstancesSpec.distroWell)
            .clip(RoundedCornerShape(Oe3Shapes.md))
            .background(colors.surfaceRaised.oe3Color()),
        contentAlignment = Alignment.Center,
    ) {
        Oe3Icon(
            image = Oe3DistroIcons.of(distroId),
            contentDescription = null,
            tint = Oe3IconTint.of(selected = false),
        )
    }
}

/**
 * “更多”动作表：电源、桌面、日志、导出、删除。
 *
 * 动作可用性来自 [InstanceRowUi] 的能力位；禁用项保留在原位，让用户看到
 * 为什么现在不能做，而不是整行消失。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InstanceActionsSheet(
    item: InstanceRowUi,
    actions: InstancesActions,
    onDismiss: () -> Unit,
    onRetire: () -> Unit = {},
) {
    val colors = Oe3ThemeValues.colors
    val statusLabel = stringResource(item.workspaceLabel)

    val reduced = Oe3ThemeValues.info.reducedMotion
    val state = rememberOe3GlassSheetState(Oe3SheetAnchor.Hidden)
    var presented by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { state.settle(Oe3SheetAnchor.Expanded, reduced); presented = true }
    val dismiss = { state.settle(Oe3SheetAnchor.Hidden, reduced) }
    val retiring = presented && state.anchor == Oe3SheetAnchor.Hidden
    LaunchedEffect(retiring, state.isFlying) {
        if (retiring) {
            onRetire()
            if (!state.isFlying) onDismiss()
        }
    }
    val entryFocus = remember { FocusRequester() }
    val paneLabel = stringResource(R.string.ui3_instances_action_description, item.name, stringResource(R.string.ui3_instances_action_more))
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // The platform window fences TalkBack, keyboard and pointer while open. Drop the fence at
        // close *intent*, not spring completion; the retiring window only paints the last frame.
        RetiringSheetWindow(retiring)
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            if (!retiring) Box(Modifier.fillMaxSize().testTag("instances-sheet-scrim")
                .clickable(interactionSource = null, indication = null, onClick = dismiss)
                .clearAndSetSemantics {})
            Oe3AnchoredGlassSheet(state, reduced, Modifier.fillMaxWidth().height(maxHeight * 0.68f)) {
                Column(
                    modifier = Modifier.fillMaxSize().semantics { paneTitle = paneLabel }
                        .clip(RoundedCornerShape(topStart = Oe3Shapes.xl, topEnd = Oe3Shapes.xl))
                        .background(colors.surface.oe3Color()).verticalScroll(rememberScrollState())
                        .padding(horizontal = Oe3Spacing.pageInset, vertical = Oe3Spacing.sm),
                ) {
                    Oe3Button(text = stringResource(R.string.workspace_dismiss), onClick = dismiss,
                        style = Oe3ButtonStyle.Text, modifier = Modifier.focusRequester(entryFocus))
                    LaunchedEffect(Unit) { entryFocus.requestFocus() }
                    Text(
                        text = item.name,
                        style = Oe3Typography.style(Oe3TextRole.Section),
                        color = colors.onSurface.oe3Color(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(
                            R.string.ui3_instances_sheet_subtitle,
                            statusLabel,
                            item.shortId,
                        ),
                        style = Oe3Typography.style(Oe3TextRole.Caption),
                        color = colors.onSurfaceVariant.oe3Color(),
                    )
                    Spacer(Modifier.height(Oe3Spacing.sm))
                    if (item.workspace == WorkspaceInstanceStatus.NeedsAttention && item.canLaunch) SheetAction(
                        icon = Oe3Icons.Update, label = stringResource(R.string.ui3_instances_action_launch), enabled = true,
                        modifier = Modifier.testTag("instances-sheet-relaunch"),
                    ) { actions.launch(item.id); dismiss() }
                    SheetAction(
                        icon = Oe3Icons.Power,
                        label = stringResource(R.string.ui3_instances_sheet_power),
                        enabled = item.canPowerOff,
                        modifier = Modifier.testTag("instances-sheet-power"),
                    ) {
                        actions.powerOff(item.id)
                        dismiss()
                    }
                    SheetAction(
                        icon = Oe3Icons.Workstation,
                        label = stringResource(R.string.ui3_instances_sheet_desktop),
                        enabled = item.canLaunchDesktop,
                        modifier = Modifier.testTag("instances-sheet-desktop"),
                    ) {
                        actions.openDesktop(item.id)
                        dismiss()
                    }
                    SheetAction(
                        icon = Oe3Icons.Terminal,
                        label = stringResource(R.string.ui3_instances_sheet_logs),
                        enabled = item.canShowLogs,
                        modifier = Modifier.testTag("instances-sheet-logs"),
                    ) {
                        actions.openLogs(item.id)
                        dismiss()
                    }
                    SheetAction(
                        icon = Oe3Icons.Import,
                        label = stringResource(R.string.ui3_instances_sheet_export),
                        enabled = item.canExport,
                        modifier = Modifier.testTag("instances-sheet-export"),
                    ) {
                        actions.exportInstance(item.id)
                        dismiss()
                    }
                    SheetAction(
                        icon = null,
                        label = stringResource(R.string.ui3_instances_sheet_delete),
                        enabled = item.canDelete,
                        danger = true,
                        modifier = Modifier.testTag("instances-sheet-delete"),
                    ) {
                        actions.deleteInstance(item.id)
                        dismiss()
                    }
                }
            }
        }
    }
}

/** Same-UID app window: let the original task receive input immediately during a visual exit. */
@Composable
private fun RetiringSheetWindow(retiring: Boolean) {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    DisposableEffect(window, retiring) {
        if (window == null || !retiring) return@DisposableEffect onDispose {}
        val flags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        val previousFlags = window.attributes.flags and flags
        val previousDim = window.attributes.dimAmount
        val previousAccessibility = window.decorView.importantForAccessibility
        window.addFlags(flags)
        window.setDimAmount(0f)
        window.decorView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        onDispose {
            window.clearFlags(flags)
            window.addFlags(previousFlags)
            window.setDimAmount(previousDim)
            window.decorView.importantForAccessibility = previousAccessibility
        }
    }
}

@Composable
private fun SheetAction(
    icon: ImageVector?,
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = Oe3ThemeValues.colors
    val ink: Color = when {
        !enabled -> colors.onSurfaceVariant.oe3Color().copy(alpha = 0.4f)
        danger -> colors.error.oe3Color()
        else -> colors.onSurface.oe3Color()
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = Oe3Sizes.interactiveMinHeight(Oe3Spacing.rowHeight))
            .clip(RoundedCornerShape(Oe3Shapes.sm))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = Oe3Spacing.rowHorizontal, vertical = Oe3Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Oe3Icon(image = icon, contentDescription = null, tint = ink)
            Spacer(Modifier.width(Oe3Spacing.iconTextGap))
        }
        Text(
            text = label,
            style = Oe3Typography.style(Oe3TextRole.BodyStrong),
            color = ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
