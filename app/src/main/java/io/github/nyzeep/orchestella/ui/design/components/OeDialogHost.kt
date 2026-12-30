package io.github.nyzeep.orchestella.ui.design.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import android.view.MotionEvent
import android.widget.FrameLayout
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.annotation.MainThread
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.nyzeep.orchestella.ui.design.tokens.OeFonts
import io.github.nyzeep.orchestella.ui.design.tokens.OeShape
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3DialogButton
import io.github.nyzeep.orchestella.ui.oe3.components.oe3Color
import io.github.nyzeep.orchestella.ui.oe3.motion.rememberOe3Transition
import io.github.nyzeep.orchestella.ui.oe3.tokens.OeSpring
import io.github.nyzeep.orchestella.ui.design.tokens.OeMotion
import io.github.nyzeep.orchestella.ui.oe3.motion.Oe3MotionSystem
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.oe3.theme.LocalOe3CornerRadius
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Spacing
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3TextRole
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Typography
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import io.github.nyzeep.orchestella.ui.theme.ThemeColors
import io.github.nyzeep.orchestella.TerminalActivity
import io.github.nyzeep.orchestella.LocalEditorActivity
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.function.Consumer
import java.util.function.IntConsumer

/**
 * 全项目唯一的对话框实现（UI-15 §2）。
 *
 * 为什么不用 Material 的对话框构建器：v4 之后弹窗语言只有一种——32dp
 * 圆角（`OeShape.alert`）、`surface` 底、Oe3 字体与间距。平台 Dialog 的
 * 圆角与排版由系统主题决定，改一处控件要连带动整个 overlay，正是本波要
 * 清掉的第四套语言。
 *
 * 为什么是「Activity 内容层的 Compose 覆盖层」而不是 `Dialog` 窗口：
 * 1. `TerminalActivity` 历史上是 `Activity`，对话框若走 Dialog 窗口就需要
 *    手工补 ViewTree 生命周期所有者；内容层覆盖层随宿主 view tree 自然拿到
 *    所有者。
 * 2. 终端画面是自绘 View，覆盖层是它的兄弟节点，层级上天然在上；不会出现
 *    Dialog 窗口与 SurfaceView 抢 z 序的问题。
 * 3. 返回键走 `BackHandler`，与壳层 `OeBackStack` 的拦截顺序一致。
 *
 * 覆层只在有对话框时挂载，关闭即摘除；不常驻，因此不干扰页面触摸。
 */
class OeDialogHost private constructor(activity: Activity) {

    // 宿主用弱引用：hosts 是静态 WeakHashMap，若 value 强持 key（Activity），
    // 整条链会让 key 永远可达，Activity 泄漏。弱引用后 entry 随 Activity 一起回收。
    private val activityRef = WeakReference(activity)

    private val current = mutableStateOf<OeDialogSpec?>(null)
    private var overlay: DialogLayer? = null
    private val displayed = mutableStateOf<OeDialogSpec?>(null)
    private var returnFocus: WeakReference<View>? = null

