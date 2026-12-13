package io.github.nyzeep.orchestella.ui.screens.dashboard

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.animation.core.animateFloatAsState
import io.github.nyzeep.orchestella.ui.oe3.motion.Oe3HeroCardFeedback
import io.github.nyzeep.orchestella.ui.oe3.motion.Oe3HeroPhase
import io.github.nyzeep.orchestella.ui.oe3.motion.Oe3LiveDot
import io.github.nyzeep.orchestella.ui.oe3.motion.rememberOe3HeroLaunchController
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import io.github.nyzeep.orchestella.ui.shell.OeWorkspaceControlCapsule
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Button
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3ButtonStyle
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Card
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Chip
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3EmptyState
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3ListRow
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Ring
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3RuntimeIdentityBadge
import io.github.nyzeep.orchestella.ui.oe3.components.OeCardHeader
import io.github.nyzeep.orchestella.ui.oe3.components.oe3Color
import io.github.nyzeep.orchestella.ui.oe3.components.oeCardTitleStyle
import io.github.nyzeep.orchestella.ui.oe3.components.workspaceHeroLight
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3DistroIcons
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3Icon
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3IconTint
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3Icons
import io.github.nyzeep.orchestella.ui.oe3.motion.Oe3CardEnterMotion
import io.github.nyzeep.orchestella.ui.oe3.motion.oe3AnimateListItem
import io.github.nyzeep.orchestella.ui.oe3.theme.LocalOe3ThemeInfo
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.oe3.tokens.LocalOe3PageBottomPadding
import io.github.nyzeep.orchestella.ui.oe3.tokens.LocalOe3PageTopPadding
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Shapes
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3ColorTokens
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3MaterialRole
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Sizes
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Spacing
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3TextRole
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Typography
import io.github.nyzeep.orchestella.ui.design.tokens.OeMotion
import io.github.nyzeep.orchestella.ui.screens.common.formatGigabytes
import io.github.nyzeep.orchestella.ui.shell.Oe3ScrollToTopOnTabReselect
import io.github.nyzeep.orchestella.ui.shell.OeScaffold
import io.github.nyzeep.orchestella.ui.shell.OeScaffoldAction
import io.github.nyzeep.orchestella.ui.shell.oeCardShape
import io.github.nyzeep.orchestella.ui.shell.oeScrollOffsetPx
import io.github.nyzeep.orchestella.ui.theme.ThemeColors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 页面级几何常量；语义与命中区断言直接读这里。 */
object DashboardSpec {
    /** “打开终端”是主卡唯一主动作，命中区不得低于 48dp。 */
    val terminalButtonHeight = Oe3Sizes.button

    /** 存储进度环的基础尺寸。 */
    val ringDiameter = 56.dp
    val ringStroke = 5.dp

    /** 指标读数由壳层每 3 秒刷新一次。 */
    const val refreshSeconds = 3

    // --- 编辑态几何（UI-09） ------------------------------------------------

    /** 删除徽标的视觉直径；命中区仍走 [Oe3Sizes.minTouchTarget]。 */
    val editBadgeVisual = 28.dp

    /** 删除徽标内的减号图标。 */
    val editBadgeIcon = 16.dp

    /**
     * 拖起时的瞬态投影。规格只说「e2」——FlClash 的 e2 是自定义多层阴影，
     * 这里用单层 8dp elevation 近似，且只在拖拽瞬间存在，绝不用静态投影
     * 表达层级（层级走色阶）。
     */
    val editDragElevation = 8.dp

    /** 徽标与卡片右上角的留白。 */
    val editBadgeInset = 6.dp
}

/** LazyColumn 的固定槽位 key；卡片 key 由 [DashboardCardId.itemKey] 生成。 */
private const val KEY_META = "dashboard:meta"
private const val KEY_RUNTIME_RECOMMENDATION = "dashboard:runtime-recommendation"
private const val KEY_RESTORE = "dashboard:restore"

private fun DashboardCardId.itemKey(): String = "card:$name"

private fun cardIdFromKey(key: String): DashboardCardId? =
    key.removePrefix("card:").let { parsed ->
        DashboardCardId.entries.firstOrNull { it.name == parsed }
    }

/**
 * 编辑态的拖拽会话（UI-09）。一次只拖一张卡：key 是被拖卡的槽位 key，
 * dragOffsetPx 是手指下的瞬态位移（px），lift 0→1 驱动「拖起」的
 * scale 1.03 + 瞬态投影 ramp（easeOut，时长走 [OeMotion]）。
 */
private class DashboardDragState {
    var draggingKey: String? by mutableStateOf(null)
    val dragOffset = Animatable(0f)
    val lift = Animatable(0f)
}

/**
 * 编辑态待机摆动的 Modifier：sin 旋转 ±0.7°、cos 位移 ±1.25dp、周期 3600ms，
 * 每卡按 [phaseIndex]（卡身份的 ordinal，稳定不随重排变化）错开相位。
 *
 * [paused] 在拖拽瞬间压平振幅（被拖卡静止），不销毁过渡，松手后继续。
 * 减动效（`areAnimatorsEnabled()==false` 经壳层折算成 motion token 归零）
 * 时不创建过渡，卡片完全静止。
 */
