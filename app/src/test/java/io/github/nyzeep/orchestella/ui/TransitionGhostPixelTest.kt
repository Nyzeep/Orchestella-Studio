package io.github.nyzeep.orchestella.ui

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.provider.Settings
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.design.components.OeDialogAction
import io.github.nyzeep.orchestella.ui.design.components.OeDialogHost
import io.github.nyzeep.orchestella.ui.design.components.OeDialogSpec
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Card
import io.github.nyzeep.orchestella.ui.oe3.glass.GlassGateVerdict
import io.github.nyzeep.orchestella.ui.oe3.glass.Oe3GlassFrameGate
import io.github.nyzeep.orchestella.ui.oe3.motion.Oe3MotionSystem
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt

/** Android 对话框的动态减弱、120 Hz 玻璃性能门和按压反馈回归测试。 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w412dp-h915dp-mdpi")
class TransitionGhostPixelTest {

    @get:Rule
    val compose = createAndroidComposeRule(ComponentActivity::class.java)

    private companion object {
        const val DIALOG_TITLE = "W1-02 热切换对话框"
        const val DIALOG_TAG = "w102:dialog"
    }

    // =========================================================================
    // 必绿组 1：系统动画倍率热切换 → OeDialogHost 覆盖层实时跟随
    // =========================================================================

    /**
     * 系统动画倍率 1x→0x→1x 热切换后，已挂载的 [OeDialogHost] 覆盖层必须实时跟随。
     *
     * 断言路径：
     * 1. 1x 基线下 attach + show：覆盖层 ComposeView 挂到 `android.R.id.content`，
     *    attach 时在 `Settings.Global.ANIMATOR_DURATION_SCALE` URI 上注册
     *    ContentObserver；对话框入场动画（0.88 缩放 / α0.5 起步，α 补间 250ms）
     *    处于中段（冻结 mainClock，只显式推进 2 帧）。
     * 2. 只写 Settings.Global 的 0x 并触发观察者。ValueAnimator 仍为 1x，
     *    模拟平台更新进程缓存前收到设置通知。对话框应从设置读取 0x 并落位。
     * 3. 红线断言：切换后对话框立即稳定——再推进 1000ms 像素零变化（无动画残留）。
     *    若覆盖层不跟随（回归），入场弹簧/补间会在 mainClock 推进 1000ms 的窗口里
     *    继续演化，前后两帧必然不同。
     * 4. 0x→1x 恢复同理：内容不丢、已终态的对话框不被回切扰动。
     *
     * 帧时钟说明：compose 测试规则把窗口级 recomposer 工厂换成携带
     * TestMonotonicFrameClock 的共享实例（`AndroidComposeUiTestEnvironment`
     * `withWindowRecomposer`），对话框覆盖层的 ComposeView 与规则宿主同窗口，
     * 因此覆盖层动画同样受 mainClock 控制（Tier5HardeningTest 对话框用例同口径）。
     */
    @Test
    fun reduceMotionToggle_liveSwitchAndDialogSync() {
        val resolver = compose.activity.contentResolver
        val scaleUri = Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)

        // 基线 1x：Settings 值与 ValueAnimator 隐藏档位同步写。
        compose.runOnUiThread {
            Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            setAnimatorDurationScale(1f)
        }
        val host = OeDialogHost.attach(compose.activity)
        compose.setContent {
            Box(Modifier.fillMaxSize().background(Color.Magenta))
        }
        compose.waitForIdle()

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnUiThread {
                host.show(
                    OeDialogSpec(
                        title = DIALOG_TITLE,
                        message = "覆盖层实时跟随系统动画倍率",
                        positive = OeDialogAction("确定"),
                        testTag = DIALOG_TAG,
                    ),
                )
            }
            // 显式推进 2 帧：覆盖层完成首组合，1x 入场动画进行中（α≈0.67）。
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag(DIALOG_TAG).assertExists()
            compose.onNodeWithText(DIALOG_TITLE).assertExists()
            val dialogCenter = compose.onNodeWithTag(DIALOG_TAG)
                .fetchSemanticsNode().boundsInRoot.center
            val midFrame = captureContentBitmap()
            val midPixel = midFrame.getPixel(dialogCenter.x.roundToInt(), dialogCenter.y.roundToInt())

            // 模拟 Settings 通知先于 ValueAnimator 缓存更新。
            compose.runOnUiThread {
                // Robolectric's putFloat shadow also updates ValueAnimator;
                // putString changes only the backing setting.
                Settings.Global.putString(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, "0")
                assertTrue(ValueAnimator.areAnimatorsEnabled())
                resolver.notifyChange(scaleUri, null)
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            // 重组合 + LaunchedEffect(motion) 重启 + snapTo 终态：给足 4 帧。
            repeat(4) { compose.mainClock.advanceTimeByFrame() }
            compose.onNodeWithText(DIALOG_TITLE).assertExists()
            val settledAfterToggle = captureContentBitmap()
            compose.mainClock.advanceTimeBy(1000)
            val afterAdvance = captureContentBitmap()
            assertTrue(
                "0x 热切换后对话框必须立即稳定（无动画残留）：再推进 1000ms 像素必须不变",
                settledAfterToggle.sameAs(afterAdvance),
            )

            // 前置自检（证明断言有区分力）：切换前确处入场中段，像素未达终态。
            val settledPixel = settledAfterToggle.getPixel(
                dialogCenter.x.roundToInt(),
                dialogCenter.y.roundToInt(),
            )
            assertTrue(
                "前置自检失败：1x 入场中帧像素(mid=$midPixel)已等于终态(settled=$settledPixel)，" +
                    "采样窗口未落在动画中段",
                midPixel != settledPixel,
            )

            // 0x → 1x 恢复：同理热切换，内容不丢、终态不扰动。
            compose.runOnUiThread {
                Settings.Global.putString(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, "1")
                resolver.notifyChange(scaleUri, null)
                assertFalse(Oe3MotionSystem.isReducedMotion(compose.activity))
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            repeat(4) { compose.mainClock.advanceTimeByFrame() }
            compose.onNodeWithText(DIALOG_TITLE).assertExists()
            val restored1 = captureContentBitmap()
            compose.mainClock.advanceTimeBy(1000)
            val restored2 = captureContentBitmap()
            assertTrue(
                "恢复 1x 后已终态的对话框必须保持稳定（回切不扰动）",
                restored1.sameAs(restored2),
            )
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        compose.onNodeWithTag(DIALOG_TAG).assertExists()
        compose.onNodeWithText(DIALOG_TITLE).assertExists()
    }

    /**
     * R-03（W2-05 已解锁）：8.33ms 预算（120Hz）下冷启动 60 帧不得误锁 L0。
     *
     * 直接喂 [Oe3GlassFrameGate] 纯数据层（其 KDoc 明确「单测用假帧时钟直接喂
     * [Oe3GlassFrameGate.onFrame]」）：冷启动剖面 = 前 6 帧预热抖动（18→9.8ms）
     * + 稳态 120Hz 帧耗时 ≈9ms。真实 120Hz 帧耗时略高于 8.33ms 预算是常态而非
     * 卡顿；按解锁前阈值（P90 > 预算×0.7 = 5.83ms、掉帧 > 预算即滞留）整段剖面
     * 必然被判降档 → 永久锁 L0，这正是 R-03 缺陷。
     *
     * W2-05 解锁口径：性能门引入 `GlassGatePolicy.WARMUP_FRAMES`（前 6 帧计入
     * 采样窗、剥离出裁决子集——本剖面的预热帧数恰好适配该常量）、预算改按
     * DEADLINE 实测口径、P90 阈值升到预算×1.25、真滞留线升到预算×1.5。裁决
     * 子集 54×9ms：P90 9 < 8.33×1.25 = 10.42、真滞留 0 → 不降档。剖面按解锁
     * 条款「按新契约微调但保持红线不变」的原样保留（微调为零）。
     *
     * 红线断言：`verdict.downgrade == false`（正常 120Hz 冷启动不得降档）。
     */
    @Test
    fun frameGate120Hz_coldStartDoesNotLockL0() {
        val budgetMs = 1000.0 / 120.0
        val verdicts = mutableListOf<GlassGateVerdict>()
        val gate = Oe3GlassFrameGate(budgetMs = budgetMs) { verdicts += it }

        val coldStartFrames = listOf(18.0, 15.0, 13.0, 11.5, 10.5, 9.8) + List(54) { 9.0 }
        coldStartFrames.forEach { gate.onFrame(it) }

        assertTrue("60 帧采样后必须恰好给出一次裁决", gate.isDone && verdicts.size == 1)
        val verdict = verdicts.single()
        assertFalse(
            "红线：120Hz 冷启动 60 帧不得触发降档锁 L0" +
                "（p90=${verdict.p90Ms}ms, dropped=${verdict.droppedRatio}, budget=$budgetMs）",
            verdict.downgrade,
        )
    }

    /**
     * 按压时序红线（W2-04 已解锁）：Oe3Card 首帧反馈 ≤32ms、释放回退 ≤240ms。
     *
     * 渲染与取色口径沿用 OeCardPressTimingTest（黑底居中 200×120 卡、卡心取色、
     * mainClock 冻结逐段推进）。W2-04 实现口径：揭示延迟归零 + 首帧洗色
     * snap（[OeMotion.CARD_PRESS_FIRST_FRAME_WASH]）保证 32ms 内必有可见墨洗，
     * 释放回退收至 Short（200ms ≤ 240ms）——32ms 检查与 240ms 释放边界均须绿。
     */
    @Test
    fun cardPress_firstFrameFeedbackWithin32ms_andReleaseWithin240ms() {
        compose.mainClock.autoAdvance = false
        var surfaceArgb = 0
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.moonshotLight, reduceMotion = false) {
                val colors = Oe3ThemeValues.colors
                surfaceArgb = colors.surface
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    Oe3Card(
                        modifier = Modifier
                            .testTag("w102:press-card")
                            .width(200.dp)
                            .height(120.dp),
                        onClick = {},
                    ) {
                        Box(Modifier.height(1.dp))
                    }
                }
            }
        }
        val cardCenter = compose.onNodeWithTag("w102:press-card")
            .fetchSemanticsNode().boundsInRoot.center
        fun cardPixel(): Int {
            val img = captureContentBitmap()
            return img.getPixel(cardCenter.x.roundToInt(), cardCenter.y.roundToInt())
        }

        // 红线 1：按下后 ≤32ms 必须已有首帧反馈（当前 150ms 延迟 → 必红）。
        compose.onNodeWithTag("w102:press-card").performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(32)
        val at32 = cardPixel()
        assertTrue(
            "按压 32ms 必须已有首帧反馈（at32=$at32 == 静置卡面 → 零反馈）",
            at32 != surfaceArgb,
        )

        // 红线 2：释放后 ≤240ms 必须回到静置卡面（当前 250ms 回退 → 必红）。
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithTag("w102:press-card").performTouchInput { up() }
        compose.mainClock.advanceTimeBy(240)
        assertEquals(
            "释放 ≤240ms 必须回到静置卡面",
            surfaceArgb,
            cardPixel(),
        )
        compose.mainClock.autoAdvance = true
    }

    // =========================================================================
    // 私有工具：像素采样口径（必绿与探针共用）
    // =========================================================================

    /**
     * 离屏捕获 activity 内容层（含对话框覆盖层等全部子 view）。与
     * Tier5HardeningTest 的对话框采样同口径：content view 直接 draw 到 ARGB_8888
     * 位图，不经过 PixelCopy，也不需要推进 compose 时钟，冻结帧期间可用。
     */
    private fun captureContentBitmap(): Bitmap {
        val content = compose.activity.findViewById<View>(android.R.id.content)
        val bitmap = Bitmap.createBitmap(
            content.width.coerceAtLeast(1),
            content.height.coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        content.draw(Canvas(bitmap))
        return bitmap
    }

    /**
     * 隐藏平台 API：`Settings.Global.ANIMATOR_DURATION_SCALE` 在真机上最终由系统
     * 推进 `ValueAnimator.setDurationScale`。反射调用以保证对公开 SDK 编译
     * （先例：OrchestellaMotionReducedTest / Tier5HardeningTest）。
     */
    private fun setAnimatorDurationScale(scale: Float) {
        val method = ValueAnimator::class.java
            .getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
        method.isAccessible = true
        method.invoke(null, scale)
    }

    @After
    fun restoreAnimatorScale() {
        setAnimatorDurationScale(1f)
        Settings.Global.putFloat(
            compose.activity.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
    }
}