    // A fading ComposeView can still consume Android touch events. Reject them at the
    // host boundary, before Compose hit testing, so the sibling below receives DOWN.
    private class DialogLayer(context: Context, val accepts: () -> Boolean) : FrameLayout(context) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean = accepts() && super.dispatchTouchEvent(event)
    }
    private var blockedSiblings = emptyList<SiblingState>()

    private val reducedMotion = mutableStateOf(Oe3MotionSystem.isReducedMotion(activity))

    fun show(spec: OeDialogSpec) {
        val activity = activityRef.get() ?: return
        activity.runOnUiThread {
            val host = activityRef.get() ?: return@runOnUiThread
            if (host.isFinishing) return@runOnUiThread
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && host.isDestroyed) {
                return@runOnUiThread
            }
            val previous = current.value
            if (previous == null) returnFocus = host.window.decorView.findFocus()?.let(::WeakReference)
            current.value = spec
            displayed.value = spec
            ensureOverlay()
            overlay?.apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            }
            updateModalSiblings(spec.modal)
            if (previous !== spec) previous?.onDismissed?.invoke(false)
        }
    }

    fun dismiss() = dismiss(userInitiated = false)

    private fun dismiss(userInitiated: Boolean) {
        val dismissed = current.value ?: return
        current.value = null
        updateModalSiblings(false)
        overlay?.apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            clearFocus()
        }
        returnFocus?.get()?.takeIf { it.isAttachedToWindow }?.requestFocus()
        returnFocus = null
        if (reducedMotion.value || overlay?.findViewTreeLifecycleOwner()?.lifecycle?.currentState
            ?.isAtLeast(Lifecycle.State.STARTED) == false) removeAfterEvent()
        dismissed.onDismissed?.invoke(userInitiated)
    }

    private fun removeAfterEvent() {
        val old = overlay ?: return
        old.post {
            if (current.value == null && overlay === old) {
                overlay = null
                displayed.value = null
                (old.parent as? ViewGroup)?.removeView(old)
            }
        }
    }

    private fun dismissIfShowing(spec: OeDialogSpec, userInitiated: Boolean): Boolean {
        if (current.value !== spec) return false
        dismiss(userInitiated)
        return true
    }

    private data class SiblingState(
        val view: View,
        val accessibilityImportance: Int,
        val descendantFocusability: Int?,
    )

    private fun updateModalSiblings(modal: Boolean) {
        if (!modal) {
            blockedSiblings.forEach { state ->
                state.view.importantForAccessibility = state.accessibilityImportance
                if (state.descendantFocusability != null) {
                    (state.view as ViewGroup).descendantFocusability = state.descendantFocusability
                }
            }
            blockedSiblings = emptyList()
            return
        }
        val content = overlay?.parent as? ViewGroup ?: return
        if (blockedSiblings.isNotEmpty()) return
        blockedSiblings = buildList {
            for (index in 0 until content.childCount) {
                val sibling = content.getChildAt(index)
                if (sibling === overlay) continue
                val group = sibling as? ViewGroup
                add(SiblingState(sibling, sibling.importantForAccessibility, group?.descendantFocusability))
                sibling.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                group?.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            }
        }
    }

    /** A handle can dismiss only its own dialog, even if the host has shown another one. */
    class Handle internal constructor(private val host: OeDialogHost, spec: OeDialogSpec) {
        private val specRef = WeakReference(spec)

        @MainThread
        fun isShowing(): Boolean = specRef.get()?.let { host.current.value === it && host.overlay != null } ?: false

        fun dismiss() {
            val spec = specRef.get() ?: return
            host.activityRef.get()?.runOnUiThread {
                host.dismissIfShowing(spec, userInitiated = false)
            }
        }
    }

    private fun ensureOverlay() {
        if (overlay != null) return
        val activity = activityRef.get() ?: return
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        reducedMotion.value = Oe3MotionSystem.isReducedMotion(activity)
        val themeStore = ThemeStore(activity)
        val terminal = activity is TerminalActivity || activity is LocalEditorActivity
        val glass = themeStore.uiGlassMode() != "off" && !themeStore.uiPureBlack()
        val view = DialogLayer(activity) { current.value != null }
        val compose = ComposeView(activity).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                val theme = remember { themeStore.resolve() }
                val textScale = remember { themeStore.textScaleFactor() }
                Oe3Theme(
                    theme = theme,
                    pureBlack = terminal && theme.isDark && themeStore.uiPureBlack(),
                    textScale = textScale,
                    reduceMotion = reducedMotion.value,
                    cornerRadiusDp = themeStore.cornerRadiusDpOrNull(),
                ) {
                    val spec = displayed.value
                    val open = current.value != null
                    val instant = reducedMotion.value
                    val transition = rememberOe3Transition(if (instant && open) 1f else 0f, OeSpring.SheetSettle)
                    LaunchedEffect(open, instant) {
                        transition.moveTo(if (open) 1f else 0f, instant)
                        if (!open) {
                            snapshotFlow { transition.value }.first { it == 0f }
                            removeAfterEvent()
                        }
                    }
                    if (spec != null) OeDialogOverlay(spec, open, terminal, glass && !instant,
                        progress = { if (instant) (if (open) 1f else 0f) else transition.value.coerceIn(0f, 1f) },
                        onDismiss = { dismissIfShowing(spec, userInitiated = true) })

                }
            }
        }
        view.addView(compose, FrameLayout.LayoutParams(-1, -1))
        var stopAnimatorScaleObserver: (() -> Unit)? = null
        var stopLifecycleObserver: (() -> Unit)? = null
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.findViewTreeLifecycleOwner()?.lifecycle?.let { lifecycle ->
                    val listener = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_STOP && current.value == null) removeAfterEvent()
                    }
                    lifecycle.addObserver(listener)
                    stopLifecycleObserver = { lifecycle.removeObserver(listener) }
                }
                stopAnimatorScaleObserver = Oe3MotionSystem.observeAnimatorScale(v.context) {
                    if (v.isAttachedToWindow) reducedMotion.value = Oe3MotionSystem.isReducedMotion(v.context)
                }
                reducedMotion.value = Oe3MotionSystem.isReducedMotion(v.context)
            }

            override fun onViewDetachedFromWindow(v: View) {
                stopAnimatorScaleObserver?.invoke()
                stopAnimatorScaleObserver = null
                stopLifecycleObserver?.invoke()
                stopLifecycleObserver = null
                // Window or content replacement can remove the current overlay directly.
                if (overlay === v) {
                    overlay = null
                    displayed.value = null
                    dismiss()
                }
            }
        })
        root.addView(
            view,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        overlay = view
    }

    companion object {
        private val hosts = WeakHashMap<Activity, OeDialogHost>()

        @JvmStatic
        fun attach(activity: Activity): OeDialogHost =
            hosts.getOrPut(activity) { OeDialogHost(activity) }

        /** Java 调用点的入口（View 体系拿不到 Activity 时先解包 Context）。 */
        @JvmStatic
        fun of(context: Context): OeDialogHost? =
            context.findActivity()?.let { attach(it) }
    }
}