@Composable
private fun rememberEditWiggleModifier(enabled: Boolean, paused: Boolean, phaseIndex: Int): Modifier {
    val motion = Oe3ThemeValues.motion
    if (!enabled || motion.editWiggle.durationMillis == 0) return Modifier
    val period = motion.editWiggle.durationMillis
    val progress = rememberInfiniteTransition(label = "dashboardEditWiggle").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = period, easing = LinearEasing),
            initialStartOffset = StartOffset((phaseIndex * OeMotion.EDIT_WIGGLE_PHASE_STEP_MS) % period),
        ),
        label = "dashboardEditWiggleProgress",
    )
    return Modifier.graphicsLayer {
        val amplitude = if (paused) 0f else 1f
        val angle = (progress.value * 2f * PI.toFloat())
        rotationZ = OeMotion.EDIT_WIGGLE_ROTATION_DEG * amplitude * sin(angle)
        translationY = OeMotion.EDIT_WIGGLE_SHIFT_DP.dp.toPx() * amplitude * cos(angle)
    }
}

/**
 * 编辑态出现动画（UI-09：200ms，scale 0.92→1 + fade）。只在编辑态下新组合
 * 进来的卡（恢复显示的那张）播放：`remember` 持有的过渡态在翻牌进/出编辑态
 * 时不重建，所以整页进入编辑不会重播。减动效下首帧即终态。
 */
@Composable
private fun DashboardEditAppearMotion(isEditing: Boolean, content: @Composable () -> Unit) {
    val reduced = LocalOe3ThemeInfo.current.reducedMotion
    // 无 key 的 remember：过渡态只在卡槽首次组合时创建。浏览态入场的卡从
    // 可见态开始（不重播）；编辑态下新组合的卡（恢复显示）才播放出现动画。
    val appeared = remember {
        MutableTransitionState(!isEditing || reduced).apply { targetState = true }
    }
    AnimatedVisibility(
        visibleState = appeared,
        enter = fadeIn(tween(OeMotion.EDIT_APPEAR_MS, easing = OeMotion.easeOutCubicEasing)) +
            scaleIn(
                initialScale = OeMotion.EDIT_APPEAR_SCALE_FROM,
                animationSpec = tween(OeMotion.EDIT_APPEAR_MS, easing = OeMotion.easeOutCubicEasing),
            ),
    ) {
        content()
    }
}

/**
 * 生产装配：编辑态持久层挂在应用的单一设置文件（`orchestella_settings`）上。
 * 预览与截图传显式 [DashboardEditState]，绕开真实偏好。
 */
@Composable
internal fun rememberDashboardEditState(): DashboardEditState {
    val context = LocalContext.current
    val store = remember(context) { SharedPreferencesDashboardEditStore(context) }
    return rememberSaveable(saver = Saver(
        save = { it.isEditing }, restore = { editing -> DashboardEditState(store).apply { setEditing(editing) } },
    )) { DashboardEditState(store) }
}

/**
 * 工作站页：当前实例 + 存储 + 两台指标 + 最近实例，全部是**自带标题**的
 * 卡片（UI-09：卡外分区标题退役），整页按 [DashboardEditState] 的顺序排列。
 *
 * 页面只读 [DashboardUiState]；路由、真实动作与 3 秒刷新由 UI3-12 接线。
 * 独立可预览，不依赖壳层。
 *
 * v4（UI-02）：整页 `background` 与页内 30sp 标题已删除 —— 标题交给
 * [OeScaffold]，页面本体保持透明，壳层背景层才有机会露出来。
 *
 * v4（UI-04）：存储卡与最近实例卡的标题移入卡内 `title` 槽。
 *
 * v4（UI-09）：卡片全部标题内嵌（指标分区头退役，CPU/内存各自带标题）；
 * 右上 44dp 动作槽承载「编辑卡片布局 → 对勾保存」；编辑态为同页状态切换
 * （严禁弹窗）——长按拖拽整卡重排、28dp 圆形删除徽标只做隐藏（绝不删数据，
 * 恢复入口在列表尾部的 chips 行）、待机摆动 ±0.7°/±1.25dp、拖起 scale 1.03
 * + 瞬态投影；顺序与隐藏集合写穿到设置偏好，杀进程重进仍在。动效时长全部
 * 来自 [OeMotion]，减动效下摆动静止、动画直接落位。
 */
@Composable
fun DashboardScreen(
    state: DashboardUiState,
    actions: DashboardActions,
    modifier: Modifier = Modifier,
    edit: DashboardEditState = rememberDashboardEditState(),
) {
    val listState = rememberLazyListState()
    Oe3ScrollToTopOnTabReselect(listState)
    OeScaffold(
        title = stringResource(
            if (edit.isEditing) R.string.ui3_dashboard_edit_title else R.string.ui3_dashboard_title,
        ),
        modifier = modifier,
        actions = listOf(
            OeScaffoldAction(
                icon = if (edit.isEditing) Oe3Icons.Check else Oe3Icons.Edit,
                contentDescription = stringResource(
                    if (edit.isEditing) R.string.ui3_dashboard_edit_save else R.string.ui3_dashboard_edit_enter,
                ),
                onClick = { edit.setEditing(!edit.isEditing) },
                testTag = "dashboard:edit-toggle",
                materialRole = Oe3MaterialRole.ControlChrome,
            ),
        ),
        scrollOffsetPx = { listState.oeScrollOffsetPx() },
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            DashboardCardList(state, actions, edit, listState, wide = maxWidth >= 600.dp)
        }
    }
}

