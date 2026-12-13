package io.github.nyzeep.orchestella.ui.screens.instances

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ExecutionStrategyPresentation
import io.github.nyzeep.orchestella.ExecutionStrategyPresentation.RuntimeIdentity
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 实例页的零设备语义契约（UI3-06）。
 *
 * 覆盖票面要求：卡片整体可点且有描述、状态 chip 文本可读、按钮 48dp；
 * 另外锁定空态 CTA 与主操作的可用性。全部走 Robolectric + Compose 语义树，
 * 不需要真机。
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-mdpi")
class InstancesScreenSemanticsTest {

    @get:Rule
    val compose = createComposeRule()

    private fun row(
        id: String,
        name: String,
        status: InstanceStatus,
        engine: RuntimeIdentity,
        terminal: Boolean,
        launch: Boolean,
    ) = InstanceRowUi(
        id = id,
        shortId = id.take(8),
        distroId = "ubuntu",
        name = name,
        status = status,
        runtimeIdentity = engine,
        specsText = "2 vCPU · 2048 MB · 8 GB",
        ipAddress = if (terminal) "192.0.2.42" else null,
        canOpenTerminal = terminal,
        canLaunch = launch,
        canLaunchDesktop = false,
        canPowerOff = status == InstanceStatus.Running ||
            status == InstanceStatus.Provisioning ||
            status == InstanceStatus.Suspended ||
            status == InstanceStatus.Crashed ||
            status == InstanceStatus.Interrupted,
        canShowLogs = true,
        canExport = status == InstanceStatus.Stopped ||
            status == InstanceStatus.Created ||
            status == InstanceStatus.Crashed ||
            status == InstanceStatus.Interrupted,
        canDelete = status == InstanceStatus.Stopped ||
            status == InstanceStatus.Created ||
            status == InstanceStatus.Crashed,
    )

    private val running = row(
        id = "running-1",
        name = "Ubuntu 24.04",
        status = InstanceStatus.Running,
        engine = ExecutionStrategyPresentation.forStrategy(ExecutionStrategy.SOFTWARE_VIRTUALIZATION),
        terminal = true,
        launch = false,
    )
    private val stopped = row(
        id = "stopped-2",
        name = "Debian 12",
        status = InstanceStatus.Stopped,
        engine = ExecutionStrategyPresentation.forStrategy(ExecutionStrategy.USER_MODE_KERNEL, "full-smp-arm64"),
        terminal = false,
        launch = true,
    )
    private val provisioning = row(
        id = "prov-3",
        name = "Fedora 41",
        status = InstanceStatus.Provisioning,
        engine = ExecutionStrategyPresentation.forStrategy(null),
        terminal = false,
        launch = false,
    )

    private val state = InstancesUiState(
        groups = listOf(
            InstanceGroupUi(InstanceGroup.Running, listOf(running)),
            InstanceGroupUi(InstanceGroup.Provisioning, listOf(provisioning)),
            InstanceGroupUi(InstanceGroup.Stopped, listOf(stopped)),
        ),
        totalCount = 3,
        runningCount = 1,
    )