/** 对话框描述：所有 View 世界的确认/选择/输入都归一到这一个形状。 */
class OeDialogSpec(
    val title: String,
    val message: String? = null,
    val items: List<String> = emptyList(),
    val onItemSelected: ((Int) -> Unit)? = null,
    val input: OeDialogInput? = null,
    /** 长文本（许可证、说明）：等宽可选、限高滚动。 */
    val longText: String? = null,
    val positive: OeDialogAction? = null,
    val neutral: OeDialogAction? = null,
    val negative: OeDialogAction? = null,
    val cancelable: Boolean = true,
    val testTag: String? = null,
    val modal: Boolean = false,
    val onDismissed: ((userInitiated: Boolean) -> Unit)? = null,
) {
    // Update long-running work in place. Replacing the dialog resets focus and scroll.
    internal var progressMessage by mutableStateOf<String?>(null)
}

class OeDialogInput(
    val label: String? = null,
    val initial: String = "",
    val monospace: Boolean = false,
    val multiline: Boolean = false,
)

/**
 * [onClick] 收到输入框当前文本；没有输入框时为空串。点按先关窗再回调，
 * 回调里可以直接 `show` 下一个对话框（旧的已开始摘除）。
 */
class OeDialogAction(
    val label: String,
    val destructive: Boolean = false,
    val onClick: (String) -> Unit = {},
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OeDialogOverlay(spec: OeDialogSpec, open: Boolean, terminal: Boolean, glass: Boolean, progress: () -> Float, onDismiss: () -> Boolean) {
    val colors = Oe3ThemeValues.colors
    val shape = RoundedCornerShape(if (terminal) LocalOe3CornerRadius.current ?: OeShape.alert else OeShape.alert)
    val surface = if (terminal) ThemeColors.blend(colors.surface, colors.primary, 0.06f) else colors.surface
    val titleInk = if (terminal) ThemeColors.readable(colors.primary, surface) else colors.onSurface
    val bodyInk = if (terminal) ThemeColors.readable(colors.onSurfaceVariant, surface) else colors.onSurfaceVariant
    val document = key(spec) { rememberScrollState() }
    var input by remember(spec) { mutableStateOf(spec.input?.initial.orEmpty()) }
    val cancelFocus = remember(spec) { if (spec.modal && spec.negative != null) FocusRequester() else null }
    LaunchedEffect(cancelFocus, open) { if (open) cancelFocus?.requestFocus() }

    fun actionFocus(action: OeDialogAction): Modifier =
        if (action === spec.negative && cancelFocus != null) {
            Modifier.focusRequester(cancelFocus).focusProperties { canFocus = true }
        } else Modifier

    BackHandler(enabled = open) { if (spec.cancelable) onDismiss() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(if (open) Modifier else Modifier.clearAndSetSemantics { })
            .graphicsLayer { alpha = progress() }
            .background(Color.Black.copy(alpha = 0.32f))
            .pointerInput(spec) {
                detectTapGestures { if (spec.cancelable) onDismiss() }
            }
            .then(when {
                terminal -> Modifier.safeDrawingPadding().padding(vertical = Oe3Spacing.sm)
                spec.modal -> Modifier.imePadding()
                else -> Modifier
            }),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.graphicsLayer {
            val p = progress()
            scaleX = OeMotion.DIALOG_SPRING_SCALE_FROM + (1f - OeMotion.DIALOG_SPRING_SCALE_FROM) * p
            scaleY = scaleX
        }) {
            Column(
                modifier = Modifier
                    .padding(horizontal = Oe3Spacing.xl)
                    .widthIn(max = 560.dp)
                    .clip(shape)
                    .then(
                        if (glass) Modifier.background(
                            androidx.compose.ui.graphics.Brush.verticalGradient(
                                listOf(
                                    ThemeColors.blend(surface, colors.primary, .085f).oe3Color(),
                                    surface.oe3Color().copy(alpha = .98f),
                                    ThemeColors.blend(surface, colors.primary, .025f).oe3Color(),
                                ),
                            ),
                        ) else Modifier.background(surface.oe3Color()),
                    )
                    .pointerInput(Unit) { detectTapGestures { } }
                    .then(spec.testTag?.let { Modifier.testTag(it) } ?: Modifier)
                    .then(if (spec.modal) Modifier.semantics { paneTitle = spec.title } else Modifier)
                    // The title, body, choices and actions must remain reachable
                    // even if only a few lines fit above the landscape keyboard.
                    .then(if (terminal) Modifier.verticalScroll(document) else Modifier)
                    .padding(
                        start = Oe3Spacing.xl,
                        end = Oe3Spacing.xl,
                        top = Oe3Spacing.xl,
                        bottom = Oe3Spacing.sm,
                    ),
            ) {
                Text(
                    text = spec.title,
                    style = Oe3Typography.style(Oe3TextRole.Section),
                    color = titleInk.oe3Color(),
                )

                (spec.progressMessage ?: spec.message)?.let { message ->
                    val scroll = if (spec.modal && !terminal) {
                        Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                    } else Modifier
                    Text(
                        text = message,
                        modifier = Modifier.padding(top = Oe3Spacing.sm).then(scroll),
                        style = Oe3Typography.style(Oe3TextRole.Body),
                        color = bodyInk.oe3Color(),
                    )
                }

                if (spec.items.isNotEmpty()) {
                    Column(modifier = Modifier.padding(top = Oe3Spacing.sm)) {
                        spec.items.forEachIndexed { index, label ->
                            Text(
                                text = label,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(if (terminal) Modifier
                                        .padding(vertical = 2.dp)
                                        .clip(RoundedCornerShape(OeShape.md))
                                        .background(colors.surfaceRaised.oe3Color()) else Modifier)
                                    .heightIn(min = 48.dp)
                                    .clickable {
                                        if (onDismiss()) spec.onItemSelected?.invoke(index)
                                    }
                                    .padding(horizontal = if (terminal) Oe3Spacing.md else 0.dp, vertical = Oe3Spacing.sm),
                                style = Oe3Typography.style(Oe3TextRole.Body),
                                color = if (terminal) ThemeColors.readable(colors.onSurface, colors.surfaceRaised).oe3Color()
                                    else colors.onSurface.oe3Color(),
                                maxLines = if (terminal) Int.MAX_VALUE else 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                spec.input?.let { inputSpec ->
                    val focusRequester = remember(spec) { FocusRequester() }
                    LaunchedEffect(spec, open) { if (open) focusRequester.requestFocus() }
                    inputSpec.label?.let { label ->
                        Text(
                            text = label,
                            modifier = Modifier.padding(top = Oe3Spacing.md),
                            style = Oe3Typography.style(Oe3TextRole.Caption),
                            color = colors.onSurfaceVariant.oe3Color(),
                        )
                    }
                    BasicTextField(
                        value = input,
                        onValueChange = { input = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = Oe3Spacing.sm)
                            .clip(RoundedCornerShape(OeShape.md))
                            .background(colors.surfaceHigh.oe3Color())
                            .focusRequester(focusRequester)
                            .padding(horizontal = Oe3Spacing.lg, vertical = Oe3Spacing.md),
                        textStyle = Oe3Typography.style(Oe3TextRole.Body).copy(
                            color = colors.onSurface.oe3Color(),
                            fontFamily = if (inputSpec.monospace) OeFonts.JetBrainsMono else null,
                        ),
                        cursorBrush = SolidColor(colors.primary.oe3Color()),
                        maxLines = if (inputSpec.multiline) 6 else 1,
                    )
                }

                spec.longText?.let { text ->
                    SelectionContainer {
                        Text(
                            text = text,
                            modifier = Modifier
                                .padding(top = Oe3Spacing.md)
                                .heightIn(max = 360.dp)
                                .verticalScroll(rememberScrollState()),
                            style = Oe3Typography.style(Oe3TextRole.Caption),
                            color = colors.onSurfaceVariant.oe3Color(),
                        )
                    }
                }

                val actions = buildList {
                    addAll(listOfNotNull(spec.neutral, spec.negative))
                    spec.positive?.let { add(it) }
                }
                if (actions.isNotEmpty()) {
                    // 三个及以上动作继续竖排。两动作在窄窗或大字时也可换行。
                    val stacked = actions.size > 2
                    val actionWidth = if (stacked) Modifier.fillMaxWidth() else Modifier
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = if (stacked) Oe3Spacing.sm else Oe3Spacing.md),
                        horizontalArrangement = Arrangement.End,
                        maxItemsInEachRow = if (stacked) 1 else 2,
                    ) {
                        actions.forEach { action ->
                            Oe3DialogButton(
                                text = action.label,
                                destructive = action.destructive,
                                containerColor = surface.oe3Color(),
                                modifier = actionFocus(action).then(actionWidth),
                                onClick = {
                                    if (onDismiss()) action.onClick(input)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun Context.findActivity(): Activity? {
    var context: Context? = this
    while (context is ContextWrapper) {
        if (context is Activity) return context
        context = context.baseContext
    }
    return null
}

/**
 * View 世界（Java）的便捷入口：只暴露基本类型，避免把 Compose 类型带进
 * Java 调用点。四个形态覆盖现存全部非 Compose 弹窗。
 */
object OeDialogs {

    @JvmStatic
    fun confirm(
        context: Context,
        title: String,
        message: String?,
        positiveLabel: String,
        negativeLabel: String?,
        destructive: Boolean,
        onPositive: Runnable,
    ) {
        confirm(context, title, message, positiveLabel, negativeLabel, destructive, false, onPositive, null)
    }

    /** Modal actions can release the caller's input before running the positive action. */
    @JvmStatic
    fun confirm(
        context: Context,
        title: String,
        message: String?,
        positiveLabel: String,
        negativeLabel: String?,
        destructive: Boolean,
        modal: Boolean,
        onPositive: Runnable,
        onDismissed: Consumer<Boolean>?,
    ): OeDialogHost.Handle? {
        val host = OeDialogHost.of(context) ?: return null
        val spec = OeDialogSpec(
            title = title,
            message = message,
            positive = OeDialogAction(positiveLabel, destructive) { onPositive.run() },
            negative = negativeLabel?.let { OeDialogAction(it) },
            modal = modal,
            onDismissed = onDismissed?.let { { userInitiated -> it.accept(userInitiated) } },
        )
        host.show(spec)
        return OeDialogHost.Handle(host, spec)
    }

    @JvmStatic
    fun choose(
        context: Context,
        title: String,
        items: Array<String>,
        onPick: IntConsumer,
    ) {
        val host = OeDialogHost.of(context) ?: return
        host.show(
            OeDialogSpec(
                title = title,
                items = items.toList(),
                onItemSelected = { index -> onPick.accept(index) },
            ),
        )
    }

    @JvmStatic
    fun input(
        context: Context,
        title: String,
        message: String?,
        initial: String,
        positiveLabel: String,
        negativeLabel: String?,
        multiline: Boolean,
        monospace: Boolean,
        onPositive: Consumer<String>,
    ) {
        val host = OeDialogHost.of(context) ?: return
        host.show(
            OeDialogSpec(
                title = title,
                message = message,
                input = OeDialogInput(
                    initial = initial,
                    monospace = monospace,
                    multiline = multiline,
                ),
                positive = OeDialogAction(positiveLabel) { text -> onPositive.accept(text) },
                negative = negativeLabel?.let { OeDialogAction(it) },
            ),
        )
    }

    /** 只用于「内容比按钮多」的确认（许可证、长说明）。 */
    @JvmStatic
    fun longText(
        context: Context,
        title: String,
        text: String,
        positiveLabel: String,
        onPositive: Runnable,
    ) {
        val host = OeDialogHost.of(context) ?: return
        host.show(
            OeDialogSpec(
                title = title,
                longText = text,
                positive = OeDialogAction(positiveLabel) { onPositive.run() },
            ),
        )
    }
}