@Composable
private fun DashboardCardList(
    state: DashboardUiState,
    actions: DashboardActions,
    edit: DashboardEditState,
    listState: LazyListState,
    wide: Boolean,
) {
    val drag = remember { DashboardDragState() }
    val scope = rememberCoroutineScope()
    // 卡片入场只播一次（spec §1.5 cardEnter；tab 切换回来不重播）。
    var cardsEntered by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { cardsEntered = true }

    val moveUpLabel = stringResource(R.string.ui3_dashboard_edit_move_up)
    val moveDownLabel = stringResource(R.string.ui3_dashboard_edit_move_down)
    val hideLabel = stringResource(R.string.ui3_dashboard_edit_hide)
    val recommendedRuntime = state.recommendedRuntime
    val recommendationReason = state.recommendationReason?.takeUnless(String::isBlank)

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .testTag("dashboard:cards"),
        contentPadding = PaddingValues(
            start = Oe3Spacing.pageInset,
            end = Oe3Spacing.pageInset,
            top = LocalOe3PageTopPadding.current + Oe3Spacing.sm,
            bottom = LocalOe3PageBottomPadding.current,
        ),
        verticalArrangement = Arrangement.spacedBy(Oe3Spacing.gridGap),
    ) {
        item(key = KEY_META) {
            Text(
                text = metaLine(state),
                style = Oe3Typography.style(Oe3TextRole.Meta),
                color = Oe3ThemeValues.colors.onSurfaceVariant.oe3Color(),
                modifier = Modifier.padding(bottom = Oe3Spacing.xs),
            )
        }
        if (wide && !edit.isEditing && edit.visible.size > 1) {
            item(key = "dashboard:two-pane", contentType = "workspace") {
                Row(Modifier.fillMaxWidth().testTag("dashboard:two-pane"), horizontalArrangement = Arrangement.spacedBy(Oe3Spacing.gridGap)) {
                    // Reading order follows the user's saved layout, even if Primary was moved or hidden.
                    val first = edit.visible.first()
                    Column(Modifier.weight(1f)) { DashboardSlotContent(first, state, actions) }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Oe3Spacing.gridGap)) {
                        edit.visible.drop(1).forEach { id -> androidx.compose.runtime.key(id) { DashboardSlotContent(id, state, actions) } }
                    }
                }
            }
        } else {
            items(edit.visible, key = { it.itemKey() }, contentType = { it }) { cardId ->
                Oe3CardEnterMotion(entered = cardsEntered, modifier = oe3AnimateListItem()) {
                    DashboardCardSlot(cardId, state, actions, edit, drag, listState, scope, moveUpLabel, moveDownLabel, hideLabel)
                }
            }
        }
        if (state.hasInstances && (recommendedRuntime != null || recommendationReason != null)) {
            item(key = KEY_RUNTIME_RECOMMENDATION) { Recommendation(state) }
        }
        if (edit.isEditing && edit.hidden.isNotEmpty()) {
            item(key = KEY_RESTORE) {
                RestoreRow(edit = edit)
            }
        }
    }
}