    private fun content(actions: InstancesActions = InstancesActions()) {
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.constructivistWorkstation, reduceMotion = true) {
                InstancesScreen(state = state, actions = actions)
            }
        }
    }

    @Test
    fun cardIsOneClickableNodeCarryingADescription() {
        var opened: String? = null
        content(InstancesActions(openInstance = { opened = it }))

        val card = compose.onNodeWithTag("instances-card-running-1")
        card.assertHasClickAction()
            .assert(containsDescription("Ubuntu 24.04"))
            .assert(containsDescription("运行中"))
            .assert(containsDescription("QEMU 软件模拟"))
        card.performClick()

        assertEquals("running-1", opened)
        // 卡内按钮各带实例名，读屏不会只听到重复的“终端/更多”。
        compose.onNodeWithContentDescription("Ubuntu 24.04：终端").assertExists()
        compose.onNodeWithContentDescription("Ubuntu 24.04：更多").assertExists()
    }

    @Test
    fun statusChipTextStaysReadableNextToTheColourDot() {
        content()

        compose.onNodeWithText("运行中", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("QEMU 软件模拟", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("装配中", useUnmergedTree = true).assertExists()
        // UI-02 起页面有 72dp 单标题栏，可视区变短：末组必须先滚进来，
        // 断言本身不变（仍是「状态 chip 文本可读」）。
        compose.onNodeWithTag("instances-list").performScrollToNode(hasText("已停止"))
        compose.onNodeWithText("已停止", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("UML 独立内核（完整档 SMP）", useUnmergedTree = true).assertExists()
    }

    @Test
    fun longEngineBadgeWrapsBelowTheStatusChipInsteadOfBeingTruncated() {
        val badged = row(
            id = "badge-5",
            name = "Debian 13",
            status = InstanceStatus.Created,
            engine = ExecutionStrategyPresentation.forStrategy(ExecutionStrategy.USER_MODE_KERNEL, "full-smp-arm64")
                .copy(label = "UML 独立内核（完整档 SMP，用于验证窄窗换行）"),
            terminal = false,
            launch = true,
        )
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.constructivistWorkstation, reduceMotion = true) {
                // 真机（AGT-AN00 ≈343dp 宽）上状态 chip 与长引擎徽标放不进同一行；
                // 320dp 复现该量级：契约是徽标换行独占一行，而不是原地省略。
                Box(Modifier.width(320.dp)) {
                    InstancesScreen(
                        state = InstancesUiState(
                            groups = listOf(
                                InstanceGroupUi(InstanceGroup.Stopped, listOf(badged)),
                            ),
                            totalCount = 1,
                            runningCount = 0,
                        ),
                        actions = InstancesActions(),
                    )
                }
            }
        }

        val status = compose.onNodeWithTag("instances-status-created-badge-5", useUnmergedTree = true)
            .fetchSemanticsNode()
        val engine = compose.onNodeWithTag("instances-engine-badge-5", useUnmergedTree = true)
            .fetchSemanticsNode()
        assertTrue(
            "engine badge must wrap below the status chip instead of being ellipsized",
            engine.positionInRoot.y >= status.positionInRoot.y + status.size.height,
        )
    }

    @Test
    fun primaryActionFollowsAvailabilityAndStaysAtThe48DpFloor() {
        content()

        // 运行中：主操作是终端，可用；启动在模型层被禁用（见状态单测）。
        compose.onNodeWithTag("instances-primary-running-1")
            .assertIsEnabled()
            .also(::assertTouchTarget)

        // LazyColumn 只组合可视条目，先把目标滚进来再量命中区。
        compose.onNodeWithTag("instances-list")
            .performScrollToNode(hasTestTag("instances-primary-stopped-2"))
        // 已停止：主操作是启动，可用。
        compose.onNodeWithTag("instances-primary-stopped-2")
            .assertIsEnabled()
            .also(::assertTouchTarget)

        compose.onNodeWithTag("instances-list")
            .performScrollToNode(hasTestTag("instances-primary-prov-3"))
        // 装配中：详情可用，不发起第二个启动。
        compose.onNodeWithTag("instances-primary-prov-3")
            .assertIsEnabled()
            .also(::assertTouchTarget)

        compose.onNodeWithTag("instances-list")
            .performScrollToNode(hasTestTag("instances-create"))
        compose.onNodeWithTag("instances-more-running-1")
            .assertHasClickAction()
            .also(::assertTouchTarget)
        assertTouchTarget(compose.onNodeWithTag("instances-create"))
        assertTouchTarget(compose.onNodeWithTag("instances-import"))
    }

    @Test
    fun moreOpensTheActionSheetWithAvailabilityIntact() {
        var opened = 0
        content(InstancesActions(openInstance = { opened += 1 }))

        compose.onNodeWithTag("instances-more-running-1").performClick()

        // 卡内按钮消费点击，不应顺带触发整卡点击。
        assertEquals(0, opened)

        // 运行中：电源/日志可用；桌面未接线、冷备份要等关机、删除要等关机。
        compose.onNodeWithTag("instances-sheet-power").assertIsEnabled()
        compose.onNodeWithTag("instances-sheet-desktop").assertIsNotEnabled()
        compose.onNodeWithTag("instances-sheet-logs").assertIsEnabled()
        compose.onNodeWithTag("instances-sheet-export").assertIsNotEnabled()
        compose.onNodeWithTag("instances-sheet-delete").assertIsNotEnabled()
    }

    @Test fun openSheetIsModalAndClosingAAllowsBToOwnTheNextSheet() {
        var stoppedActions = 0
        val two = state.copy(groups = listOf(InstanceGroupUi(InstanceGroup.Running,
            listOf(running, running.copy(id = "B", name = "Guest B")))))
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = false) {
                InstancesScreen(two, InstancesActions(powerOff = { if (it == "B") stoppedActions++ }))
            }
        }
        compose.onNodeWithTag("instances-more-running-1").performClick()
        compose.onNodeWithTag("instances-sheet-power").assertExists()
        compose.onNodeWithTag("instances-create").assertDoesNotExist()
        compose.onNodeWithTag("instances-more-B").assertDoesNotExist()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("关闭").performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("instances-sheet-power").assertDoesNotExist()
        compose.onNodeWithTag("instances-more-B").performClick()
        compose.mainClock.autoAdvance = true
        compose.onNodeWithTag("instances-sheet-power").performClick()
        assertEquals(1, stoppedActions)
        compose.onNodeWithTag("instances-create").assertExists()
    }

    @Test
    fun suspendedCardRoutesToDetailsWithoutClaimingToResume() {
        val calls = mutableListOf<String>()
        val suspended = row(
            id = "suspended-4",
            name = "openSUSE 24.04",
            status = InstanceStatus.Suspended,
            engine = ExecutionStrategyPresentation.forStrategy(ExecutionStrategy.HARDWARE_VIRTUALIZATION),
            terminal = false,
            launch = false,
        )
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.constructivistWorkstation, reduceMotion = true) {
                InstancesScreen(
                    state = InstancesUiState(
                        groups = listOf(InstanceGroupUi(InstanceGroup.Stopped, listOf(suspended))),
                        totalCount = 1,
                        runningCount = 0,
                    ),
                    actions = InstancesActions(resume = { calls += "details:$it" },
                        launch = { calls += "launch" }, openTerminal = { calls += "terminal" }),
                )
            }
        }

        compose.onNodeWithTag("instances-primary-suspended-4")
            .assertIsEnabled()
            .also(::assertTouchTarget)
        compose.onNodeWithContentDescription("openSUSE 24.04：查看详情").performClick()
        compose.onNodeWithText("继续", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(listOf("details:suspended-4"), calls)
    }

    @Test
    fun emptyStateOffersOneCreateCallToAction() {
        var created = 0
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.constructivistWorkstation, reduceMotion = true) {
                InstancesScreen(
                    state = InstancesUiState(emptyList(), totalCount = 0, runningCount = 0),
                    actions = InstancesActions(createInstance = { created += 1 }),
                )
            }
        }

        compose.onNodeWithTag("instances-empty").assertExists()
        val cta = compose.onNodeWithTag("instances-empty-cta")
        cta.assertHasClickAction()
            .also(::assertTouchTarget)
        cta.performClick()

        assertEquals(1, created)
        compose.onNodeWithTag("instances-card-running-1").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w840dp-h790dp-mdpi")
    fun searchAndFilterSurviveRecreationOnWideLayoutWithoutDispatching() {
        val restoration = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        var terminal = 0
        restoration.setContent {
            Oe3Theme(theme = ThemeCatalog.moonshotDark, textScale = 1.3f, reduceMotion = true) {
                InstancesScreen(state, InstancesActions(openTerminal = { terminal++ }))
            }
        }
        compose.onNodeWithTag("instances:side-controls").assertExists()
        compose.onNodeWithText("运行中 (1)").performClick()
        compose.onNodeWithTag("instances:search").performTextInput("Ubuntu")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("运行中 (1)").assertIsSelected()
        compose.onNodeWithTag("instances-card-running-1").assertExists()
        compose.onNodeWithTag("instances-card-stopped-2").assertDoesNotExist()
        assertEquals(0, terminal)
        compose.onNodeWithTag("instances-primary-running-1").performClick()
        assertEquals(1, terminal)
    }

    @Test fun insertAboveFocusedRowKeepsItsIdAndViewportInHundredItemList() {
        val group = InstanceGroup.Stopped
        val original = List(100) { index -> stopped.copy(id = "vm-$index", name = "Debian $index") }
        val rows = androidx.compose.runtime.mutableStateOf(original)
        var opened = ""
        lateinit var inputMode: androidx.compose.ui.input.InputModeManager
        compose.setContent {
            inputMode = androidx.compose.ui.platform.LocalInputModeManager.current
            Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) {
                InstancesScreen(InstancesUiState(listOf(InstanceGroupUi(group, rows.value)), rows.value.size, 0),
                    InstancesActions(openInstance = { opened = it }))
            }
        }
        compose.onNodeWithTag("instances-list").performScrollToNode(hasTestTag("instances-card-vm-74"))
        compose.runOnIdle { inputMode.requestInputMode(androidx.compose.ui.input.InputMode.Keyboard) }
        val anchor = compose.onNodeWithTag("instances-card-vm-74")
        anchor.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus)
        anchor.assertIsFocused()
        val before = anchor.fetchSemanticsNode().positionInRoot.y
        compose.runOnIdle { rows.value = listOf(stopped.copy(id = "inserted")) + original }
        anchor.assertIsFocused()
        assertEquals(before, anchor.fetchSemanticsNode().positionInRoot.y, 1f)
        anchor.performClick()
        assertEquals("vm-74", opened)
    }

    private fun containsDescription(part: String) = SemanticsMatcher(
        "content description contains '$part'",
    ) { node ->
        node.config.getOrNull(SemanticsProperties.ContentDescription)
            ?.any { it.contains(part) } == true
    }

    /**
     * WCAG 2.5.5 量的是命中区，不是绘制面：Oe3Button 的 Text 变体画得窄，
     * 但 `minimumInteractiveComponentSize` 把触摸框扩到 48dp，这就是契约。
     */
    private fun assertTouchTarget(node: SemanticsNodeInteraction) {
        val semanticsNode = node.fetchSemanticsNode()
        val density = semanticsNode.layoutInfo.density
        val width = with(density) { semanticsNode.touchBoundsInRoot.width.toDp() }
        val height = with(density) { semanticsNode.touchBoundsInRoot.height.toDp() }
        assertTrue(
            "touch target $width x $height is below 48dp",
            width >= 48.dp && height >= 48.dp,
        )
    }
}