@Composable
private fun DashboardCardSlot(
    cardId: DashboardCardId,
    state: DashboardUiState,
    actions: DashboardActions,
    edit: DashboardEditState,
    drag: DashboardDragState,
    listState: LazyListState,
    scope: CoroutineScope,
    moveUpLabel: String,
    moveDownLabel: String,
    hideLabel: String,
) {
    val cardShape = oeCardShape()
    val isDragging = drag.draggingKey == cardId.itemKey()
    val wiggle = rememberEditWiggleModifier(
        enabled = edit.isEditing,
        paused = isDragging,
        phaseIndex = cardId.ordinal,
    )
    // Compose 1.11 的自定义无障碍动作返回「是否已处理」。
    val moveUp = CustomAccessibilityAction(moveUpLabel) {
        val visibleIndex = edit.visible.indexOf(cardId)
        if (visibleIndex > 0) {
            edit.moveVisible(visibleIndex, visibleIndex - 1)
            true
        } else {
            false
        }
    }
    val moveDown = CustomAccessibilityAction(moveDownLabel) {
        val visibleIndex = edit.visible.indexOf(cardId)
        if (visibleIndex in 0 until edit.visible.lastIndex) {
            edit.moveVisible(visibleIndex, visibleIndex + 1)
            true
        } else {
            false
        }
    }
    val hideAction = CustomAccessibilityAction(hideLabel) {
        edit.hide(cardId)
        true
    }

    val reducedMotion = Oe3ThemeValues.info.reducedMotion
    DashboardEditAppearMotion(isEditing = edit.isEditing) {
        Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(edit.isEditing, cardId, reducedMotion) {
                        if (!edit.isEditing) return@pointerInput
                        detectDragGesturesAfterLongPress(
                            onDragStart = {
                                if (drag.draggingKey == null) {
                                    drag.draggingKey = cardId.itemKey()
                                    scope.launch {
                                        drag.dragOffset.snapTo(0f)
                                        if (reducedMotion) {
                                            drag.lift.snapTo(1f)
                                        } else {
                                            drag.lift.animateTo(
                                                1f,
                                                tween(OeMotion.EDIT_DRAG_LIFT_MS, easing = OeMotion.easeOutCubicEasing),
                                            )
                                        }
                                    }
                                }
                            },
                            onDrag = { change, dragAmount ->
                                val currentKey = drag.draggingKey ?: return@detectDragGesturesAfterLongPress
                                change.consume()
                                val layout = listState.layoutInfo
                                val dragging = layout.visibleItemsInfo
                                    .firstOrNull { it.key == currentKey }
                                    ?: return@detectDragGesturesAfterLongPress
                                val neighbours = layout.visibleItemsInfo.filter { info ->
                                    val key = info.key as? String
                                    key != null && key in edit.visible.map { it.itemKey() } && key != currentKey
                                }
                                val next = if (dragAmount.y > 0f) {
                                    neighbours.filter { it.offset > dragging.offset }.minByOrNull { it.offset }
                                } else {
                                    neighbours.filter { it.offset < dragging.offset }.maxByOrNull { it.offset }
                                }
                                var delta = dragAmount.y
                                if (next != null) {
                                    val anticipatedCenter = dragging.offset +
                                        drag.dragOffset.targetValue + dragAmount.y + dragging.size / 2f
                                    val nextCenter = next.offset + next.size / 2f
                                    val crossed = if (dragAmount.y > 0f) {
                                        anticipatedCenter > nextCenter
                                    } else {
                                        anticipatedCenter < nextCenter
                                    }
                                    if (crossed) {
                                        val fromId = cardIdFromKey(currentKey)
                                        val toId = cardIdFromKey(next.key as? String ?: "")
                                        val from = fromId?.let { edit.visible.indexOf(it) } ?: -1
                                        val to = toId?.let { edit.visible.indexOf(it) } ?: -1
                                        if (from >= 0 && to >= 0) {
                                            edit.moveVisible(from, to)
                                            // 槽位互换后 item 的布局 offset 会跳，抵消掉，
                                            // 卡片在手指下保持不动。
                                            delta += dragging.offset - next.offset
                                        }
                                    }
                                }
                                scope.launch { drag.dragOffset.snapTo(drag.dragOffset.targetValue + delta) }
                            },
                            onDragEnd = { settleDrag(drag, scope, reducedMotion) },
                            onDragCancel = { settleDrag(drag, scope, reducedMotion) },
                        )
                    }
                    .graphicsLayer {
                        translationY = drag.dragOffset.value
                        val lifted = drag.lift.value
                        val scale = 1f + lifted * OeMotion.EDIT_DRAG_LIFT_SCALE_DELTA
                        scaleX = scale
                        scaleY = scale
                        // 拖起瞬态投影（v4 spec §1.4：阴影无，仅编辑态拖起时 e2）。
                        // 放在同一个 graphicsLayer 里，投影跟随位移与缩放；lift 归零
                        // 后 elevation 为 0，页面没有任何静态投影（层级走色阶）。
                        shape = cardShape
                        shadowElevation = DashboardSpec.editDragElevation.toPx() * lifted
                    }
                    .then(wiggle)
                    .semantics {
                        if (edit.isEditing) {
                            customActions = listOf(moveUp, moveDown, hideAction)
                        }
                    },
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (edit.isEditing) {
                        // A real editor row, not a touch overlay on the card's top-right action.
                        val cardName = stringResource(cardId.labelRes)
                        Row(Modifier.fillMaxWidth().padding(horizontal = DashboardSpec.editBadgeInset),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(cardName, modifier = Modifier.weight(1f).clearAndSetSemantics {},
                                style = Oe3Typography.style(Oe3TextRole.Meta),
                                color = Oe3ThemeValues.colors.onSurfaceVariant.oe3Color())
                            HideBadge(onHide = { edit.hide(cardId) },
                                hideLabel = "$hideLabel · $cardName",
                                modifier = Modifier.testTag("dashboard:hide:${cardId.name}"))
                        }
                    }
                    DashboardSlotContent(cardId, state, actions)
                }
            }
        }
}

/** 松手落位：scale/投影与残余位移都按拖起时长 easeOut 收回，再结束拖拽会话。 */
private fun settleDrag(drag: DashboardDragState, scope: CoroutineScope, reducedMotion: Boolean) {
    scope.launch {
        if (reducedMotion) {
            drag.lift.snapTo(0f)
            drag.dragOffset.snapTo(0f)
        } else {
            drag.lift.animateTo(0f, tween(OeMotion.EDIT_DRAG_LIFT_MS, easing = OeMotion.easeOutCubicEasing))
            drag.dragOffset.animateTo(0f, tween(OeMotion.EDIT_DRAG_LIFT_MS, easing = OeMotion.easeOutCubicEasing))
        }
        drag.draggingKey = null
    }
}

/** 编辑态的删除徽标：28dp 圆、errorContainer 底 + onErrorContainer 减号 16dp，右上对齐；命中区仍是 48dp。 */
@Composable
private fun HideBadge(
    onHide: () -> Unit,
    hideLabel: String,
    modifier: Modifier = Modifier,
) {
    val colors = Oe3ThemeValues.colors
    Box(
        modifier = modifier
            .size(Oe3Sizes.minTouchTarget)
            .clickable(role = Role.Button, onClick = onHide)
            .semantics { contentDescription = hideLabel },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(DashboardSpec.editBadgeVisual)
                .clip(CircleShape)
                .background(Color(colors.errorContainer)),
            contentAlignment = Alignment.Center,
        ) {
            Oe3Icon(
                image = Oe3Icons.Remove,
                contentDescription = null,
                tint = Color(colors.onErrorContainer),
                modifier = Modifier.size(DashboardSpec.editBadgeIcon),
            )
        }
    }
}

/** 编辑态尾部：被隐藏的卡以 chips 列出，点按恢复到原槽位（不是删除）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RestoreRow(edit: DashboardEditState) {
    Column {
        Text(
            text = stringResource(R.string.ui3_dashboard_edit_restore_hint),
            style = Oe3Typography.style(Oe3TextRole.Caption),
            color = Oe3ThemeValues.colors.onSurfaceVariant.oe3Color(),
        )
        Spacer(Modifier.height(Oe3Spacing.xxs))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Oe3Spacing.xs),
            verticalArrangement = Arrangement.spacedBy(Oe3Spacing.xs),
        ) {
            edit.hidden.forEach { cardId ->
                Oe3Chip(
                    label = stringResource(cardId.labelRes),
                    onClick = { edit.restore(cardId) },
                )
            }
        }
    }
}

@Composable
private fun metaLine(state: DashboardUiState): String = if (state.listFailed) {
    stringResource(R.string.workspace_read_failed)
} else if (state.primary == null) {
    stringResource(R.string.ui3_dashboard_meta_empty)
} else {
    stringResource(R.string.ui3_dashboard_meta_summary, state.instanceCount, state.runningCount)
}

@Composable
private fun DashboardSlotContent(id: DashboardCardId, state: DashboardUiState, actions: DashboardActions) {
    when (id) {
        DashboardCardId.Storage -> StorageCard(state.storage, actions.openStorageSettings)
        DashboardCardId.Metrics -> MetricsGroup(state)
        DashboardCardId.Recent -> RecentCard(state, actions.openInstance, actions.openAll)
        DashboardCardId.Primary -> PrimarySlot(state, actions)
    }
}

@Composable
private fun PrimarySlot(state: DashboardUiState, actions: DashboardActions) {
    if (state.listFailed) {
        Oe3Card(shape = oeCardShape()) {
            WorkspaceNotice(stringResource(R.string.workspace_read_failed))
            Oe3Button(text = stringResource(R.string.workspace_retry), onClick = actions.refresh)
        }
    } else if (state.primary != null) {
        LiveSessionContinuityDock(state.primary, actions)
    } else {
        WorkspaceHeroSurface {
            Oe3EmptyState(
                title = stringResource(R.string.workspace_first),
                description = stringResource(R.string.ui3_dashboard_empty_body),
                graphic = { Oe3Icon(image = Oe3Icons.Terminal, contentDescription = null) },
                action = {
                    Oe3Button(
                        text = stringResource(R.string.ui3_dashboard_create_instance),
                        onClick = actions.createInstance,
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
            )
            Recommendation(state)
        }
    }
}

/** An opaque accent light keeps the session card distinct in every glass tier. */
@Composable
private fun WorkspaceHeroSurface(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = Oe3ThemeValues.colors
    val pureBlack = Oe3ThemeValues.info.pureBlack
    Oe3Card(modifier.fillMaxWidth(), shape = oeCardShape(), contentPadding = PaddingValues(0.dp)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .workspaceHeroLight(colors.surface, colors.primary, colors.onSurface, colors.onSurfaceVariant, pureBlack)
                .padding(Oe3Spacing.cardPadding),
            verticalArrangement = Arrangement.spacedBy(Oe3Spacing.sm),
            content = content,
        )
    }
}

@Composable
private fun Recommendation(state: DashboardUiState) {
    if (state.recommendedRuntime == null && state.recommendationReason.isNullOrBlank()) return
    Column(Modifier.fillMaxWidth().padding(Oe3Spacing.sm), verticalArrangement = Arrangement.spacedBy(Oe3Spacing.xs)) {
        Text(stringResource(R.string.wizard_page_title), style = oeCardTitleStyle(), color = Oe3ThemeValues.colors.onSurface.oe3Color())
        state.recommendedRuntime?.let { Oe3RuntimeIdentityBadge(identity = it, emphasized = false) }
        state.recommendationReason?.let { Text(it, style = Oe3Typography.style(Oe3TextRole.Caption),
            color = Oe3ThemeValues.colors.onSurfaceVariant.oe3Color()) }
    }
}

@Composable
internal fun WorkspaceNotice(text: String) {
    Text(text, style = Oe3Typography.style(Oe3TextRole.Body), color = Oe3ThemeValues.colors.onSurface.oe3Color(),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LiveSessionContinuityDock(instance: DashboardInstanceUi, actions: DashboardActions) {
    val colors = Oe3ThemeValues.colors
    val operational = instance.workspace
    val canAttach = operational == WorkspaceInstanceStatus.Running && instance.canOpenTerminal
    val quickStart = operational == WorkspaceInstanceStatus.Offline && instance.canLaunch
    WorkspaceLaunchCard(instance.id, actions.launchWithReceipt, { actions.openTerminal(instance.id) }) { launch, error ->
        WorkspaceHeroSurface(Modifier.testTag("dashboard:primary")) {
            val label = if (operational == instance.status.workspace) instance.status.labelRes else operational.label(instance.status)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(Oe3Spacing.xs),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                if (canAttach || quickStart) {
                    Text(
                        stringResource(if (canAttach) R.string.workspace_resume else R.string.workspace_start),
                        style = Oe3Typography.style(Oe3TextRole.BodyStrong),
                        color = colors.onSurfaceVariant.oe3Color(),
                        modifier = Modifier.padding(end = Oe3Spacing.xs),
                    )
                }
                DashboardPill(label = stringResource(label), status = operational)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                DistroMark(instance.distroId)
                Spacer(Modifier.width(Oe3Spacing.iconTextGap))
                Column(Modifier.weight(1f)) {
                    Text(instance.name, style = Oe3Typography.style(Oe3TextRole.Brand), color = colors.onSurface.oe3Color())
                    Text(stringResource(R.string.ui3_dashboard_instance_specs, instance.cpuCores, instance.ramMb, instance.diskGb),
                        style = Oe3Typography.style(Oe3TextRole.Caption), color = colors.onSurfaceVariant.oe3Color())
                }
            }
            Oe3RuntimeIdentityBadge(identity = instance.runtimeIdentity, emphasized = false)
            if (canAttach || quickStart) {
                OeWorkspaceControlCapsule(modifier = Modifier.fillMaxWidth()) {
                    Oe3Button(
                        text = stringResource(if (canAttach) R.string.ui3_dashboard_open_terminal else R.string.ui3_instances_action_launch),
                        onClick = if (canAttach) ({ actions.openTerminal(instance.id) }) else launch,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(Oe3Spacing.xxs)
                            .heightIn(min = DashboardSpec.terminalButtonHeight)
                            .testTag("dashboard:continuity"),
                        leading = {
                            Oe3Icon(
                                image = if (canAttach) Oe3Icons.Terminal else Oe3Icons.Power,
                                contentDescription = null,
                                tint = colors.onPrimary.oe3Color(),
                            )
                        },
                    )
                }
            } else {
                Oe3Button(text = stringResource(R.string.ui3_instances_action_details), style = Oe3ButtonStyle.Tonal,
                    onClick = { actions.openInstance(instance.id) })
            }
            if (canAttach && instance.canOpenDesktop) Oe3Button(text = stringResource(R.string.ui3_instances_sheet_desktop),
                onClick = { actions.openDesktop(instance.id) }, style = Oe3ButtonStyle.Tonal, modifier = Modifier.testTag("dashboard:desktop"))
            error?.let { WorkspaceNotice(it) }
        }
    }
}

@Composable
private fun StorageCard(state: DashboardStorageUi, onOpenSettings: () -> Unit) {
    val colors = Oe3ThemeValues.colors
    val usedText = formatGigabytes(state.usedBytes)
    val totalText = formatGigabytes(state.totalBytes)
    val ringScale = Oe3ThemeValues.info.fontScale.coerceIn(1f, 1.45f)
    Oe3Card(Modifier.fillMaxWidth(), shape = oeCardShape(),
        contentPadding = PaddingValues(Oe3Spacing.md)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.ui3_dashboard_section_storage),
                style = oeCardTitleStyle(),
                color = colors.onSurface.oe3Color(),
                modifier = Modifier.weight(1f),
            )
            Oe3Button(
                text = stringResource(R.string.ui3_dashboard_storage_settings),
                onClick = onOpenSettings,
                style = Oe3ButtonStyle.Text,
            )
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(usedText, style = resourceValueStyle(), color = colors.onSurface.oe3Color())
                Text(stringResource(R.string.ui3_dashboard_storage_total, totalText),
                    style = Oe3Typography.style(Oe3TextRole.Caption), color = colors.onSurfaceVariant.oe3Color())
            }
            Spacer(Modifier.width(Oe3Spacing.sm))
            Oe3Ring(progress = displayFraction(state.fraction), diameter = DashboardSpec.ringDiameter * ringScale,
                ringWidth = DashboardSpec.ringStroke,
                color = ThemeColors.readable(colors.primary, colors.surfaceHigh, 3.0).oe3Color(),
                trackColor = colors.surfaceHigh.oe3Color(), contentDescription = stringResource(
                    R.string.ui3_dashboard_storage_ring_description, state.percent, usedText, totalText)) {
                Text("${state.percent}%", style = Oe3Typography.style(Oe3TextRole.Caption),
                    color = colors.onSurface.oe3Color(), modifier = Modifier.clearAndSetSemantics {})
            }
        }
    }
}

/** Resource readings stay one editable slot and reflow with the actual pane width. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MetricsGroup(state: DashboardUiState) {
    val colors = Oe3ThemeValues.colors
    val minTwoColumnWidth = 220.dp * Oe3ThemeValues.info.fontScale.coerceAtLeast(1f)
    Oe3Card(Modifier.fillMaxWidth(), shape = oeCardShape(), contentPadding = PaddingValues(Oe3Spacing.md)) {
        Text(
            text = stringResource(R.string.ui3_dashboard_section_metrics),
            style = oeCardTitleStyle(),
            color = colors.onSurface.oe3Color(),
        )
        Spacer(Modifier.height(Oe3Spacing.sm))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val twoColumns = maxWidth >= minTwoColumnWidth
            // Divide whole pixels so two equal tiles and the gap fit an odd-width pane.
            val tileWidth = if (twoColumns) with(LocalDensity.current) {
                ((constraints.maxWidth - Oe3Spacing.gridGap.roundToPx()) / 2).toDp()
            } else maxWidth
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Oe3Spacing.gridGap),
                verticalArrangement = Arrangement.spacedBy(Oe3Spacing.gridGap),
                maxItemsInEachRow = if (twoColumns) 2 else 1,
            ) {
                MetricCard(
                    title = stringResource(R.string.ui3_dashboard_metric_cpu),
                    value = if (state.cpu.enabled) "${state.cpu.instanceCores}" else {
                        stringResource(R.string.ui3_dashboard_metric_placeholder)
                    },
                    caption = if (state.cpu.enabled) {
                        stringResource(R.string.ui3_dashboard_metric_cpu_caption, state.cpu.hostCores)
                    } else {
                        stringResource(R.string.ui3_dashboard_metric_placeholder_caption)
                    },
                    fraction = state.cpu.fraction,
                    barColor = colors.primary,
                    modifier = Modifier.width(tileWidth),
                )
                MetricCard(
                    title = stringResource(R.string.ui3_dashboard_metric_ram),
                    value = if (state.ram.enabled) formatGigabytes(state.ram.usedBytes) else {
                        stringResource(R.string.ui3_dashboard_metric_placeholder)
                    },
                    caption = if (state.ram.enabled) {
                        stringResource(
                            R.string.ui3_dashboard_metric_ram_caption,
                            formatGigabytes(state.ram.totalBytes),
                        )
                    } else {
                        stringResource(R.string.ui3_dashboard_metric_placeholder_caption)
                    },
                    fraction = state.ram.fraction,
                    barColor = colors.accent,
                    modifier = Modifier.width(tileWidth),
                )
            }
        }
        Spacer(Modifier.height(Oe3Spacing.xs))
        Text(
            text = stringResource(R.string.ui3_dashboard_metric_refresh, DashboardSpec.refreshSeconds),
            style = Oe3Typography.style(Oe3TextRole.Caption),
            color = colors.onSurfaceVariant.oe3Color(),
        )
    }
}

@Composable
private fun MetricCard(
    title: String,
    value: String,
    caption: String,
    fraction: Float,
    barColor: Int,
    modifier: Modifier = Modifier,
) {
    val colors = Oe3ThemeValues.colors
    val fill = colors.surfaceRaised
    val muted = ThemeColors.readable(colors.onSurfaceVariant, fill).oe3Color()
    val progress = displayFraction(fraction)
    Column(
        modifier = modifier
            .background(fill.oe3Color(), RoundedCornerShape(Oe3Shapes.md))
            .padding(Oe3Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Oe3Spacing.xxs),
    ) {
        Text(
            text = title,
            style = Oe3Typography.style(Oe3TextRole.BodyStrong),
            color = muted,
        )
        Text(value, style = resourceValueStyle(), color = ThemeColors.readable(colors.onSurface, fill).oe3Color())
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth().height(4.dp).clearAndSetSemantics {},
            color = ThemeColors.readable(barColor, colors.surfaceHigh, 3.0).oe3Color(),
            trackColor = colors.surfaceHigh.oe3Color(),
            strokeCap = StrokeCap.Round,
            gapSize = 0.dp,
            drawStopIndicator = {},
        )
        Text(caption, style = Oe3Typography.style(Oe3TextRole.Caption), color = muted)
    }
}

@Composable
private fun resourceValueStyle() = Oe3Typography.style(Oe3TextRole.Brand).copy(fontFeatureSettings = "tnum")

@Composable
private fun displayFraction(value: Float): Float {
    if (Oe3ThemeValues.info.reducedMotion) return value
    return animateFloatAsState(value, tween(OeMotion.DURATION_SHORT_MS), label = "host reading").value
}

@Composable
private fun RecentCard(state: DashboardUiState, onOpenInstance: (String) -> Unit, onOpenAll: () -> Unit) {
    val colors = Oe3ThemeValues.colors
    Oe3Card(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(0.dp),
        shape = oeCardShape(),
        // UI-04/UI-09：零内边距卡用 OeCardHeader 作卡内标题，16dp 与行对齐。
        title = {
            OeCardHeader(title = stringResource(R.string.ui3_dashboard_section_recent))
        },
    ) {
        if (state.recent.isEmpty()) {
            Text(
                text = stringResource(R.string.ui3_dashboard_recent_empty),
                style = Oe3Typography.style(Oe3TextRole.Body),
                color = colors.onSurfaceVariant.oe3Color(),
                modifier = Modifier.padding(
                    horizontal = Oe3Spacing.rowHorizontal,
                    vertical = Oe3Spacing.md,
                ),
            )
        } else {
            state.recent.forEachIndexed { index, item ->
                Oe3ListRow(
                    title = item.name,
                    subtitle = item.workspace.mark + " " + stringResource(item.workspace.label(item.status)),
                    leading = {
                        Oe3Icon(
                            image = Oe3DistroIcons.of(item.distroId),
                            contentDescription = null,
                            tint = Oe3IconTint.of(selected = false),
                        )
                    },
                    onClick = { onOpenInstance(item.id) },
                    showDivider = index < state.recent.lastIndex,
                )
            }
        }
        Oe3Button(text = stringResource(R.string.workspace_all_instances), onClick = onOpenAll,
            style = Oe3ButtonStyle.Text,
            modifier = Modifier.align(Alignment.End).padding(end = Oe3Spacing.xs).testTag("dashboard:all-instances"))
    }
}

/** 发行版单色标记，放在卡片首列的 48dp well 内。 */
@Composable
private fun DistroMark(distroId: String) {
    val colors = Oe3ThemeValues.colors
    Box(
        modifier = Modifier
            .size(Oe3Sizes.minTouchTarget)
            .clip(RoundedCornerShape(Oe3Shapes.md))
            .background(colors.primaryContainer.oe3Color()),
        contentAlignment = Alignment.Center,
    ) {
        Oe3Icon(
            image = Oe3DistroIcons.of(distroId),
            contentDescription = null,
            tint = ThemeColors.readable(colors.primary, colors.primaryContainer, 3.0).oe3Color(),
        )
    }
}

/**
 * 状态 / 引擎 chip。文字永远表达语义，颜色只是辅助；不设点击，所以不占
 * 48dp 命中区，视觉高度 28dp。
 */
internal fun Oe3ColorTokens.workspaceStatusText(fill: Int): Int = ThemeColors.readable(onSurface, fill)

@Composable
private fun DashboardPill(label: String, status: WorkspaceInstanceStatus) {
    val colors = Oe3ThemeValues.colors
    val (fill, ink) = when (status) {
        WorkspaceInstanceStatus.Running -> colors.primaryContainer to colors.primary
        WorkspaceInstanceStatus.Starting, WorkspaceInstanceStatus.Paused -> colors.surfaceHigh to colors.accent
        WorkspaceInstanceStatus.Offline, WorkspaceInstanceStatus.Unavailable -> colors.surfaceHigh to colors.onSurfaceVariant
        WorkspaceInstanceStatus.NeedsAttention -> {
            ThemeColors.blend(colors.surface, colors.error, 0.18f) to colors.error
        }
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(Oe3Shapes.sm))
            .background(fill.oe3Color())
            .heightIn(min = 28.dp)
            .padding(horizontal = 10.dp, vertical = Oe3Spacing.xxs)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (status == WorkspaceInstanceStatus.Running) {
            Oe3LiveDot(ink.oe3Color(), running = true, visible = true, reduced = Oe3ThemeValues.info.reducedMotion)
        } else Text(status.mark, color = ink.oe3Color(), modifier = Modifier.clearAndSetSemantics {})
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = Oe3Typography.style(Oe3TextRole.Caption),
            color = colors.workspaceStatusText(fill).oe3Color(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** A single, rounded feedback layer on the source card; no overlay steals navigation or stop taps. */
@Composable
internal fun WorkspaceLaunchCard(
    id: String,
    launch: ((String, (String?) -> Unit) -> Unit)?,
    legacyLaunch: () -> Unit,
    content: @Composable (start: () -> Unit, failure: String?) -> Unit,
) {
    val reduced = Oe3ThemeValues.info.reducedMotion
    val controller = rememberOe3HeroLaunchController(reduced)
    var failure by rememberSaveable(id) { mutableStateOf<String?>(null) }
    val ink = Oe3ThemeValues.colors.onSurface.oe3Color()
    Oe3HeroCardFeedback(controller, id, reduced, ink, Modifier.fillMaxWidth().clip(oeCardShape())) { bounds ->
        content({
            if (launch == null) legacyLaunch()
            else controller.launch(id, bounds) { attempt ->
                failure = null
                launch(id) { error ->
                    controller.finish(attempt, error)
                    failure = (controller.phase as? Oe3HeroPhase.ReboundingFailure)?.reason
                }
            }
        }, failure)
    }
}
